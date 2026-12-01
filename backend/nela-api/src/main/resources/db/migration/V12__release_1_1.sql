-- Release 1.1 (build plan Stage 13, ADR 0016): meters and readings (PT-05), the meter key, the
-- HeizkostenV split per period (CA-05) and costs suggested from last year (CE-07). Expand only.

-- A meter of a unit, or of the building (unit_id NULL), e.g. the heat meter for hot water.
CREATE TABLE meter (
    id           uuid        PRIMARY KEY,
    account_id   uuid        NOT NULL REFERENCES account (id),
    property_id  uuid        NOT NULL REFERENCES property (id) ON DELETE CASCADE,
    unit_id      uuid        REFERENCES unit (id) ON DELETE CASCADE,
    type         text        NOT NULL CHECK (type IN ('COLD_WATER', 'HOT_WATER', 'HEAT', 'HEAT_COST_ALLOCATOR',
                                                      'HOT_WATER_HEAT', 'ELECTRICITY', 'GAS')),
    label        text        NOT NULL CHECK (length(label) BETWEEN 1 AND 60),
    version      integer     NOT NULL DEFAULT 0,
    created_at   timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX meter_account_idx ON meter (account_id, property_id);
ALTER TABLE meter ENABLE ROW LEVEL SECURITY;
ALTER TABLE meter FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON meter
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());

-- The meter's value at the end of read_on. Not bound to a period: the reading of 31.12. ends one
-- period and starts the next.
CREATE TABLE meter_reading (
    id          uuid          PRIMARY KEY DEFAULT gen_random_uuid(),
    account_id  uuid          NOT NULL REFERENCES account (id),
    meter_id    uuid          NOT NULL REFERENCES meter (id) ON DELETE CASCADE,
    read_on     date          NOT NULL,
    value       numeric(14,4) NOT NULL CHECK (value >= 0),
    version     integer       NOT NULL DEFAULT 1,
    created_at  timestamptz   NOT NULL DEFAULT now(),
    updated_at  timestamptz   NOT NULL DEFAULT now(),
    UNIQUE (meter_id, read_on)
);
CREATE INDEX meter_reading_account_idx ON meter_reading (account_id, meter_id, read_on);
ALTER TABLE meter_reading ENABLE ROW LEVEL SECURITY;
ALTER TABLE meter_reading FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON meter_reading
    USING (account_id = current_account_id())
    WITH CHECK (account_id = current_account_id());

-- The meter key keeps its meter type in key_name; drafts are suggestions from last year (CE-07).
ALTER TABLE cost DROP CONSTRAINT cost_key_type_check;
ALTER TABLE cost ADD CONSTRAINT cost_key_type_check
    CHECK (key_type IN ('LIVING_AREA', 'OCCUPANTS', 'UNITS', 'OWNERSHIP_SHARE', 'CUSTOM', 'CONSUMPTION', 'METER'));
ALTER TABLE cost DROP CONSTRAINT cost_source_check;
ALTER TABLE cost ADD CONSTRAINT cost_source_check CHECK (source IN ('MANUAL', 'ERIKA', 'OCR', 'CARRIED_OVER'));
ALTER TABLE cost ADD COLUMN draft boolean NOT NULL DEFAULT false;
ALTER TABLE cost ADD COLUMN carried_from uuid;
CREATE INDEX cost_draft_idx ON cost (account_id, period_id) WHERE draft;

-- HeizkostenV split settings of a period (CA-05); NULL = none.
ALTER TABLE period ADD COLUMN heating_cost_split jsonb;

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

    DELETE FROM beta_comparison WHERE account_id = p_account;
    DELETE FROM beta_feedback WHERE account_id = p_account;
    DELETE FROM erika_supplier WHERE account_id = p_account;
    DELETE FROM erika_link_code WHERE account_id = p_account;
    DELETE FROM erika_link WHERE account_id = p_account;
    DELETE FROM statement_objection WHERE account_id = p_account;
    DELETE FROM support_request WHERE account_id = p_account;
    DELETE FROM delivery_event WHERE account_id = p_account;
    DELETE FROM statement_document WHERE account_id = p_account;
    DELETE FROM tenant_statement WHERE account_id = p_account;
    UPDATE statement_version SET corrects = NULL WHERE account_id = p_account;
    DELETE FROM statement_version WHERE account_id = p_account;
    DELETE FROM statement_settings WHERE account_id = p_account;
    DELETE FROM deadline_reminder WHERE account_id = p_account;
    DELETE FROM deadline WHERE account_id = p_account;
    DELETE FROM heating_result WHERE account_id = p_account;
    DELETE FROM meter_reading WHERE account_id = p_account;
    DELETE FROM meter WHERE account_id = p_account;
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
