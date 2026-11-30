# NELA – notes for Claude Code

Plan: `docs/BUILD_PLAN.md` (status) and the shared build-plan document it links. Decisions: `docs/adr/`. Setup: `docs/dev-setup.md`.

## Commands
- Back end (from `backend/`): `./gradlew check` (format, engine purity, all tests; needs Docker), `./gradlew spotlessApply`.
- Front end (from `frontend/`): `pnpm lint`, `pnpm typecheck`, `pnpm format`, `pnpm build`, `pnpm test:e2e`.
- Local stack: `docker compose -f infra/local/compose.yml [--profile app] up -d [--build]` (ports 5442, 9100, 8180, 3100).

## Rules
- NELA is isolated from ERIKA (ADR 0004): own database `nela`, own bucket, own credentials, `NELA_` variables. The only
  path between the apps is ERIKA pushing a supplier invoice after the user linked the accounts (Stage 9). Never read
  ERIKA's data and never change ERIKA's repository from here.
- `nela-calc` is pure (ADR 0001): only the Kotlin standard library and `java.lang/math/time/util`; no Spring, database,
  IO, clock or randomness (`CalcPurityTest`). Money is `BigDecimal`, never floating point.
- Engine conventions are in ADR 0005 (rounding once per line from the exact value, 4 decimals for stored
  intermediates, output sorted by ids). Every computed value gets a trace entry. Blockers never stop calculating:
  amounts that can't be allocated go to `unallocated`, so the landlord summary always adds up.
- Reference cases are JSON in `backend/nela-calc/src/test/resources/reference-cases`; expected values are computed
  independently of the engine, never copied from its output. A change that alters a reference result needs a reason.
- Legal content (passable categories, CO2 tables, texts) belongs to a `RuleSet` version; old rule sets are never
  edited (N4). `TestRules` is for tests only.
- Contract first: change `api/openapi.yaml` before code; never edit generated code (`backend/nela-api/build/generated`,
  `frontend/src/lib/api/schema.d.ts`).
- Module boundaries (Spring Modulith, `ModularityTest`): feature modules use published interfaces or events, never
  another module's tables. Allowed dependencies are in each `package-info.java` and ADR 0001.
- Every account table: `account_id NOT NULL` (or via its parent), an index, RLS forced, a policy on
  `current_account_id()` (`TenancyDatabaseIT`; system tables are listed there with a reason). The app role is
  `nela_app` (no DDL); migrations run as `nela_owner` and are expand-then-contract only.
- Scope a transaction to an account only with `TenantContext.enterAccount`; never take the account from the request.
- Platform code is adapted from ERIKA (ADR 0002); each such file names its origin. Keep behaviour in step.
- invoice-core comes from ERIKA's source at the commit in `invoice-core.pin` (ADR 0003).
- Jobs: `JobHandler` implementations must be idempotent; enqueue inside the creating transaction.
- Errors: RFC 9457 problem details with a stable `code` (`NelaException`).
- Never log tenant names, amounts or receipt content.
- UI texts only in `frontend/messages/de.json` (NF-11); German UI. Every page passes axe and works at 375 px.
- Spring Boot 4 / Jackson 3 (`tools.jackson.*`).
