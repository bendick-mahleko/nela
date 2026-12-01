-- Stage 11: tools for the beta. Off outside the beta (nela.beta.enabled); nothing else depends on them.

-- Codes for a free licence (operator creates them, infra/beta/create-beta-code.sh). Not account data:
-- a system table, read only through beta_code_redeem.
CREATE TABLE beta_code (
    code_hash      bytea       PRIMARY KEY,
    label          text        NOT NULL,
    licence_until  date        NOT NULL,
    max_uses       integer     NOT NULL DEFAULT 1 CHECK (max_uses >= 1),
    uses           integer     NOT NULL DEFAULT 0,
    created_at     timestamptz NOT NULL DEFAULT now()
);
REVOKE ALL ON beta_code FROM nela_app;

-- Uses a code once (atomically) and returns the licence end, or nothing if the code is unknown or used up.
CREATE FUNCTION beta_code_redeem(p_hash bytea)
    RETURNS date LANGUAGE sql VOLATILE SECURITY DEFINER SET search_path = nela, pg_temp
    AS $$ UPDATE beta_code SET uses = uses + 1 WHERE code_hash = p_hash AND uses < max_uses RETURNING licence_until $$;
REVOKE ALL ON FUNCTION beta_code_redeem(bytea) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION beta_code_redeem(bytea) TO nela_app;

-- Parallel run: the landlord's original statement per tenancy next to NELA's figures.
CREATE TABLE beta_comparison (
    account_id        uuid          NOT NULL REFERENCES account (id),
    period_id         uuid          NOT NULL REFERENCES period (id) ON DELETE CASCADE,
    tenancy_id        uuid          NOT NULL,
    original_total    numeric(11,2),
    original_balance  numeric(11,2),
    explanation       text,
    status            text          NOT NULL DEFAULT 'OPEN' CHECK (status IN ('OPEN', 'MATCH', 'EXPLAINED')),
    version           integer       NOT NULL DEFAULT 1,
    updated_at        timestamptz   NOT NULL DEFAULT now(),
    PRIMARY KEY (period_id, tenancy_id)
);
CREATE INDEX beta_comparison_account_idx ON beta_comparison (account_id, period_id);
-- Not forced for the owner: ops_metrics() counts open comparisons across accounts (counts only).
ALTER TABLE beta_comparison ENABLE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON beta_comparison
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());

-- Feedback, with the price and trace-appendix questions of the beta.
CREATE TABLE beta_feedback (
    id                     uuid          PRIMARY KEY,
    account_id             uuid          NOT NULL REFERENCES account (id),
    user_id                uuid          NOT NULL REFERENCES app_user (id),
    topic                  text          NOT NULL CHECK (topic IN ('GENERAL', 'BUG', 'PRICE', 'TRACE_APPENDIX')),
    message                text          NOT NULL,
    page                   text,
    price_opinion          numeric(9,2),
    trace_appendix_wanted  boolean,
    created_at             timestamptz   NOT NULL DEFAULT now()
);
CREATE INDEX beta_feedback_account_idx ON beta_feedback (account_id, created_at);
ALTER TABLE beta_feedback ENABLE ROW LEVEL SECURITY;
ALTER TABLE beta_feedback FORCE ROW LEVEL SECURITY;
CREATE POLICY account_isolation ON beta_feedback
    USING (account_id = current_account_id()) WITH CHECK (account_id = current_account_id());

-- Account deletion (ADR 0011) covers the beta tables too.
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

-- Operational figures (ADR 0013) plus the beta measures.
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
    $$;
