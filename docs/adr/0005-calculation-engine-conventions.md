# ADR 0005 – Calculation engine conventions

Status: accepted for Stage 2, 30 Nov 2026. Items marked ⚖ go to the lawyer with the Stage 3 rule review.

## Context

Build plan Stage 2 builds `nela-calc`: `StatementEngine.calculate(input, rules)` with the ten pipeline steps of
Software Design §4. Where the requirements leave room, the engine needs one fixed reading so results are
reproducible. This ADR records those readings.

## Decisions

| Topic | Convention | Source |
| --- | --- | --- |
| Days | Both ends count; every day counts, so leap years have 366 days. | CR-05, §4 |
| Intermediate amounts | A cost spread into the period is stored with 4 decimals (HALF_UP). | CR-03, CR-04 |
| Line rounding | Each result line (a tenant's share, a vacancy share, a § 35a share) is rounded to cents **once, from the exact value of its formula**. Rounding the 4-decimal value again would round twice (0.124999… → 0.1250 → 0.13). The 4-decimal value is shown in the trace. ⚖ confirm this reading of CR-04. | CR-04, N6 |
| Rounding difference | Total costs (sum of each cost rounded to cents, plus heating results) minus everything allocated; shown on the landlord summary. | CR-04, OD-05 |
| Prepayments | Months due within the tenancy's days; partial months = monthly amount × days / days in month; a change within a month counts by days. Summed as exact fractions, rounded once. | CR-06 |
| Occupants key | Persons per tenancy (default: the unit's number) × days. **A vacant unit counts the rule set's `vacantUnitOccupants` (default 1).** ⚖ | CA-01, CR-02 |
| Units without a key value | A unit with value 0 on a static key (e.g. ground floor under a lift key) gets no statement line. Under a consumption key, a tenancy that consumed nothing keeps its line with 0. | CA-01 |
| Not agreed / not passable | Shares of items a lease doesn't allow, and non-passable amounts, go to the landlord; they are never redistributed to other tenants. | PT-04, BR-04, CE-03 |
| Heating results | A result for a named tenancy goes to it. A unit result is split between the unit's tenancies and vacancy as § 9b HeizkostenV prescribes without a reading at the tenant change: heating by the rule set's degree days (VDI 2067 table, Stage 3), hot water by days; rule sets without degree days (test rules) split both by days. A hint names the unit. ⚖ table | CA-04 |
| Heating costs in the cost list | Blocked when imported results exist (double counting); otherwise allocated by their key, with the BR-06 hint unless the key is consumption. | CA-04, BR-06 |
| CO2 | The rule set's model gives the landlord's fraction; the landlord part relieves tenants in proportion to their heating costs (heating + hot water). ⚖ Stage 3 decides whether the base is heating costs only. | CA-06, BR-07/08 |
| Suggested prepayments | Tenancy costs scaled to the whole period, / 12, × (100 + surcharge) %, rounded HALF_UP to a step (default 1 €). Only for tenancies running after the period. | CA-08 |
| Area check | Hint above 0.01 % difference, blocker above 1 %. ⚖ tolerance | PT-02 |
| Credits | Amounts are never negative; a credit is entered as a lower amount. | – |
| Blockers | Never stop the calculation: an amount that can't be allocated goes to "unallocated" on the landlord summary, so the totals always add up. | §4 step 1 |
| Determinism | Output is sorted by ids and dates, never by input order; no clock, no randomness (CalcPurityTest). | N3, NF-12 |

## Verification

- 10 reference cases in `backend/nela-calc/src/test/resources/reference-cases` (JSON). Their expected values were
  computed independently with exact fractions, not with the engine. Stage 3 grows the suite to 30+ and has it
  checked by the lawyer.
- Property tests (400 random buildings per run): totals add up, no negative shares, order independence,
  same input = same output. A planted bug (vacancy counted twice) was caught.
- Line coverage of `nela-calc`: 99.5 % (gate: 95 %).
