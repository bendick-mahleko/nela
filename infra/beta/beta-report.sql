-- Beta report for the operator (Stage 11, docs/beta/README.md). Run as the PostgreSQL superuser on the
-- database server: psql -d nela -f beta-report.sql. Reads across accounts; never share the output
-- outside the team (it names landlords, not tenants).

\echo '== Beta accounts and licences'
SELECT a.name AS account, b.licence_until, b.subscription_status, a.created_at::date AS signed_up
  FROM nela.account a LEFT JOIN nela.billing_account b ON b.account_id = a.id
 WHERE b.subscription_status = 'beta'
 ORDER BY a.created_at;

\echo '== Parallel run: comparisons per account (exit gate: no OPEN left)'
SELECT a.name AS account,
       count(*) FILTER (WHERE c.status = 'MATCH')     AS match,
       count(*) FILTER (WHERE c.status = 'EXPLAINED') AS explained,
       count(*) FILTER (WHERE c.status = 'OPEN')      AS open
  FROM nela.beta_comparison c JOIN nela.account a ON a.id = c.account_id
 GROUP BY a.name ORDER BY open DESC, a.name;

\echo '== Explained differences (to review with the lawyer / for reference cases)'
SELECT a.name AS account, c.original_total, c.original_balance, c.explanation
  FROM nela.beta_comparison c JOIN nela.account a ON a.id = c.account_id
 WHERE c.status = 'EXPLAINED' ORDER BY a.name;

\echo '== Time to the first statement sent (NF-02 proxy, minutes)'
SELECT round(percentile_cont(0.5) WITHIN GROUP (ORDER BY minutes)::numeric, 0) AS median_minutes, count(*) AS accounts
  FROM (SELECT extract(epoch FROM min(d.created_at) - a.created_at) / 60 AS minutes
          FROM nela.account a JOIN nela.delivery_event d ON d.account_id = a.id GROUP BY a.id, a.created_at) t;

\echo '== Price test: willingness to pay per year (EUR)'
SELECT count(price_opinion) AS answers, round(avg(price_opinion), 2) AS average,
       percentile_cont(0.5) WITHIN GROUP (ORDER BY price_opinion) AS median,
       count(*) FILTER (WHERE price_opinion >= 59) AS at_least_59
  FROM nela.beta_feedback WHERE price_opinion IS NOT NULL;

\echo '== Price test: checkout clicks per price model (completed payments: Stripe dashboard)'
SELECT payload->>'priceModel' AS price_model, count(*) AS checkout_clicks, count(DISTINCT account_id) AS accounts
  FROM nela.audit_log WHERE action = 'billing.checkout.started' GROUP BY 1;

\echo '== Trace appendix in tenant PDFs: wanted?'
SELECT trace_appendix_wanted, count(*) FROM nela.beta_feedback
 WHERE trace_appendix_wanted IS NOT NULL GROUP BY 1;

\echo '== Feedback (newest first)'
SELECT f.created_at::date AS day, a.name AS account, f.topic, f.page, left(f.message, 200) AS message
  FROM nela.beta_feedback f JOIN nela.account a ON a.id = f.account_id
 ORDER BY f.created_at DESC LIMIT 100;
