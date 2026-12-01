-- Stage 10: operational figures for monitoring (NF-07). Counts and durations across all accounts,
-- never account data: SECURITY DEFINER so the API can read them without an account scope.
CREATE FUNCTION ops_metrics()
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
    $$;
REVOKE ALL ON FUNCTION ops_metrics() FROM PUBLIC;
GRANT EXECUTE ON FUNCTION ops_metrics() TO nela_app;
