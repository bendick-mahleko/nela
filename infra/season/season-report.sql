-- Weekly season report for the operator (Stage 12, docs/ops/launch.md). Run as the PostgreSQL superuser on
-- the database server: psql -d nela -f season-report.sql. Counts only – no tenant names, amounts or notes,
-- except the objection notes of the last week (read them, don't forward them).

\echo '== Reproducibility runs, last 14 nights (every run must show 0 differences)'
SELECT started_at::date AS night, checked, differences, finished_at IS NOT NULL AS finished
  FROM nela.reproducibility_run
 WHERE started_at > now() - interval '14 days'
 ORDER BY started_at DESC;

\echo '== Statements delivered and disputed per week (target: under 2 % disputed)'
WITH delivered AS (
       SELECT tenant_statement_id, min(occurred_on) AS day
         FROM nela.delivery_event
        WHERE status IN ('SENT', 'DELIVERED', 'HANDED_OVER')
        GROUP BY tenant_statement_id)
SELECT date_trunc('week', d.day)::date AS week,
       count(*) AS delivered,
       count(o.id) AS disputed,
       round(100.0 * count(o.id) / nullif(count(*), 0), 1) AS disputed_percent
  FROM delivered d LEFT JOIN nela.statement_objection o ON o.tenant_statement_id = d.tenant_statement_id
 WHERE d.day > current_date - 120
 GROUP BY 1 ORDER BY 1 DESC;

\echo '== Objections by outcome'
SELECT outcome, count(*) AS objections, count(*) FILTER (WHERE updated_at > now() - interval '7 days') AS changed_last_week
  FROM nela.statement_objection GROUP BY outcome ORDER BY outcome;

\echo '== Notes of objections recorded last week (look for a common cause)'
SELECT created_at::date AS recorded, outcome, left(note, 200) AS note
  FROM nela.statement_objection
 WHERE created_at > now() - interval '7 days' AND note IS NOT NULL
 ORDER BY created_at DESC;

\echo '== Support requests per week and topic'
SELECT date_trunc('week', created_at)::date AS week, topic, count(*) AS requests
  FROM nela.support_request
 WHERE created_at > now() - interval '120 days'
 GROUP BY 1, 2 ORDER BY 1 DESC, 2;

\echo '== Sign-ups, paying accounts and finalised statements per week'
SELECT w.week,
       (SELECT count(*) FROM nela.account a WHERE date_trunc('week', a.created_at)::date = w.week) AS sign_ups,
       (SELECT count(*) FROM nela.statement_version v WHERE date_trunc('week', v.finalised_at)::date = w.week) AS finalised
  FROM (SELECT generate_series(date_trunc('week', now() - interval '12 weeks'), date_trunc('week', now()), interval '1 week')::date AS week) w
 ORDER BY w.week DESC;
SELECT count(*) AS paying_accounts FROM nela.billing_account
 WHERE subscription_status IN ('active', 'trialing', 'past_due') AND licence_until >= current_date;

\echo '== Failed jobs in the last 7 days, by type'
SELECT type, count(*) AS failed FROM nela.job
 WHERE state = 'FAILED' AND finished_at > now() - interval '7 days'
 GROUP BY type ORDER BY failed DESC;
