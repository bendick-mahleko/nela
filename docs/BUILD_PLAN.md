# NELA – Build plan

The full plan (14 stages, exit gates, traceability) is the shared document
[NELA – Build Plan](https://claude.ai/artifact/1sxTk1yZthC1rQXDy5NDj8). This file tracks the status in the repository.

| Stage | Content | Target | Status |
| --- | --- | --- | --- |
| 1 | Foundations and walking skeleton | Dec 2026 – mid Jan 2027 | Done locally; staging deploy waits for the one-time set-up |
| 2 | Calculation engine core (`nela-calc`) | mid Jan – Mar 2027 | Done (engine conventions in ADR 0005; ⚖ items for the Stage 3 review) |
| 3 | Rule sets and reference cases | Apr 2027 | Done; lawyer review package ready, BR-08 question to send |
| 4 | Accounts, property and tenancy setup | May 2027 | Done (ADR 0007) |
| 5 | Cost entry and receipts | Jun 2027 | Done (ADR 0008) |
| 6 | Calculation, heating import and draft review | Jul 2027 | Done (ADR 0009); staging check of the 3-unit house waits for the staging set-up |
| 7 | Finalise, PDFs and delivery | Aug 2027 | Done (ADR 0010); templates sent to the lawyer by you |
| 8 | Licence, deadlines, carry-over, account lifecycle | Sep 2027 | Done (ADR 0011); Stripe test-mode run on staging after set-up |
| 9 | ERIKA link | Oct 2027 | NELA side done (ADR 0012); ERIKA side to be built in ERIKA's repository |
| 10 | Production readiness | Oct 2027 | Prepared (ADR 0013); production deploy and production restore drill wait for the one-time set-up |
| 11 | Beta | Nov – Dec 2027 | Tools ready (ADR 0014); the beta itself runs Nov – Dec 2027 |
| 12 | Launch and first season | Jan – May 2028 | Season tooling ready (ADR 0015); launch on 2 Jan 2028 and the season itself are run by you (`docs/ops/launch.md`) |
| 13 | Release 1.1 | Jun – Oct 2028 | Not started |
| 14 | Release 2 | Nov 2028 – Jan 2029 | Not started |

## Stage 1 – exit gate

| Gate item | Evidence |
| --- | --- |
| A request reaches `nela-api`, writes to the `nela` database and bucket, and a worker job runs | `WalkingSkeletonIT`; local stack: `/api/v1/health` UP through nela-web, worker log "Startup probe … processed", probe object in the bucket |
| ERIKA's credentials can't open NELA's database or bucket, and the reverse | `NeighbourIsolationIT` (simulated ERIKA on the same PostgreSQL and S3); `create-nela.sql` prints `f \| f` |
| Modulith and RLS tests green | `ModularityTest`, `TenancyDatabaseIT`, `DatabaseRolesIT` |
| `nela-calc` has no Spring, database or clock dependency | `CalcPurityTest` (checked to fail on `LocalDate.now()` and `java.sql`) |
| Wizard shell, German texts, accessible from 375 px | Playwright `skeleton.spec.ts` with axe (WCAG 2.1 AA), desktop and 375 px |
| CI/CD from ERIKA's templates | `.github/workflows/ci.yml`; first run needs the GitHub secrets in `docs/ops/staging.md` |

## Stage 2 – exit gate

| Gate item | Evidence |
| --- | --- |
| First 10 reference cases match to the cent | `ReferenceCaseTest` over `nela-calc/src/test/resources/reference-cases/rc01–rc10.json` (move-out 30 Apr = 120/365, vacancy, tenant change, partial-year insurance, not-agreed item, mixed invoice, non-passable items, all six keys, prepayment changes, leap year with heating import); expected values computed independently |
| Property tests find no counterexample | `EnginePropertiesTest`, 4 invariants × 400 random buildings; a planted bug was caught |
| 95 % line coverage in `nela-calc` | Kover gate in `check`: 99.5 % |
| 10 units well under 3 s | `PerformanceTest`: 10 units, 20 tenancies, 40 costs in about 0.1 s (cold) |
| Every value has a trace | Trace entries for spread costs, shares, vacancy, labour, heating, CO2, prepayments, balance, suggestions, rounding |

Open for Stage 3: the lawyer-reviewed `RuleSet2026` and `RuleSet2027` replace the test rule set; § 9b HeizkostenV
degree days for unit results at a tenant change; the CO2 tables; the ⚖ items in ADR 0005.

## Stage 3 – exit gate

| Gate item | Evidence |
| --- | --- |
| `RuleSet2026` and `RuleSet2027` with versioned legal tables | `rulesets/2026`, `rulesets/2027` (catalogue, CO2 steps, § 9b degree days, texts); `RuleTablesTest` (ADR 0006) |
| CO2 model, cut-right hints, deadline rule | `Co2StepModel` (every step boundary in rc11–rc22, annualisation in rc33); hints for 15 % (BR-06) and 3 % (BR-07); `Deadlines` (BR-01, BR-02, AC-01) |
| 30+ reference cases green, checked against an independent calculation and spreadsheet | 34 cases; expected values from `tools/reference-calc` (Python, exact fractions, own transcription of the tables); `docs/legal/reference-cases.xlsx` with 375 formula lines, all matching |
| Reproducibility (NF-12) | `ReproducibilityTest`: full-result snapshots of all 34 cases; recalculation by recorded rule-set version |
| Rule-set package for the lawyer | `docs/legal/regelwerk-pruefung-2027.md` (rules, tables, 10 open questions, reference cases) |
| BR-08 question sent | Draft letter `docs/legal/frage-co2-5050.md`: **to be sent by you**; no RuleSet2028 until it is answered |

Coverage of `nela-calc`: 98.8 % (gate 95 %); 162 back-end tests.

## Stage 4 – exit gate

| Gate item | Evidence |
| --- | --- |
| A 3-unit property with two non-overlapping tenancies in one unit can be saved (PT-01, PT-03) | `PropertiesAndTenanciesIT`; Playwright `setup.spec.ts` in the browser |
| An area difference shows a warning (PT-02) | Area check on the property (`OK`/`MISMATCH`), shown live in the wizard |
| Items not agreed in the lease are stored (PT-04) | Lease checklist per tenancy; `agreedItems` |
| A helper can't reach owner functions | `RolesIT` (members, invitations, account, deleting properties: 403) |
| Closing the browser mid-step loses nothing (NF-03) | Autosave; Playwright reloads and finds every entry |
| Sign-up with terms and AVV, verification, optional 2FA, reset (AC-03, NF-04, NF-05) | `AuthIT`, `AuditChainIT` |
| Idempotency-Key and ETags (from Stage 1) | `PropertiesAndTenanciesIT` |

186 back-end tests and 16 browser tests (desktop and 375 px, axe on every page) pass.

## Stage 5 – exit gate

| Gate item | Evidence |
| --- | --- |
| All 17 BetrKV items selectable with a plain-language explanation (CE-01) | `CostsAndReceiptsIT`; the explanation shows under the category picker (`costs.spec.ts`) |
| An XRechnung pre-fills amount, date and supplier (CE-02) | `CostsAndReceiptsIT`: a file written with invoice-core's `InvoiceWriter` pre-fills supplier, number, date, gross amount, invoicing period and the suggested category |
| Only the passable part is allocated (CE-03) | `CostsAndReceiptsIT`: 1,000 € with 700 € passable → the tenant's line is 700 €, 300 € non-passable in the landlord summary |
| Labour share by type (CE-05) | Stored and validated (labour ≤ passable, type required) |
| A July–June invoice is spread into a calendar-year statement (CE-04) | `CostsAndReceiptsIT` through the engine: 730 € × 181/365 = 362.00 € |
| A repair invoice shows the "not passable" hint (CE-06) | `CostsAndReceiptsIT`, `costs.spec.ts` |
| Receipt upload with phone camera; EICAR rejected | Pre-signed upload, ClamAV in the worker (fail closed); `CostsAndReceiptsIT` with real ClamAV rejects EICAR and stores nothing; photo upload in `costs.spec.ts` (desktop and 375 px) |
| Account isolation | `CostsAndReceiptsIT` (periods, costs, receipts; a foreign receipt can't be attached); RLS on the new tables (`TenancyDatabaseIT`) |

200 back-end tests and 20 browser tests (desktop and 375 px, axe on every page) pass.

## Stage 6 – exit gate

| Gate item | Evidence |
| --- | --- |
| The 3-unit test property shows the same numbers as its reference case | `ReferenceCasesThroughApiIT`: all 33 reference cases with a released rule set are typed in through HTTP (property, units, tenancies, period, costs, heating, CO2, surcharge) and the draft matches the independent expectations to the cent; staging run after the one-time set-up |
| Imported heating amounts appear as a separate block (CA-04) | CSV template and import (`CalculationIT`, `review.spec.ts`); heating block with provider and CO2 relief on each tenant's draft |
| A cost without a key blocks finalising but not calculating | `CalculationIT`: blocker `COST_WITHOUT_KEY`, amount in `unallocated`, other costs calculated; the review links to the cost (`review.spec.ts`) |
| Key review, consumption and custom keys (CA-01, UC-04) | Distribution step; consumption per tenancy and vacancy (`CalculationIT`) |
| Warnings with rule reference, hints acknowledged, trace on every number (CA-02, CA-03, CA-07) | Review step: blockers and hints, `<details>` formula behind each amount, tenant/vacancy/landlord split per cost |
| CO2 split and surcharge slider (CA-06, CA-08) | Period settings; `CalculationIT`, `review.spec.ts` |
| Account isolation | `CalculationIT`; RLS on `heating_result` (`TenancyDatabaseIT`) |

247 back-end tests (33 of them the reference cases through the API) and 26 browser tests (desktop and 375 px, axe on every page) pass.

## Stage 7 – exit gate

| Gate item | Evidence |
| --- | --- |
| Statement, cover letter and landlord summary templates ready for the lawyer by 31 Aug 2027 | Template `2027.1` (texts in JSON, ADR 0010); review package `docs/legal/vorlagen-pruefung-2027.md` with samples in `docs/legal/muster/` and 10 questions: **to be sent by you** |
| A finalised statement can't be changed | Period locked; the app role has no UPDATE/DELETE on the statement tables, even raw SQL fails (`StatementsIT`); later master-data changes don't touch the version; recalculation from the stored snapshot gives the same result (N5) |
| Landlord summary = sum of tenant statements + landlord share (OD-05) | `StatementsIT` (version and CSV), `StatementPdfTest` |
| Delivery date stored per tenant (OD-04) | Append-only delivery events: email queued → sent → delivered (signed webhook) or bounced; post and hand delivery with the day (`StatementsIT`, `dispatch.spec.ts`) |
| A 10-unit PDF set renders in under 5 s (NF-08) | `StatementPdfTest`: 10 tenant PDFs, landlord summary and print bundle |
| PDF/A, mandatory content, layout snapshots | veraPDF PDF/A-2b on every document; BR-09 items checked in the text; text-layout snapshots in `src/test/resources/statement-snapshots` |
| Corrections as version n+1, earlier versions kept (NF-06) | `StatementsIT`; "korrigierte Abrechnung" in the PDF |

259 back-end tests and 30 browser tests (desktop and 375 px, axe on every page) pass.

## Stage 8 – exit gate

| Gate item | Evidence |
| --- | --- |
| The final PDF is locked until a Stripe test payment succeeds (AC-02) | `BillingIT`: finalising answers `LICENCE_REQUIRED` while calculating works; checkout for the per-unit price with card and SEPA; the signed `customer.subscription.created` event unlocks finalising and the PDFs; an expired or cancelled licence locks again. Stripe is a local stand-in with exactly signed events; the run against Stripe's test mode follows on staging (`docs/ops/billing.md`) |
| Reminder emails go out on the right dates with a fake clock (AC-01) | `LifecycleIT`: the reminder run driven with fixed days – nothing the day before, 3-month mail on the day, once only, 1-month mail, nothing after delivery |
| The export contains all data and receipts (AC-03) | `LifecycleIT`: ZIP with every module's data, receipts and statement PDFs, no secrets; owner only, 7-day link |
| A carried-over period opens with all master data (AC-04) | `LifecycleIT`, `lifecycle.spec.ts`: next period with the right rule set, both tenancies and their prepayments, last year's keys suggested |
| Account deletion | `LifecycleIT`: closure confirmed by the account name, withdrawable, deleted after 30 days in every table (checked over all tables with `account_id`), users and files removed |
| Lawyer findings closed or scheduled | None received yet; template and rule-set packages are with you to send |

266 back-end tests and 36 browser tests (desktop and 375 px, axe on every page) pass.

## Stage 9 – exit gate

| Gate item | Evidence |
| --- | --- |
| A linked test user sends an ERIKA invoice and sees it as a draft cost in NELA | `ErikaLinkIT`: consent → one-time code → token exchange over mutual TLS → push → draft cost (`source = ERIKA`, no key, blocker until reviewed) in the open period, receipt scanned and stored like an upload, same invoice twice = one cost, supplier routed to another property; consent page in `erika.spec.ts` |
| An unlinked user can't | `ErikaLinkIT`: push without a token, with an unknown token, after revoking in NELA and after revoking from ERIKA → 401; codes only for registered return addresses, once, same address |
| A wrong certificate is rejected; NELA holds no ERIKA credentials | `ErikaLinkIT`: a client certificate from another CA or none fails the TLS handshake; internal endpoints don't exist on the public port; NELA's configuration holds only its own certificate and ERIKA's public CA certificate; codes and tokens only as hashes |
| ERIKA side (button, token store, push) | Specified in `docs/integration/erika-link.md`; **to be built in ERIKA's repository** (not changed from here, ADR 0004). End-to-end run once both sides are on staging |

269 back-end tests and 40 browser tests (desktop and 375 px, axe on every page) pass.

## Stage 10 – exit gate

| Gate item | Evidence |
| --- | --- |
| Production health checks green | `infra/production` (compose, Caddy, deploy with health checks and rollback), checked in CI; **the deploy itself follows the one-time set-up in `docs/ops/production.md`** |
| Restore test passed | `infra/backup/nela-restore-drill.sh`: rehearsal with the local stack passed (35 tables, identical counts, schema version, RLS); monthly drill on the production backup after the first deploy |
| ASVS L1 and WCAG findings closed or accepted | `docs/security/asvs-l1.md` (all L1 areas met; 3 accepted, pen test open for launch); `docs/accessibility/wcag-2.1-aa.md` (automated pass; untagged PDFs accepted; manual pass to be done by a person) |
| Playwright end-to-end flow setup → costs → finalise → send for a 3-unit house | `full-flow.spec.ts` through the screens only, desktop and 375 px, axe on every step, against the production-like stack |
| Backups, monitoring, alerts | Dump, bucket copy, drill with textfile metrics and systemd timers; `nela-alerts.yml` with promtool tests; `ops_metrics()` figures (`ProductionReadinessIT`) |
| Security | Breached-password check (`PasswordPolicyTest`); XXE and billion laughs (`ProductionReadinessIT`); Trivy: 0 high/critical in both images |
| Performance (NF-08) | `ProductionReadinessIT`: 10 units, 20 costs, uncached calculation p95 < 3 s, PDF set < 5 s |
| Legal pages | Terms, privacy notice, imprint, AVV as drafts for the lawyer (operator details to fill in) |

275 back-end tests and 44 browser tests (desktop and 375 px, axe on every page) pass.

## Stage 11 – beta tools (the beta runs Nov – Dec 2027)

| Beta item | Tool / evidence |
| --- | --- |
| Onboard 30 beta landlords with a free licence | Beta codes (`infra/beta/create-beta-code.sh`, redeemed under "Lizenz"); `BetaIT` |
| Parallel run: every difference fixed or explained | Comparison on the review step (OPEN / MATCH / EXPLAINED, recomputed on data changes); weekly `infra/beta/beta-report.sql`; gauge `nela_beta_comparisons_open`; `BetaIT`, `beta.spec.ts` |
| Usability sessions, ≤ 60 min for 4 of 5 (NF-02) | Session protocol in `docs/beta/README.md`; field proxy `nela_first_statement_median_minutes` |
| Price test (€59 flat vs €19 per unit) | Willingness-to-pay question on the feedback page; checkout clicks audited per price model; `docs/beta/decisions.md` |
| Trace appendix decision | Question on the feedback page; existing setting |
| Load test, 3× the expected peak | `infra/load/season.js` (k6, NF-08 thresholds) + `make-accounts.py`; local smoke run: 0 % errors, calculation p95 71 ms |
| Fix-only | Weekly triage in `docs/beta/README.md` |

**To be done by you during the beta:** recruiting, the five moderated sessions, the weekly report and triage,
switching the price model halfway, the December load test on staging, the decisions in `docs/beta/decisions.md`,
and the go-live checklist (lawyer sign-off, restore test on production).

279 back-end tests and 48 browser tests (desktop and 375 px, axe on every page) pass.

## Stage 12 – season tooling (launch 2 Jan 2028, season Jan – May 2028)

| Season item | Tool / evidence |
| --- | --- |
| Launch release on 2 January | Production deploy job in CI (tag → staging → approval in environment `production` → freeze check → deploy with rollback); runbook `docs/ops/launch.md` (scaling, Stripe live, beta off, support mailbox) |
| Deploy freeze 1 Jan – 31 Mar, fixes only | `infra/release/freeze-check.sh` (patch releases or `Freeze-Exception:` tag), 11 cases in `freeze-check.test.sh` run in CI |
| Frozen statements stay reproducible (N5) | Nightly read-only check in production, per account (`ReproducibilityCheck`, `reproducibility_run`); alert `NelaReproducibilityDifference`; `SeasonIT` finds a changed result hash |
| Under 2 % of statements disputed; objection period (BR-02) | Objections per tenant on the delivery step (deadline shown, late ones marked, owner only); `nela_statements_disputed_365d` / `_delivered_365d`, alert `NelaDisputeRateHigh`; `SeasonIT`, `season.spec.ts` |
| Support | `/hilfe` form → support mailbox with Reply-To the landlord, counted (`nela_support_requests_30d`), in the export and account deletion; `SeasonIT`, `season.spec.ts` |
| Weekly monitoring look | `infra/season/season-report.sql` (counts only) and the alerts in group `nela-season` (promtool tests) |

**To be done by you:** the launch on 2 January (`docs/ops/launch.md`), the Monday reports, answering support, and
the season review in June.

282 back-end tests and 52 browser tests (desktop and 375 px, axe on every page) pass.

## Deviations from the plan

- **`platform-commons` does not exist as a library.** NELA adapts ERIKA's platform code into `de.nela.platform`
  (ADR 0002). ERIKA is unchanged.
- **`Idempotency-Key` and ETags** moved from Stage 1 to Stage 4, with the first endpoints that create or edit records.
- **Breached-password check** (ERIKA has it) moved to Stage 10 and is done there.
- **Draft recalculation** runs on request with an input-hash cache instead of a debounced background job: the
  engine takes about 0.1 s for 10 units (ADR 0009).
- **PDFs with PDFBox in the worker** (as ERIKA's report PDFs) instead of an HTML-to-PDF renderer (Gotenberg):
  PDF/A-2b with embedded fonts, no extra container. Tagged PDF (PDF/UA) moves to the accessibility pass in Stage 10
  (ADR 0010).
- **Billing, identity and audit are modules** beside the six feature modules (ADR 0001 revised in Stage 8);
  `platform-commons` doesn't exist (see above).
- **Staging deploy** needs the one-time set-up in `docs/ops/staging.md`, including two small changes in ERIKA's
  staging files (Caddy import and mount). These are deliberately not made from NELA.
