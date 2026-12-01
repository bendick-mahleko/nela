# Beta runbook (build plan Stage 11)

Written for the NELA operator running the beta. **Nov – mid Dec 2027, 6 weeks.** 30 landlords redo their 2026
statements in production, in parallel with the originals, to prove the results. Fix-only: no new features; every
change goes through the full reference-case suite.

## Before the start (October)

1. Production is live (Stage 10) with `NELA_BETA_ENABLED=true` and `NELA_BILLING_ENABLED=true` (test or live keys;
   beta landlords don't pay).
2. Create one beta code per landlord (or one per club with `max-uses`), valid until 31 Mar 2028:
   `infra/beta/create-beta-code.sh "Name / Herkunft" 2028-03-31 [uses]`. The code is shown once.
3. Recruit through personal networks and, if the partnership question is answered, a Haus & Grund club. Target 30
   accounts, at least 10 with a tenant change, 5 with heating results from a metering service, 5 with gas or oil
   heating (CO2 split), 3 with more than 6 units.

## Onboarding mail (per landlord)

Link to `https://nela-app.de/registrieren`, the beta code, what we ask for: redo the 2026 statement in NELA, type the
figures of the original statement into "Abgleich" on the review step, explain every difference, answer the two
questions on the feedback page. Promise: data stays in Germany, export and deletion at any time, no payment.

## The parallel run (exit gate: beta statements match or every difference is explained)

- On "Entwurf prüfen", each tenant has a row: the landlord enters total costs and result of the original statement.
  NELA shows the difference; the row stays **open** until it matches or has a written explanation. A fix in the data
  closes it by itself.
- Weekly: `psql -d nela -f infra/beta/beta-report.sql` (as superuser on the database server). Contact landlords with
  open rows. Every explained difference is reviewed: a NELA error → fix + new reference case (never change expected
  values to fit the engine); an error in the original → note; a legal question → lawyer.
- The open count is also the gauge `nela_beta_comparisons_open` in Grafana.

## Usability sessions (NF-02: first statement in ≤ 60 min for at least 4 of 5)

Five first-time users, moderated, 75 minutes booked, screen and voice recorded with consent.

| Task | Material | Measure |
| --- | --- | --- |
| Sign up, set up a 3-unit house | printed sheet with the house | time, errors, help asked |
| Two tenancies with a change in one flat | lease extracts | time, errors |
| Enter 8 costs from receipts (2 e-invoices, 1 photo) | receipt pack | time; pre-fill used? |
| Keys, heating results from the CSV template | metering-service statement | time |
| Review, finalise, send | – | time to "versandt"; did they understand the hints? |

Pass: at least 4 of 5 finish within 60 minutes of active work. Note every stumble in a table (screen, what happened,
severity); fixes are prioritised in the weekly triage. The median from the field is
`nela_first_statement_median_minutes` (sign-up to first statement sent; wall-clock, so a proxy only).

## Price test (decide before launch, Dec 2027)

- The feedback page asks what NELA would be worth per year; the report shows answers, median and how many are at
  or above 59 €.
- Checkout clicks per price model: half of the beta period with `NELA_PRICE_MODEL=FLAT`, half with `PER_UNIT`
  (restart with the other value on 1 Dec); the report counts `billing.checkout.started` per model; completed
  payments in the Stripe dashboard (test mode).
- Decision recorded in `docs/beta/decisions.md` with the numbers.

## Trace appendix (decide from the beta)

The feedback page asks whether tenants should get the calculation steps; landlords can also try the setting under
"Abschließen und versenden". Decision in `docs/beta/decisions.md`; the setting stays either way.

## Load test (December, 3× the expected peak)

Expected January peak: 50 landlords at the same time → 150 virtual users against staging (production-like):

    python3 infra/load/make-accounts.py --base https://staging.nela-app.de --mailpit <staging mail API> --count 150
    docker run --rm -i -e BASE_URL=https://staging.nela-app.de -e VUS=150 -e LOAD_ACCOUNTS=... grafana/k6:1.3.0 run - < infra/load/season.js

Thresholds: errors < 1 %, every request p95 < 1.5 s, calculation p95 < 3 s. Local smoke run on 1 Dec 2026 (10
users, 75 s): 0 % errors, calculation p95 71 ms. If the staging run fails, decide on the second app server (Stage 12).

## Weekly triage (fix-only)

Bugs from feedback, comparisons and sessions: severity, fix, reference case if the engine was involved, deploy on
Tuesdays. No feature requests are built in the beta; they go to the Release 1.1 list.

## Exit gate (MVP go-live checklist)

All Must requirements pass their acceptance criteria; 30+ reference cases match the lawyer-checked results; the lawyer
has signed off rule set, statement template, cover letter and terms; beta statements match or every difference is
explained (report: no open rows); the restore test passed.
