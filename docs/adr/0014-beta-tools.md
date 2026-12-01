# ADR 0014 – Beta tools

Status: accepted, 1 Dec 2026 (build plan Stage 11)

## Context

Stage 11 is a beta, not a build stage: 30 landlords redo their 2026 statements in parallel with the originals,
five moderated usability sessions, a price test, the trace-appendix decision and a load test. Fix-only: no new
features. The beta needs a few tools to be measurable.

## Decisions

- **Behind one switch** (`NELA_BETA_ENABLED`, off by default): the comparison, the feedback page and beta codes
  answer `BETA_DISABLED` (404) otherwise. Module `beta` (depends on `periods` only) plus the beta-code redemption in
  `billing`; removable after the beta without touching the product.
- **Beta codes** give a free licence: created by the operator (`infra/beta/create-beta-code.sh`, only the SHA-256 is
  stored in the system table `beta_code`), redeemed once (or `max_uses` times) through the SECURITY DEFINER function
  `beta_code_redeem`; the licence status is `beta`, a longer existing licence is kept.
- **Parallel run:** per tenancy the landlord enters total and result of the original statement; NELA compares with
  its current calculation. A row is MATCH, EXPLAINED (a written explanation) or OPEN; the status is recomputed when
  NELA's figures change, so a data fix closes a difference. RLS not forced on `beta_comparison`, so `ops_metrics()`
  can count open rows (counts only).
- **Feedback** with the willingness-to-pay question (price test) and the trace-appendix question; checkout clicks
  are audited with the price model (`billing.checkout.started`). The operator's report is a SQL file run as
  superuser (`infra/beta/beta-report.sql`); it names landlords, never tenants.
- **Measures:** `nela_first_statement_median_minutes` (sign-up to the first statement sent, from the not-forced
  `account` and `delivery_event` tables – a wall-clock proxy for NF-02; the sessions measure active time) and
  `nela_beta_comparisons_open`.
- **Load test:** k6 script `infra/load/season.js` (3× the expected peak, NF-08 thresholds) with
  `infra/load/make-accounts.py` for pre-verified test accounts (refuses production).

## Consequences

- Both beta tables are part of the export and of `delete_account`.
- After the beta: switch off; the tables stay as the record of the parallel run until the decisions are made.
