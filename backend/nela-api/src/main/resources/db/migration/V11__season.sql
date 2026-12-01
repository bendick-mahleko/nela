-- Stage 12: launch and first season. Objections (BR-02) and support requests for the < 2 % disputed
-- metric, and the nightly reproducibility check (N5).

-- A tenant's objection to their statement and what came of it (one per tenant statement).
CREATE TABLE statement_objection (
    id                   uuid        PRIMARY KEY,
    account_id           uuid        NOT NULL REFERENCES account (id),
    tenant_statement_id  uuid        NOT NULL UNIQUE REFERENCES tenant_statement (id),
    received_on          date        NOT NULL,
    outcome              text        NOT NULL CHECK (outcome IN ('OPEN', 'CORRECTED', 'REJECTED', 'WITHDRAWN')),
    note                 text,
    version              integer     NOT NULL DEFAULT 1,
    created_at           timestamptz NOT NULL DEFAULT now(),
    updated_at           timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX statement_objection_account_idx ON statement_objection (account_id);
-- Not forced for the owner: ops_metrics() counts disputed statements across accounts (counts only).
ALTER TABLE statement_objection ENABLE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON statement_objection
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());

-- Questions and problems sent to support (the text goes to the support mailbox; kept for the count).
CREATE TABLE support_request (
    id          uuid        PRIMARY KEY,
    account_id  uuid        NOT NULL REFERENCES account (id),
    user_id     uuid        NOT NULL REFERENCES app_user (id),
    topic       text        NOT NULL CHECK (topic IN ('QUESTION', 'PROBLEM', 'STATEMENT', 'ACCOUNT')),
    message     text        NOT NULL,
    page        text,
    created_at  timestamptz NOT NULL DEFAULT now()
);
CREATE INDEX support_request_account_idx ON support_request (account_id, created_at);
-- Not forced for the owner: ops_metrics() counts requests (counts only).
ALTER TABLE support_request ENABLE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON support_request
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());

-- Runs of the nightly reproducibility check: counts and the ids of versions that differ, no data.
CREATE TABLE reproducibility_run (
    id               uuid        PRIMARY KEY,
    started_at       timestamptz NOT NULL DEFAULT now(),
    finished_at      timestamptz,
    checked          integer     NOT NULL DEFAULT 0,
    differences      integer     NOT NULL DEFAULT 0,
    failed_versions  uuid[]      NOT NULL DEFAULT '{}'
);

-- The ids of all accounts, for system jobs that visit every account in its own RLS scope.
CREATE FUNCTION all_account_ids()
    RETURNS SETOF uuid LANGUAGE sql STABLE SECURITY DEFINER SET search_path = nela, pg_temp
    AS $$ SELECT id FROM account ORDER BY created_at, id $$;
REVOKE ALL ON FUNCTION all_account_ids() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION all_account_ids() TO nela_app;

-- Account deletion (ADR 0011) covers the new tables.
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

-- Operational figures (ADR 0013) plus the season figures.
CREATE OR REPLACE FUNCTION ops_metrics()
    RETURNS TABLE (metric text, label text, value double precision)
    LANGUAGE sql STABLE SECURITY DEFINER SET search_path = nela, pg_temp
    AS $$
    SELECT 'jobs_failed_24h', type, count(*)::double precision FROM job
     WHERE state = 'FAILED' AND finished_at > now() - interval '24 hours' GROUP BY type
    UNION ALL
    SELECT 'jobs_retrying', type, count(*)::double precision FROM job
     WHERE state = 'QUEUED' AND attempts > 0 GROUP BY type
    UNION ALL
    SELECT 'job_queue_oldest_seconds', '', coalesce(extract(epoch FROM now() - min(run_at)), 0)::double precision FROM job
     WHERE state = 'QUEUED' AND run_at <= now()
    UNION ALL
    SELECT 'pdf_render_p95_seconds', '',
           coalesce(percentile_cont(0.95) WITHIN GROUP (ORDER BY extract(epoch FROM finished_at - created_at)), 0)::double precision
      FROM job WHERE type = 'statements.render' AND state = 'SUCCEEDED' AND finished_at > now() - interval '24 hours'
    UNION ALL
    SELECT 'mail_bounces_24h', '', count(*)::double precision FROM delivery_event
     WHERE status = 'BOUNCED' AND created_at > now() - interval '24 hours'
    UNION ALL
    SELECT 'deadline_reminders_overdue', '', count(*)::double precision FROM deadline_reminders_due(current_date - 1)
    UNION ALL
    SELECT 'stripe_events_pending', '', count(*)::double precision FROM stripe_event
     WHERE NOT processed AND received_at < now() - interval '10 minutes'
    UNION ALL
    -- NF-02 proxy for the beta and the first season: wall-clock minutes from sign-up to the first
    -- statement sent to a tenant, median over the accounts that sent one in the last 90 days.
    -- (account and delivery_event are not forced for the owner, so this function sees all rows.)
    SELECT 'first_statement_median_minutes', '',
           coalesce(percentile_cont(0.5) WITHIN GROUP (ORDER BY minutes), 0)::double precision
      FROM (SELECT extract(epoch FROM min(d.created_at) - a.created_at) / 60 AS minutes
              FROM account a JOIN delivery_event d ON d.account_id = a.id
             GROUP BY a.id, a.created_at HAVING min(d.created_at) > now() - interval '90 days') firsts
    UNION ALL
    SELECT 'beta_comparisons_open', '', count(*)::double precision FROM beta_comparison WHERE status = 'OPEN'
    UNION ALL
    -- Stage 12: nightly reproducibility check (N5) – differences in the last run, and its age.
    SELECT 'reproducibility_differences', '', coalesce((SELECT differences FROM reproducibility_run
           WHERE finished_at IS NOT NULL ORDER BY started_at DESC LIMIT 1), 0)::double precision
    UNION ALL
    SELECT 'reproducibility_last_run_age_seconds', '', coalesce(extract(epoch FROM now() - (SELECT max(finished_at) FROM reproducibility_run)), -1)::double precision
    UNION ALL
    SELECT 'reproducibility_checked', '', coalesce((SELECT checked FROM reproducibility_run
           WHERE finished_at IS NOT NULL ORDER BY started_at DESC LIMIT 1), 0)::double precision
    UNION ALL
    -- Season figures: paying accounts, disputed statements (< 2 %) and support requests.
    SELECT 'paying_accounts', '', count(*)::double precision FROM billing_account
     WHERE subscription_status IN ('active', 'trialing', 'past_due') AND licence_until >= current_date
    UNION ALL
    SELECT 'statements_delivered_365d', '', count(DISTINCT tenant_statement_id)::double precision FROM delivery_event
     WHERE created_at > now() - interval '365 days'
    UNION ALL
    SELECT 'statements_disputed_365d', '', count(*)::double precision FROM statement_objection
     WHERE created_at > now() - interval '365 days'
    UNION ALL
    SELECT 'support_requests_30d', '', count(*)::double precision FROM support_request
     WHERE created_at > now() - interval '30 days'
    $$;
