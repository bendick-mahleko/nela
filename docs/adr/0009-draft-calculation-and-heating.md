# ADR 0009 – Draft calculation, heating results and draft review

Status: accepted, 30 Nov 2026 (build plan Stage 6)

## Context

Stage 6 makes the engine usable in the app (UC-04 to UC-07, CA-01 to CA-08): a live draft statement
per tenant with warnings and a trace on every number, heating results from the metering service, CO2
figures, the key review and the prepayment surcharge.

## Decisions

- **Input assembly in `periods`.** `CalculationService` builds `PeriodInput` from the published interfaces
  `PropertyDirectory`, `TenancyDirectory` (new, in `tenancies`) and `CostInputs`, plus the period's own heating
  results and settings, and calls nela-calc with the period's rule set (N4). Units, tenancies and costs keep
  their UUIDs as engine ids; only tenancies that touch the period go in.
- **Calculated when asked for, cached by input hash.** The engine needs about 0.1 s for 10 units, so
  `GET /periods/{id}/calculation` calculates on demand instead of in a background job. The result is cached in
  memory (LRU, 500 entries) under SHA-256 of engine version, rule-set version and the input's text form; the hash
  is returned as `inputHash`. The review screen recalculates on load, after each change made on it and when the
  window regains focus. *Deviation from the plan's "debounced background recalculation"*: there is nothing slow
  enough to move to the background, and no stale result can be shown.
- **A cost without a key** (`cost.key_type` now nullable) is calculated as unallocated and is a blocker
  (`COST_WITHOUT_KEY`): it stops finalising (Stage 7), never calculating. New costs in the costs step still default
  to living area (BR-05); the key can be left open there and chosen in the distribution step.
- **Heating results (CA-04)** are a table `heating_result` per period: one line per unit, or per tenancy when the
  service read the meters at the change. `PUT /periods/{id}/heating` replaces all lines under the period's ETag.
  NELA's own CSV template (semicolon, German decimal commas, UTF-8 with BOM, one line per unit, optional
  `Messdienst;<name>` line) works for ista, Techem, Brunata and any other service; `POST …/heating/import` reads a
  filled-in file and returns the lines and per-line errors **without saving**, so the landlord checks them first.
  Direct imports from providers stay in Release 2.
- **CO2 figures (CA-06)** are what the fuel supplier must state on the invoice (CO2KostAufG § 3): the CO2 costs
  and the emissions in kg. NELA doesn't calculate emissions from fuel quantities, so no emission factors are
  needed in the rule set. They and the **surcharge (CA-08)** are period settings (`PATCH /periods/{id}`, If-Match).
- **Warnings for the landlord.** The engine names units and tenancies by id; the API replaces the UUIDs with unit
  names and tenant names in messages and formulas. Each warning carries a target (cost, unit, tenancy, heating,
  CO2, …) so blockers link to the field to fix. Hints can be acknowledged per code and subject
  (`period.acknowledged_hints`); blockers can't (`NOT_A_HINT`).
- **Trace on every number.** Each share, prepayment total, balance, heating total, CO2 relief and suggestion comes
  with its formula from the engine trace. The review shows it as a `<details>` disclosure (keyboard and touch)
  with a `title` for mouse hover.
- **Per-cost split (CA-02, CA-03)**: total in the period, each tenancy's share, vacancy (from the trace) and the
  rest for the landlord (non-passable, not agreed, unallocated, rounding).

## Consequences

- Exit gate: `ReferenceCasesThroughApiIT` types every reference case with a released rule set (33 cases) into the
  API and compares the draft with the independently computed expectations. Suggestions are compared where the
  case rounds to whole euros (NELA's rounding step; rc30 rounds to 5 €).
- Finalising (Stage 7) must recalculate, refuse on blockers and store the input snapshot with its hash.
- The in-memory cache is per API instance and holds tenant names in memory only; nothing is logged.
