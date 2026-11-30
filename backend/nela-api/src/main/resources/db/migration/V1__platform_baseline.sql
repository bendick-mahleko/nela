-- Platform baseline (build plan Stage 1). Runs as nela_owner (schema owner); the app connects
-- as nela_app. The database, roles and schema are created outside Flyway
-- (infra/local/postgres/01-roles.sql locally, infra/staging/postgres/create-nela.sql on the
-- shared server), so NELA's credentials never reach ERIKA's database and vice versa.

-- Every table nela_owner creates in this schema is usable (DML only) by the app role.
-- Tables that must be append-only (statement_version, tenant_statement, audit_log) revoke
-- UPDATE/DELETE explicitly in their own migrations.
ALTER DEFAULT PRIVILEGES IN SCHEMA nela GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO nela_app;
ALTER DEFAULT PRIVILEGES IN SCHEMA nela GRANT USAGE, SELECT ON SEQUENCES TO nela_app;

-- ---------------------------------------------------------------------------
-- Tenancy (Software Design §5): every account table carries account_id NOT NULL (directly or
-- via its parent), an index starting with it, row-level security and a policy using
-- current_account_id(). TenancyDatabaseIT enforces this for every future migration; system
-- tables that are deliberately not account-scoped are listed there with the reason.
-- ---------------------------------------------------------------------------

-- The account of the current transaction, set by the app with
-- set_config('app.account_id', <id>, true) (= SET LOCAL). NULL when not set, so every policy
-- matches no rows. NULLIF: after a SET LOCAL ends, the setting reads as ''.
CREATE FUNCTION current_account_id() RETURNS uuid
    LANGUAGE sql STABLE PARALLEL SAFE
    AS $$ SELECT NULLIF(current_setting('app.account_id', true), '')::uuid $$;

-- The landlord account: the tenant boundary (Software Design §5, table account). Users, roles,
-- plan and licence columns are added in Stages 4 and 8 (expand-only migrations).
CREATE TABLE account (
    id          uuid        PRIMARY KEY,
    name        text        NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now()
);
ALTER TABLE account ENABLE ROW LEVEL SECURITY;
ALTER TABLE account FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON account
    USING (id = current_account_id())
    WITH CHECK (id = current_account_id());

-- ---------------------------------------------------------------------------
-- System tables (not account-scoped by RLS).
-- ---------------------------------------------------------------------------

-- Background job queue (same design as ERIKA, ADR 0001). The worker serves all accounts; a job
-- that acts for an account carries account_id, and the worker sets app.account_id for the
-- transaction in which the handler runs.
CREATE TABLE job (
    id            uuid        PRIMARY KEY,
    type          text        NOT NULL,
    payload       jsonb       NOT NULL,
    account_id    uuid,
    state         text        NOT NULL DEFAULT 'QUEUED'
                              CHECK (state IN ('QUEUED', 'RUNNING', 'SUCCEEDED', 'FAILED')),
    attempts      integer     NOT NULL DEFAULT 0,
    max_attempts  integer     NOT NULL DEFAULT 5 CHECK (max_attempts >= 1),
    run_at        timestamptz NOT NULL DEFAULT now(),
    locked_by     text,
    locked_until  timestamptz,
    last_error    text,
    created_at    timestamptz NOT NULL DEFAULT now(),
    finished_at   timestamptz
);

-- Due-job lookup for the worker; partial indexes stay small as finished jobs pile up.
CREATE INDEX job_queued_due_idx ON job (run_at)       WHERE state = 'QUEUED';
CREATE INDEX job_running_idx    ON job (locked_until) WHERE state = 'RUNNING';
CREATE INDEX job_account_idx    ON job (account_id)   WHERE account_id IS NOT NULL;

-- Liveness of background components (read by GET /api/v1/health).
CREATE TABLE system_heartbeat (
    component  text        PRIMARY KEY,
    instance   text        NOT NULL,
    last_seen  timestamptz NOT NULL
);
