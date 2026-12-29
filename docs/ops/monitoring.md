# NELA monitoring and runbooks (NF-07, ADR 0013)

NELA's alerts run on ERIKA's monitoring stack (Prometheus, Alertmanager, Grafana, Uptime Kuma). Rules:
`infra/monitoring/nela-alerts.yml` (unit-tested with promtool in CI). Figures: the API's `/actuator/prometheus`
(`nela_*`, from `ops_metrics()` – counts only, no account data) and the backup scripts' textfile metrics.

## NelaSiteDown
`https://nela-app.de/api/v1/health` not UP for 2 minutes. Check `docker compose ps` in `/opt/nela`, the API log
(`docker compose logs nela-api`), Caddy, and the health components (database, bucket, worker heartbeat).

## NelaApiDown
Prometheus can't scrape the management port 8181. Container down or restarting (memory limit?): `docker stats`.

## NelaHighErrorRate
More than 1 % 5xx. Look for `requestId`s in the API log; recent deploy → `./deploy.sh <previous tag>`.

## NelaCalculationErrors
A calculation threw. The engine never should: take the period id from the log, export the input snapshot
(`PeriodInputJson`), reproduce in a unit test, fix, add a reference case if the input is legitimate.

## NelaCalculationSlow / NelaPdfSlow
p95 above 3 s / 5 s (NF-08). CPU on the app server (two JVMs), database latency, very large properties.

## NelaPdfJobsFailing / NelaJobsFailing
`SELECT type, last_error, count(*) FROM job WHERE state = 'FAILED' GROUP BY 1, 2;` Errors carry no tenant data.
Fix the cause, then re-queue: `UPDATE job SET state = 'QUEUED', attempts = 0, run_at = now() WHERE id = …;`
(handlers are idempotent).

## NelaMailFailing / NelaMailBounces
SMTP provider reachable? Credentials? Bounces: the landlord sees "nicht angekommen" and can send by post.

## NelaRemindersNotSent
Yesterday's deadline reminders are still due: is `nela-worker` running (the 07:00 run is in the worker)? The
reminder run can be started again safely (reminders are written once per period and kind).

## NelaJobQueueStuck
The oldest job waits more than 15 minutes: worker down, stuck lease, or database locks.

## NelaStripeEventsPending
Stripe events stored but not applied after 10 minutes: worker down or a failing `billing.stripe-event` job.

## NelaJobRetentionNotRun
Succeeded jobs older than 7 days or failed ones older than 30 days are still in `job`: the worker's daily purge
(03:15, `JobRetention`) didn't run. Check the worker log for "Purged … finished jobs"; job payloads hold names and
email addresses, so they must not pile up.

## NelaReproducibilityDifference
A frozen statement no longer recalculates to its stored result (N5). **Freeze deploys.** The run's
`failed_versions` (`SELECT * FROM reproducibility_run ORDER BY started_at DESC LIMIT 1`) name the versions; recalculate
one with its input snapshot in a test: a changed engine or rule set without a new version is a release blocker – roll
back. Landlords' statements are unaffected (they are frozen PDFs), but corrections would calculate differently.

## NelaReproducibilityNotRun
The 04:00 run in the worker didn't finish: worker down, or a failing `statements.verify-reproducibility` job.

## NelaDisputeRateHigh
More than 2 % of delivered statements carry an objection. Read the objections' notes and support requests with
topic STATEMENT; look for a common cause (a rule, a template text, a calculation) and fix it with a reference case.

## NelaBackupFailed / NelaBackupMissing / NelaRestoreDrillFailed
See `journalctl -u nela-pg-dump` (or `nela-bucket-replicate`, `nela-restore-drill`) and docs/ops/production.md.
