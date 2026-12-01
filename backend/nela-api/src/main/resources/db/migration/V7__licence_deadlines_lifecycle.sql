-- Stage 8: licence (AC-02), deadlines (AC-01), carry-over (AC-04), export and deletion (AC-03).

-- ---------------------------------------------------------------------------
-- Licence with Stripe (adapted from ERIKA's billing tables, ADR 0002).
-- ---------------------------------------------------------------------------
CREATE TABLE billing_account (
    account_id            uuid        PRIMARY KEY REFERENCES account (id),
    stripe_customer_id    text        UNIQUE,
    subscription_id       text,
    subscription_status   text,
    price_id              text,
    quantity              integer,
    licence_until         date,
    cancel_at_period_end  boolean     NOT NULL DEFAULT false,
    last_event_at         timestamptz,
    updated_at            timestamptz NOT NULL DEFAULT now()
);
-- RLS for the app role; not forced for the owner: billing_account_by_customer (SECURITY DEFINER)
-- maps a Stripe customer to its account. TenancyDatabaseIT lists it with this reason.
ALTER TABLE billing_account ENABLE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON billing_account
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());

CREATE FUNCTION billing_account_by_customer(p_customer text)
    RETURNS uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = nela, pg_temp
    AS $$ SELECT account_id FROM billing_account WHERE stripe_customer_id = p_customer $$;
REVOKE ALL ON FUNCTION billing_account_by_customer(text) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION billing_account_by_customer(text) TO nela_app;

-- Stripe events, stored once by id and applied by the worker (system table: the event names its
-- customer, the worker scopes the account when applying it).
CREATE TABLE stripe_event (
    id           text        PRIMARY KEY,
    type         text        NOT NULL,
    created      timestamptz NOT NULL,
    payload      jsonb       NOT NULL,
    processed    boolean     NOT NULL DEFAULT false,
    received_at  timestamptz NOT NULL DEFAULT now()
);

-- ---------------------------------------------------------------------------
-- Deadlines (AC-01): one row per period; reminders 3 months, 1 month and 2 weeks before.
-- ---------------------------------------------------------------------------
CREATE TABLE deadline (
    period_id     uuid        PRIMARY KEY REFERENCES period (id) ON DELETE CASCADE,
    account_id    uuid        NOT NULL REFERENCES account (id),
    due           date        NOT NULL,
    delivered_at  timestamptz
);
CREATE INDEX deadline_account_idx ON deadline (account_id, due);
CREATE INDEX deadline_due_idx ON deadline (due) WHERE delivered_at IS NULL;
-- Not forced for the owner: deadline_reminders_due (SECURITY DEFINER) finds due reminders across accounts.
ALTER TABLE deadline ENABLE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON deadline
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());

CREATE TABLE deadline_reminder (
    period_id   uuid        NOT NULL REFERENCES deadline (period_id) ON DELETE CASCADE,
    account_id  uuid        NOT NULL REFERENCES account (id),
    kind        text        NOT NULL CHECK (kind IN ('M3', 'M1', 'W2')),
    sent_at     timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (period_id, kind)
);
CREATE INDEX deadline_reminder_account_idx ON deadline_reminder (account_id);
-- Not forced for the owner either: the reminder scan skips reminders already sent.
ALTER TABLE deadline_reminder ENABLE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON deadline_reminder
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());

-- Periods that exist already (same rule as nela-calc Deadlines.statementDue, BR-01).
INSERT INTO deadline (period_id, account_id, due, delivered_at)
SELECT p.id, p.account_id,
       CASE WHEN p.date_to = (date_trunc('month', p.date_to) + interval '1 month - 1 day')::date
            THEN (date_trunc('month', p.date_to) + interval '13 months - 1 day')::date
            ELSE (p.date_to + interval '12 months')::date END,
       CASE WHEN p.state = 'SENT' THEN now() END
  FROM period p;

-- Reminders due on [p_day] that weren't sent: the reminder day has come, the deadline hasn't
-- passed, and the statement hasn't been delivered. Returns ids only, no account data.
CREATE FUNCTION deadline_reminders_due(p_day date)
    RETURNS TABLE (account_id uuid, period_id uuid, kind text)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = nela, pg_temp
    AS $$
    SELECT d.account_id, d.period_id, k.kind
      FROM deadline d
     CROSS JOIN LATERAL (VALUES ('M3', (d.due - interval '3 months')::date),
                                ('M1', (d.due - interval '1 month')::date),
                                ('W2', d.due - 14)) AS k (kind, day)
     WHERE d.delivered_at IS NULL AND k.day <= p_day AND d.due >= p_day
       AND NOT EXISTS (SELECT 1 FROM deadline_reminder r WHERE r.period_id = d.period_id AND r.kind = k.kind)
       -- Only the latest reminder that is due; an older one that was missed is not sent late.
       AND NOT EXISTS (SELECT 1 FROM (VALUES ('M3', (d.due - interval '3 months')::date), ('M1', (d.due - interval '1 month')::date), ('W2', d.due - 14)) AS later (kind, day)
                        WHERE later.day <= p_day AND later.day > k.day)
    $$;
REVOKE ALL ON FUNCTION deadline_reminders_due(date) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION deadline_reminders_due(date) TO nela_app;

-- ---------------------------------------------------------------------------
-- Carry-over (AC-04): the keys used per category, suggested in the next period.
-- ---------------------------------------------------------------------------
ALTER TABLE period ADD COLUMN key_defaults jsonb;

-- ---------------------------------------------------------------------------
-- Export (AC-03): a ZIP with all data, receipts and statement PDFs, built by the worker.
-- ---------------------------------------------------------------------------
CREATE TABLE account_export (
    id            uuid        PRIMARY KEY,
    account_id    uuid        NOT NULL REFERENCES account (id),
    state         text        NOT NULL DEFAULT 'PENDING' CHECK (state IN ('PENDING', 'READY', 'FAILED')),
    storage_key   text,
    size          bigint,
    requested_by  uuid        NOT NULL REFERENCES app_user (id),
    requested_at  timestamptz NOT NULL DEFAULT now(),
    ready_at      timestamptz
);
CREATE INDEX account_export_account_idx ON account_export (account_id, requested_at);
ALTER TABLE account_export ENABLE ROW LEVEL SECURITY;
ALTER TABLE account_export FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON account_export
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());

-- ---------------------------------------------------------------------------
-- Account closure (AC-03): all data is deleted 30 days after the owner closes the account.
-- ---------------------------------------------------------------------------
ALTER TABLE account ADD COLUMN deletion_due_at timestamptz;

CREATE FUNCTION accounts_due_for_deletion()
    RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = nela, pg_temp
    AS $$ SELECT id FROM account WHERE deletion_due_at IS NOT NULL AND deletion_due_at <= now() $$;
REVOKE ALL ON FUNCTION accounts_due_for_deletion() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION accounts_due_for_deletion() TO nela_app;

-- Deletes every row of one account, including the append-only statement tables the app role can't
-- touch. Runs as nela_owner and refuses unless the account's deletion is due. Users who belong to
-- no other account are deleted too. AccountDeletionIT checks that no table keeps a row.
CREATE FUNCTION delete_account(p_account uuid)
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
REVOKE ALL ON FUNCTION delete_account(uuid) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION delete_account(uuid) TO nela_app;
