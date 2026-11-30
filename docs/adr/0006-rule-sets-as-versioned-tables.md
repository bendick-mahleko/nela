# ADR 0006 – Rule sets as versioned tables, checked by an independent calculator

Status: accepted, 30 Nov 2026 (build plan Stage 3)

## Context

Design decision N4 asks for rule sets per statement period with the legal tables (BetrKV catalogue, CO2 steps) as
data files, reviewed by the lawyer, and never edited once released. The engine must stay pure (N3): no JSON
library, no IO, no clock. The Stage 3 exit gate asks for 30+ reference cases checked against an independent
reference spreadsheet.

## Decision

- **Tables:** each rule set has its own folder in `nela-calc/src/main/resources/de/nela/calc/rulesets/<year>/`:
  `catalogue.json` (categories with labels, plain-language explanations, passability and hints; keys; energy
  sources; parameters), `co2.json` (step model), `heating.json` (§ 9b HeizkostenV degree days), `texts.json`
  (warning texts). Every file names its rule-set version, its legal sources and its review status.
- **Reading:** a small strict JSON reader in `rules.tables` (BigDecimal numbers, no floating point). It is the only
  code in `nela-calc` allowed to use `java.io`, and only to read the library's own resources (`CalcPurityTest`).
- **Rule sets:** `TableRuleSet` implements `RuleSet` from the tables; `RuleSet2026` and `RuleSet2027` are
  instances; `NelaRuleSets.all` selects by period end date. 2026 and 2027 currently have identical content, but
  separate files, so a fix for 2027 can never change a finalised 2026 statement.
- **No RuleSet2028 yet:** periods ending in 2028 need the 50:50 CO2 rule (BR-08). It waits for the lawyer's answer
  (`docs/legal/frage-co2-5050.md`); until then those periods have no rule set and the app can't finalise them.
- **Independent check:** `tools/reference-calc` computes the expected values of every reference case with exact
  fractions in Python, with its own transcription of the legal tables, and writes the JSON cases plus a spreadsheet
  with one formula per result line.
- **Reproducibility (NF-12):** `ReproducibilityTest` stores the complete result of every reference case (numbers,
  texts, trace) as a snapshot and fails on any change; it also recalculates by the recorded rule-set version.

## Consequences

- A legal change is a new folder and a new rule-set object, reviewed by the lawyer, plus new reference cases.
- Texts shown to users and tenants are part of a rule set's version; correcting a typo in a released rule set means
  a patch version (e.g. 2027.1.1), as the design says for bug fixes.
- The spreadsheet is generated; reviewers comment on it, developers change `cases.py`, never the xlsx.
