# ADR 0015 – Launch and first season

Status: accepted, 1 Dec 2026 (build plan Stage 12)

## Context

Stage 12 is the launch on 2 January 2028 and the first season (January – May 2028): most landlords prepare their 2027
statements in these months, and an error now costs trust that is hard to win back. The plan asks for a deploy freeze,
a check that frozen statements stay reproducible, support, and tracking of the season targets (fewer than 2 % of
delivered statements disputed, BR-02's objection period). Like the beta, the season is fix-only (ADR 0014).

## Decisions

- **Reproducibility check in production, read-only, every night** (04:00 Berlin, job
  `statements.verify-reproducibility` in the worker, `NELA_REPRODUCIBILITY_ENABLED`). For every finalised statement
  version it recalculates the result from the stored input snapshot with the stored rule-set version and compares
  the result hash (N5). It runs per account inside that account's RLS scope (`all_account_ids()`, a SECURITY DEFINER
  function that returns ids only) and stores counts and the ids of differing versions in the system table
  `reproducibility_run` – no amounts, no names. *Rejected:* recalculating on a staging copy of production: it would
  copy tenants' personal data to staging (ADR 0004, GDPR minimisation) for no gain, since the check only reads.
  A difference pages (`NelaReproducibilityDifference`) and blocks releases until explained.
- **Objections** are recorded per tenant statement after delivery (`statement_objection`: received on, outcome
  OPEN / CORRECTED / REJECTED / WITHDRAWN, a note; owner only, ETag). NELA shows the objection deadline
  (12 months after the earliest SENT / DELIVERED / HANDED_OVER day, `Deadlines.objectionUntil`) and marks late
  objections; the decision whether to accept a late one stays with the landlord. A justified objection leads to a
  correction, which is a new statement version as before (ADR 0010). Not forced RLS, so `ops_metrics()` can count.
- **Support** is a form on `/hilfe` that mails the support mailbox (`NELA_SUPPORT_EMAIL`, Reply-To the landlord)
  and stores the request (`support_request`, part of the export and of `delete_account`). No ticket system: one
  operator, one mailbox. The text may name tenants, so it is never logged.
- **Season figures in `ops_metrics()`**: statements delivered and disputed in the last 365 days (alert above 2 % once
  at least 50 were delivered), support requests in 30 days, paying accounts, and the reproducibility figures. The
  weekly look is `infra/season/season-report.sql` (counts per week, no tenant data).
- **Deploy freeze 1 January – 31 March**: only patch releases of the running minor (`v1.0.4 → v1.0.5`) go to
  production; anything else needs an annotated tag with `Freeze-Exception: <reason>` (the launch release itself).
  Enforced in CI by `infra/release/freeze-check.sh` (tested by `freeze-check.test.sh`) before the production deploy
  job, which also needs the GitHub environment `production` (operator approval).

## Consequences

- Production deploys now go through CI (tag → staging → approval → production) instead of by hand.
- An engine or rule-set change that alters an old result is found within a day, even if a test missed it.
- The dispute rate and support load are visible without reading tenants' data.
