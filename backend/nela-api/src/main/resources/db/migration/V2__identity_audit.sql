-- Stage 4: identity, membership, audit, idempotency, sessions (AC-03, NF-04, NF-05).
-- Adapted from ERIKA's V2 (ADR 0002): "workspace" is NELA's "account".

-- The signed-in (or signing-in) user. Only used to let a user see their own memberships
-- before an account is chosen (sign-in).
CREATE FUNCTION current_app_user_id() RETURNS uuid
    LANGUAGE sql STABLE PARALLEL SAFE
    AS $$ SELECT NULLIF(current_setting('app.user_id', true), '')::uuid $$;

-- ---------------------------------------------------------------------------
-- Users: global, not account-scoped (a helper may later belong to two accounts).
-- Read and written only by the identity module.
-- ---------------------------------------------------------------------------
CREATE TABLE app_user (
    id                  uuid        PRIMARY KEY,
    email               text        NOT NULL,
    display_name        text        NOT NULL,
    password_hash       text        NOT NULL,           -- Argon2id (NF-05)
    email_verified_at   timestamptz,
    totp_secret         text,                           -- AES-GCM encrypted (TotpSecretCipher)
    totp_enabled_at     timestamptz,
    totp_last_step      bigint,                         -- last accepted TOTP step (no replay)
    failed_logins       integer     NOT NULL DEFAULT 0,
    locked_until        timestamptz,
    created_at          timestamptz NOT NULL DEFAULT now()
);
CREATE UNIQUE INDEX app_user_email_uq ON app_user (lower(email));

-- One-time tokens sent by email. Only the SHA-256 of the token is stored.
CREATE TABLE user_token (
    token_hash  bytea       PRIMARY KEY,
    user_id     uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    purpose     text        NOT NULL CHECK (purpose IN ('VERIFY_EMAIL', 'PASSWORD_RESET')),
    expires_at  timestamptz NOT NULL,
    used_at     timestamptz
);
CREATE INDEX user_token_user_idx ON user_token (user_id);

-- 2FA recovery codes, single use; only the SHA-256 is stored.
CREATE TABLE recovery_code (
    id          uuid        PRIMARY KEY,
    user_id     uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    code_hash   bytea       NOT NULL,
    used_at     timestamptz
);
CREATE INDEX recovery_code_user_idx ON recovery_code (user_id);

-- ---------------------------------------------------------------------------
-- Account (from V1) gets a version for ETags; members may see their accounts while signing in.
-- ---------------------------------------------------------------------------
ALTER TABLE account ADD COLUMN version integer NOT NULL DEFAULT 0;
ALTER TABLE account ADD COLUMN updated_at timestamptz NOT NULL DEFAULT now();

CREATE TABLE account_user (
    account_id  uuid        NOT NULL REFERENCES account (id),
    user_id     uuid        NOT NULL REFERENCES app_user (id),
    role        text        NOT NULL CHECK (role IN ('OWNER', 'HELPER')),
    created_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, user_id)
);
CREATE INDEX account_user_user_idx ON account_user (user_id);
ALTER TABLE account_user ENABLE ROW LEVEL SECURITY;
ALTER TABLE account_user FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON account_user
    USING (account_id = current_account_id() OR user_id = current_app_user_id())
    WITH CHECK (account_id = current_account_id());

DROP POLICY account_isolation ON account;
CREATE POLICY account_isolation ON account
    USING (id = current_account_id()
           OR id IN (SELECT au.account_id FROM account_user au WHERE au.user_id = current_app_user_id()))
    WITH CHECK (id = current_account_id());

-- Terms of use and data-processing agreement (AVV) accepted at sign-up (NF-04).
CREATE TABLE terms_acceptance (
    account_id     uuid        NOT NULL REFERENCES account (id),
    user_id        uuid        NOT NULL REFERENCES app_user (id),
    terms_version  text        NOT NULL,
    accepted_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, user_id, terms_version)
);
ALTER TABLE terms_acceptance ENABLE ROW LEVEL SECURITY;
ALTER TABLE terms_acceptance FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON terms_acceptance
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());
REVOKE UPDATE, DELETE ON terms_acceptance FROM nela_app;

-- Invitations of helpers (AC-03). Only the SHA-256 of the link's token is stored.
CREATE TABLE invitation (
    id           uuid        PRIMARY KEY,
    account_id   uuid        NOT NULL REFERENCES account (id),
    email        text        NOT NULL,
    role         text        NOT NULL CHECK (role IN ('HELPER')),
    token_hash   bytea       NOT NULL UNIQUE,
    invited_by   uuid        NOT NULL REFERENCES app_user (id),
    expires_at   timestamptz NOT NULL,
    accepted_at  timestamptz,
    created_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX invitation_account_idx ON invitation (account_id);
-- RLS for the app role; not forced for the owner, because invitation_by_token (owned by nela_owner)
-- must read one row across accounts. TenancyDatabaseIT lists both tables with this reason.
ALTER TABLE invitation ENABLE ROW LEVEL SECURITY;
ALTER TABLE account NO FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON invitation
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());

-- Looks up an invitation by token hash across accounts, for the public preview and sign-up.
-- SECURITY DEFINER bypasses RLS for exactly this lookup; it returns no other rows.
CREATE FUNCTION invitation_by_token(p_hash bytea)
    RETURNS TABLE (id uuid, account_id uuid, account_name text, email text, role text, expires_at timestamptz, accepted_at timestamptz)
    LANGUAGE sql STABLE SECURITY DEFINER
    SET search_path = nela, pg_temp
    AS $$ SELECT i.id, i.account_id, a.name, i.email, i.role, i.expires_at, i.accepted_at
          FROM invitation i JOIN account a ON a.id = i.account_id WHERE i.token_hash = p_hash $$;
REVOKE ALL ON FUNCTION invitation_by_token(bytea) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION invitation_by_token(bytea) TO nela_app;

-- ---------------------------------------------------------------------------
-- Audit log: append-only and hash-chained per account (Software Design §8).
-- ---------------------------------------------------------------------------
CREATE TABLE audit_log (
    id          uuid        PRIMARY KEY,
    account_id  uuid        NOT NULL REFERENCES account (id),
    seq         bigint      NOT NULL CHECK (seq >= 1),
    at          timestamptz NOT NULL,
    actor       uuid,                                  -- app_user.id; NULL = system
    action      text        NOT NULL,
    payload     jsonb       NOT NULL DEFAULT '{}',
    prev_hash   bytea       NOT NULL,
    hash        bytea       NOT NULL,
    UNIQUE (account_id, seq)
);
CREATE INDEX audit_log_account_at_idx ON audit_log (account_id, at);
ALTER TABLE audit_log ENABLE ROW LEVEL SECURITY;
ALTER TABLE audit_log FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON audit_log
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());
REVOKE UPDATE, DELETE, TRUNCATE ON audit_log FROM nela_app;

-- ---------------------------------------------------------------------------
-- Idempotency-Key per account and operation (Software Design §7).
-- ---------------------------------------------------------------------------
CREATE TABLE idempotency_key (
    account_id   uuid        NOT NULL REFERENCES account (id),
    key          text        NOT NULL,
    operation    text        NOT NULL,
    resource_id  uuid,
    created_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, key)
);
ALTER TABLE idempotency_key ENABLE ROW LEVEL SECURITY;
ALTER TABLE idempotency_key FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON idempotency_key
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());

-- ---------------------------------------------------------------------------
-- Server-side sessions (Spring Session JDBC schema for PostgreSQL), as in ERIKA.
-- ---------------------------------------------------------------------------
CREATE TABLE spring_session (
    primary_id             char(36)     NOT NULL,
    session_id             char(36)     NOT NULL,
    creation_time          bigint       NOT NULL,
    last_access_time       bigint       NOT NULL,
    max_inactive_interval  integer      NOT NULL,
    expiry_time            bigint       NOT NULL,
    principal_name         varchar(100),
    CONSTRAINT spring_session_pk PRIMARY KEY (primary_id)
);
CREATE UNIQUE INDEX spring_session_ix1 ON spring_session (session_id);
CREATE INDEX spring_session_ix2 ON spring_session (expiry_time);
CREATE INDEX spring_session_ix3 ON spring_session (principal_name);

CREATE TABLE spring_session_attributes (
    session_primary_id  char(36)      NOT NULL,
    attribute_name      varchar(200)  NOT NULL,
    attribute_bytes     bytea         NOT NULL,
    CONSTRAINT spring_session_attributes_pk PRIMARY KEY (session_primary_id, attribute_name),
    CONSTRAINT spring_session_attributes_fk FOREIGN KEY (session_primary_id)
        REFERENCES spring_session (primary_id) ON DELETE CASCADE
);
