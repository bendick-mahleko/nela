-- Stage 9: the link with ERIKA (N8). The only path between the apps: ERIKA pushes a supplier
-- invoice after the landlord linked the accounts. NELA keeps only hashes of codes and tokens.

-- The link of an account to ERIKA, made by one NELA user's consent. Revoked links stay as a record.
CREATE TABLE erika_link (
    id                   uuid        PRIMARY KEY,
    account_id           uuid        NOT NULL REFERENCES account (id),
    user_id              uuid        NOT NULL REFERENCES app_user (id),
    token_hash           bytea       NOT NULL UNIQUE,
    default_property_id  uuid        NOT NULL REFERENCES property (id),
    version              integer     NOT NULL DEFAULT 0,
    created_at           timestamptz NOT NULL DEFAULT now(),
    last_used_at         timestamptz,
    revoked_at           timestamptz
);
-- One active link per account.
CREATE UNIQUE INDEX erika_link_active ON erika_link (account_id) WHERE revoked_at IS NULL;
-- Not forced for the owner: erika_link_by_token (SECURITY DEFINER) finds the link of a token.
ALTER TABLE erika_link ENABLE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON erika_link
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());

-- One-time authorisation codes (5 minutes), exchanged by ERIKA for the token.
CREATE TABLE erika_link_code (
    code_hash            bytea       PRIMARY KEY,
    account_id           uuid        NOT NULL REFERENCES account (id),
    user_id              uuid        NOT NULL REFERENCES app_user (id),
    default_property_id  uuid        NOT NULL REFERENCES property (id),
    redirect_uri         text        NOT NULL,
    expires_at           timestamptz NOT NULL,
    used_at              timestamptz
);
CREATE INDEX erika_link_code_account_idx ON erika_link_code (account_id);
-- Not forced for the owner: erika_link_code_by_hash (SECURITY DEFINER) finds the code's account.
ALTER TABLE erika_link_code ENABLE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON erika_link_code
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());

-- Suppliers ERIKA has sent invoices from, and the property their invoices go to (null = default).
CREATE TABLE erika_supplier (
    account_id   uuid        NOT NULL REFERENCES account (id),
    supplier     text        NOT NULL,
    property_id  uuid        REFERENCES property (id) ON DELETE SET NULL,
    first_seen   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (account_id, supplier)
);
ALTER TABLE erika_supplier ENABLE ROW LEVEL SECURITY;
ALTER TABLE erika_supplier FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON erika_supplier
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());

CREATE FUNCTION erika_link_by_token(p_hash bytea)
    RETURNS TABLE (id uuid, account_id uuid)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = nela, pg_temp
    AS $$ SELECT id, account_id FROM erika_link WHERE token_hash = p_hash AND revoked_at IS NULL $$;
REVOKE ALL ON FUNCTION erika_link_by_token(bytea) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION erika_link_by_token(bytea) TO nela_app;

CREATE FUNCTION erika_link_code_by_hash(p_hash bytea)
    RETURNS uuid
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = nela, pg_temp
    AS $$ SELECT account_id FROM erika_link_code WHERE code_hash = p_hash $$;
REVOKE ALL ON FUNCTION erika_link_code_by_hash(bytea) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION erika_link_code_by_hash(bytea) TO nela_app;

-- Account deletion (ADR 0011) now also covers the ERIKA tables.
CREATE OR REPLACE FUNCTION delete_account(p_account uuid)
    RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = nela, pg_temp
    AS $$
DECLARE
    v_user uuid;
    v_users uuid[];
BEGIN
    IF NOT EXISTS (SELECT 1 FROM account WHERE id = p_account AND deletion_due_at IS NOT NULL AND deletion_due_at <= now()) THEN
        RAISE EXCEPTION 'account % is not due for deletion', p_account;
    END IF;
    -- Forced RLS applies to the owner too: scope this transaction to the account.
    PERFORM set_config('app.account_id', p_account::text, true);
    SELECT array_agg(user_id) INTO v_users FROM account_user WHERE account_id = p_account;

    DELETE FROM erika_supplier WHERE account_id = p_account;
    DELETE FROM erika_link_code WHERE account_id = p_account;
    DELETE FROM erika_link WHERE account_id = p_account;
    DELETE FROM delivery_event WHERE account_id = p_account;
    DELETE FROM statement_document WHERE account_id = p_account;
    DELETE FROM tenant_statement WHERE account_id = p_account;
    UPDATE statement_version SET corrects = NULL WHERE account_id = p_account;
    DELETE FROM statement_version WHERE account_id = p_account;
    DELETE FROM statement_settings WHERE account_id = p_account;
    DELETE FROM deadline_reminder WHERE account_id = p_account;
    DELETE FROM deadline WHERE account_id = p_account;
    DELETE FROM heating_result WHERE account_id = p_account;
    DELETE FROM cost WHERE account_id = p_account;
    UPDATE receipt SET duplicate_of = NULL WHERE account_id = p_account;
    DELETE FROM receipt WHERE account_id = p_account;
    DELETE FROM period WHERE account_id = p_account;
    DELETE FROM prepayment WHERE account_id = p_account;
    DELETE FROM tenancy WHERE account_id = p_account;
    DELETE FROM unit WHERE account_id = p_account;
    DELETE FROM property WHERE account_id = p_account;
    DELETE FROM account_export WHERE account_id = p_account;
    DELETE FROM billing_account WHERE account_id = p_account;
    DELETE FROM idempotency_key WHERE account_id = p_account;
    DELETE FROM audit_log WHERE account_id = p_account;
    DELETE FROM invitation WHERE account_id = p_account;
    DELETE FROM terms_acceptance WHERE account_id = p_account;
    DELETE FROM account_user WHERE account_id = p_account;
    DELETE FROM job WHERE account_id = p_account AND locked_by IS NULL;
    DELETE FROM account WHERE id = p_account;

    FOREACH v_user IN ARRAY coalesce(v_users, '{}') LOOP
        IF NOT EXISTS (SELECT 1 FROM account_user WHERE user_id = v_user) THEN
            BEGIN
                DELETE FROM user_token WHERE user_id = v_user;
                DELETE FROM recovery_code WHERE user_id = v_user;
                DELETE FROM app_user WHERE id = v_user;
            EXCEPTION WHEN foreign_key_violation THEN
                -- Still referenced by another account's records (e.g. a former helper); kept.
                NULL;
            END;
        END IF;
    END LOOP;
END
$$;
