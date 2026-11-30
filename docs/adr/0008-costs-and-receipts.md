# ADR 0008 – Statement periods, costs and receipts

Status: accepted, 30 Nov 2026 (build plan Stage 5)

## Context

Stage 5 brings cost entry (CE-01 to CE-06, UC-03): costs by BetrKV category, a passable/non-passable split, the
§ 35a labour share, costs billed for a different period, and receipts as photo, PDF or e-invoice. ERIKA already
uploads files through pre-signed links, scans them with ClamAV and reads e-invoices with invoice-core.

## Decisions

- **Statement periods** live in the module `periods`. The rule set is chosen by the period's end date when the period
  is created and stored with it (design decision N4); a period without a released rule set (e.g. ending in 2028
  before RuleSet2028) is refused with `NO_RULE_SET`. At most `maxPeriodMonths` (12); one property can't have two
  periods covering the same day (service check plus the exclusion constraint `period_no_overlap`). The period shows
  the statement deadline (BR-01) from `Deadlines`.
- **Module direction:** `periods` depends on `costs`, not the reverse. `costs` declares the port `PeriodLookup`
  (period range, rule set, draft or not), which `periods` implements; `properties` publishes `PropertyDirectory`.
  `CostInputs` is the published mapping of a period's costs to the engine's `Cost` for Stage 6.
- **Passable part (CE-03):** a cost stores its whole amount, its passable part and its labour share. The engine gets
  all three and allocates only the passable part; the rest goes to `nonPassable` in the landlord summary, so it still
  adds up. Non-passable kinds (repairs, administration, …) are categories of their own.
- **Hints (CE-06)** come from the period's rule set, with the same codes and German texts as the statement warnings
  (`COST_NOT_PASSABLE`, `COST_NOT_PASSABLE_CABLE_TV`, `COST_OTHER_MUST_BE_NAMED`), so no legal text is duplicated in
  the app. The category picker shows the rule set's labels and explanations (CE-01).
- **Validation while typing:** the service checks what the engine would otherwise turn into blockers (passable ≤
  amount, labour ≤ passable, labour type, complete billing period touching the statement period, allowed key, custom
  key name, consumption consumers). Costs of a finalised period are locked (`PERIOD_NOT_DRAFT`).
- **Receipts, as in ERIKA:** the browser announces the file (`POST /receipts`, Idempotency-Key) and PUTs it straight to
  the `nela` bucket under `upload/<account>/<id>` with a pre-signed link (15 minutes, content type and length signed);
  the API never holds the bytes. `/complete` queues the job `costs.process-receipt` in the same transaction.
  - The worker scans the file with ClamAV **before anything else looks at it**; if ClamAV can't answer, the job fails and
    retries (fail closed). Then it checks that the content matches the declared type, stores it write-once under
    `acc/<account>/<sha256>`, flags duplicates, and deletes the upload after commit (a lifecycle rule on
    `upload/` catches leftovers).
  - XRechnung and ZUGFeRD are read with invoice-core (ADR 0003). Only the pre-fill values are kept (supplier, invoice
    number, date, gross amount, invoicing period, suggested category), never the invoice itself. Photos and plain PDFs
    are stored without pre-fill; OCR is not part of Stage 5.
  - Downloads redirect (303) to a pre-signed link valid for 5 minutes.
- **Category suggestion:** the category last used for the same supplier in the account, else a short keyword list
  ("Abwasser" before "Wasser"). It is only a suggestion; the landlord confirms it.
- **ClamAV:** locally NELA's own container (port 3320, so it runs next to ERIKA's). On the shared server NELA uses
  ERIKA's stateless `clamd` on the shared Docker network, so the deployment still adds only three containers. clamd
  keeps no files and no NELA data; NELA's own credentials, database and bucket are unchanged (ADR 0004). If ERIKA
  ever drops ClamAV, NELA needs its own.
- **CORS and CSP:** the bucket allows `PUT` from the web origin; `NELA_CSP_CONNECT_SRC` adds the bucket origin to the
  page's `connect-src` (`pnpm dev` defaults to the local SeaweedFS).

## Consequences

- Staging needs the bucket's CORS and lifecycle rules and `NELA_CSP_CONNECT_SRC` (docs/ops/staging.md).
- Consumption values per tenancy are accepted by the API but entered in the distribution step (Stage 6).
- The `receipt` table keeps rejected uploads (reason only, no file) as a record of what was refused.
