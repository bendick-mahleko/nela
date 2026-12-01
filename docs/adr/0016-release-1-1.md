# ADR 0016 – Release 1.1: meters, HeizkostenV split, RuleSet2028

Status: accepted, 1 Dec 2026 (build plan Stage 13)

## Context

Release 1.1 (June – October 2028) ships the Should items and RuleSet2028 before the next season: meters and
readings (PT-05), the HeizkostenV split for small buildings without a metering service (CA-05), last year's
recurring costs as drafts (CE-07), the receipt pack for a tenant's inspection (OD-06), and the half-and-half CO2
split for newly installed gas, oil and LPG heating (BR-08). The exit gate also asks that every 2027 statement still
recalculates identically.

## Decisions

- **Features belong to rule sets.** The meter key, the HeizkostenV split and the half CO2 split exist in RuleSet2028
  and later (`RuleSet.features`); RuleSet2026/2027 stay byte-for-byte as released. Their warning codes need texts
  only in rule sets that have the feature (`RuleFeature.warningCodes`, `RuleTablesTest`). A 2027 period refuses the
  meter key (`KEY_NOT_ALLOWED`) and the split (`HEATING_SPLIT_NOT_AVAILABLE`).
- **Consumption is calculated in the engine.** Readings go into `PeriodInput.meters`; the engine cuts each unit's
  period at every change of party and needs a reading at each cut (on the day before or the day itself). A missing
  reading at a tenant change splits by days (hint); a missing start/end reading or a falling value is a blocker
  and the meter counts 0. Every party's consumption gets a trace entry. Readings belong to the meter, not the
  period; the input takes only readings from the day before the period to the day after it.
- **HeizkostenV split in the engine (§§ 7–9).** Heating-category costs go into a pool instead of being allocated by
  key; a combined system is divided by § 9 (heat measured, 2.5 × V × (tw − 10), or 32 kWh/m²) over the fuel's
  energy by net calorific value; heating and hot water are then split p % by meters and the rest by living area ×
  days, rounded once per party. Metering-service results take precedence (hint).
- **BR-08 is provisional.** The half split's parameters (installed on or after 23.07.2026, from 01.01.2028, by days
  across that day, gas/oil/LPG) are table values in `2028/co2.json`, marked ENTWURF until the lawyer answers
  `docs/legal/frage-co2-5050.md`. A change is RuleSet 2028.2.0. Review package: `docs/legal/regelwerk-pruefung-2028.md`.
- **No new fields in the result.** `PeriodResult.toString()` is what the result hash covers, so new detail goes into
  the trace and warnings only; results of earlier inputs are unchanged (`ReproducibilityTest`, only the engine
  version label in the snapshot headers changed).
- **Engine 1.1.0; recalculation compares under the stored engine version.** `Recalculation.resultHash` replaces the
  version label with the one stored with the statement, so a 0.1.0 statement passes the nightly check as long as
  1.1.0 computes the same numbers (`ReleaseOneOneIT`).
- **Recurring costs (CE-07)** of fixed yearly categories (property tax, insurance, waste and street cleaning, chimney
  sweep, aerial) are copied as `draft` costs with their billing period moved when the next period starts. Drafts are
  not calculated and block finalising (`COST_DRAFTS_OPEN`) until confirmed (`POST /costs/{id}/confirm`) or deleted.
- **Receipt pack (OD-06)** is built in the API from the frozen version: its input is recalculated with its rule set
  to find the costs on the tenant's statement (lines, plus heating costs if the tenant has a heating share); the
  stored receipt files of those costs go into a ZIP with a CSV index. Non-passable costs are left out. The
  statements module now depends on costs (`CostReceipts`).
- **Letter template 2028.1** adds the HeizkostenV heading and the per-tenant formula (BR-09); 2027.1 is unchanged.

## Consequences

- Readings typed after a statement was finalised don't change it (frozen input), but do change a correction.
- The HeizkostenV split carries over to the next period with the other settings.
- Rule sets after 2028 inherit the features by copying the tables; dropping a feature needs a new ADR.
