-- Security review before the pen test (Dec 2026, docs/security/asvs-l1.md). Expand only.

-- 1. A child row's parent must belong to the same account. The single-column foreign keys stay (dropping
--    them would be a contract step); the composite ones below add the account. RLS WITH CHECK only checks a
--    row's own account_id and foreign-key checks ignore RLS, so without these a service that skipped its
--    RLS lookup could attach a row to another account's property, period or statement.
--    PostgreSQL checks the existing rows of a new foreign key as the table owner, and FORCE ROW LEVEL SECURITY
--    still hides rows from the owner during that check: a forced child table looked empty (nothing checked)
--    and a forced parent hid its rows from an unforced child (delivery_event failed on real data). So FORCE
--    is lifted for this migration's transaction only and restored right after the keys.
SELECT set_config('nela.v14_forced', coalesce(string_agg(c.oid::text, ','), ''), true)
FROM pg_class c
WHERE c.relnamespace = current_schema()::regnamespace AND c.relkind = 'r' AND c.relforcerowsecurity;
DO $$
DECLARE t oid;
BEGIN
    FOR t IN SELECT unnest(string_to_array(current_setting('nela.v14_forced'), ','))::oid LOOP
        EXECUTE format('ALTER TABLE %s NO FORCE ROW LEVEL SECURITY', t::regclass);
    END LOOP;
END $$;

ALTER TABLE property ADD CONSTRAINT property_account_id_key UNIQUE (account_id, id);
ALTER TABLE unit ADD CONSTRAINT unit_account_id_key UNIQUE (account_id, id);
ALTER TABLE tenancy ADD CONSTRAINT tenancy_account_id_key UNIQUE (account_id, id);
ALTER TABLE receipt ADD CONSTRAINT receipt_account_id_key UNIQUE (account_id, id);
ALTER TABLE period ADD CONSTRAINT period_account_id_key UNIQUE (account_id, id);
ALTER TABLE statement_version ADD CONSTRAINT statement_version_account_id_key UNIQUE (account_id, id);
ALTER TABLE tenant_statement ADD CONSTRAINT tenant_statement_account_id_key UNIQUE (account_id, id);
ALTER TABLE meter ADD CONSTRAINT meter_account_id_key UNIQUE (account_id, id);
ALTER TABLE deadline ADD CONSTRAINT deadline_account_period_id_key UNIQUE (account_id, period_id);

ALTER TABLE unit ADD CONSTRAINT unit_property_id_same_account
    FOREIGN KEY (account_id, property_id) REFERENCES property (account_id, id);
ALTER TABLE tenancy ADD CONSTRAINT tenancy_unit_id_same_account
    FOREIGN KEY (account_id, unit_id) REFERENCES unit (account_id, id);
ALTER TABLE prepayment ADD CONSTRAINT prepayment_tenancy_id_same_account
    FOREIGN KEY (account_id, tenancy_id) REFERENCES tenancy (account_id, id) ON DELETE CASCADE;
ALTER TABLE period ADD CONSTRAINT period_property_id_same_account
    FOREIGN KEY (account_id, property_id) REFERENCES property (account_id, id);
ALTER TABLE receipt ADD CONSTRAINT receipt_duplicate_of_same_account
    FOREIGN KEY (account_id, duplicate_of) REFERENCES receipt (account_id, id);
ALTER TABLE cost ADD CONSTRAINT cost_period_id_same_account
    FOREIGN KEY (account_id, period_id) REFERENCES period (account_id, id);
ALTER TABLE cost ADD CONSTRAINT cost_receipt_id_same_account
    FOREIGN KEY (account_id, receipt_id) REFERENCES receipt (account_id, id);
ALTER TABLE heating_result ADD CONSTRAINT heating_result_period_id_same_account
    FOREIGN KEY (account_id, period_id) REFERENCES period (account_id, id) ON DELETE CASCADE;
ALTER TABLE heating_result ADD CONSTRAINT heating_result_unit_id_same_account
    FOREIGN KEY (account_id, unit_id) REFERENCES unit (account_id, id) ON DELETE CASCADE;
ALTER TABLE heating_result ADD CONSTRAINT heating_result_tenancy_id_same_account
    FOREIGN KEY (account_id, tenancy_id) REFERENCES tenancy (account_id, id) ON DELETE CASCADE;
ALTER TABLE statement_version ADD CONSTRAINT statement_version_period_id_same_account
    FOREIGN KEY (account_id, period_id) REFERENCES period (account_id, id);
ALTER TABLE statement_version ADD CONSTRAINT statement_version_corrects_same_account
    FOREIGN KEY (account_id, corrects) REFERENCES statement_version (account_id, id);
ALTER TABLE tenant_statement ADD CONSTRAINT tenant_statement_version_id_same_account
    FOREIGN KEY (account_id, version_id) REFERENCES statement_version (account_id, id);
ALTER TABLE statement_document ADD CONSTRAINT statement_document_version_id_same_account
    FOREIGN KEY (account_id, version_id) REFERENCES statement_version (account_id, id);
ALTER TABLE statement_document ADD CONSTRAINT statement_document_tenant_statement_id_same_account
    FOREIGN KEY (account_id, tenant_statement_id) REFERENCES tenant_statement (account_id, id);
ALTER TABLE delivery_event ADD CONSTRAINT delivery_event_tenant_statement_id_same_account
    FOREIGN KEY (account_id, tenant_statement_id) REFERENCES tenant_statement (account_id, id);
ALTER TABLE deadline ADD CONSTRAINT deadline_period_id_same_account
    FOREIGN KEY (account_id, period_id) REFERENCES period (account_id, id) ON DELETE CASCADE;
ALTER TABLE deadline_reminder ADD CONSTRAINT deadline_reminder_period_id_same_account
    FOREIGN KEY (account_id, period_id) REFERENCES deadline (account_id, period_id) ON DELETE CASCADE;
ALTER TABLE erika_link ADD CONSTRAINT erika_link_default_property_id_same_account
    FOREIGN KEY (account_id, default_property_id) REFERENCES property (account_id, id);
ALTER TABLE erika_link_code ADD CONSTRAINT erika_link_code_default_property_id_same_account
    FOREIGN KEY (account_id, default_property_id) REFERENCES property (account_id, id);
ALTER TABLE erika_supplier ADD CONSTRAINT erika_supplier_property_id_same_account
    FOREIGN KEY (account_id, property_id) REFERENCES property (account_id, id) ON DELETE SET NULL (property_id);
ALTER TABLE beta_comparison ADD CONSTRAINT beta_comparison_period_id_same_account
    FOREIGN KEY (account_id, period_id) REFERENCES period (account_id, id) ON DELETE CASCADE;
ALTER TABLE statement_objection ADD CONSTRAINT statement_objection_tenant_statement_id_same_account
    FOREIGN KEY (account_id, tenant_statement_id) REFERENCES tenant_statement (account_id, id);
ALTER TABLE meter ADD CONSTRAINT meter_property_id_same_account
    FOREIGN KEY (account_id, property_id) REFERENCES property (account_id, id) ON DELETE CASCADE;
ALTER TABLE meter ADD CONSTRAINT meter_unit_id_same_account
    FOREIGN KEY (account_id, unit_id) REFERENCES unit (account_id, id) ON DELETE CASCADE;
ALTER TABLE meter_reading ADD CONSTRAINT meter_reading_meter_id_same_account
    FOREIGN KEY (account_id, meter_id) REFERENCES meter (account_id, id) ON DELETE CASCADE;

DO $$
DECLARE t oid;
BEGIN
    FOR t IN SELECT unnest(string_to_array(current_setting('nela.v14_forced'), ','))::oid LOOP
        EXECUTE format('ALTER TABLE %s FORCE ROW LEVEL SECURITY', t::regclass);
    END LOOP;
END $$;

-- 2. delete_account removes a user only when no other account has them. The membership check ran under the
--    deleted account's scope and so never saw other memberships; only the foreign key on account_user kept
--    such users (and the rollback of the sub-block their tokens). Now the check runs under the user's scope.
CREATE OR REPLACE FUNCTION delete_account(p_account uuid)
    RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = nela, pg_temp
    AS $$
DECLARE
    v_user uuid;
    v_users uuid[];
    v_prev_user text := current_setting('app.user_id', true);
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
        -- Forced RLS on account_user: under the deleted account's scope the user's other memberships are
        -- invisible. The user scope (policy: user_id = current_app_user_id()) shows all of them.
        PERFORM set_config('app.user_id', v_user::text, true);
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
    PERFORM set_config('app.user_id', coalesce(v_prev_user, ''), true);
END
$$;

-- 3. Operational figure for the daily purge of finished jobs (ADR 0013: new background work gets a figure).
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
    UNION ALL
    -- Security review (Dec 2026): finished jobs are purged daily (payloads hold names and addresses).
    SELECT 'jobs_past_retention', '', count(*)::double precision FROM job
     WHERE (state = 'SUCCEEDED' AND finished_at < now() - interval '7 days')
        OR (state = 'FAILED' AND finished_at < now() - interval '30 days')
    $$;
REVOKE ALL ON FUNCTION ops_metrics() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION ops_metrics() TO nela_app;
