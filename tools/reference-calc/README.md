# Reference calculator

An independent second implementation of the statement calculation (Python, exact fractions). It computes the
expected values of NELA's reference cases, so the Kotlin engine is checked against something it didn't produce.

- `cases.py` – case inputs and the warnings each case must raise (written by hand).
- `refcalc.py` – the calculation. The legal tables (CO2 steps, degree days, non-passable categories) are typed in
  from the law here, not read from the engine's JSON tables, so a typo in either shows up as a mismatch.
- `generate.py` – writes `backend/nela-calc/src/test/resources/reference-cases/*.json` and
  `docs/legal/reference-cases.xlsx` (every result line as `=ROUND(amount × numerator / denominator, 2)`), for the
  lawyer or a property manager to check.

```bash
python tools/reference-calc/generate.py            # Python 3.10+, standard library only
cd backend && ./gradlew :nela-calc:test             # ReferenceCaseTest compares the engine with the files
```

Rules:

- Never copy expected values from the engine's output. If the engine and this calculator disagree, find out which
  one is wrong; the lawyer's reading of the law decides.
- A new case goes into `cases.py`; regenerate, then review the JSON diff and the new result snapshot
  (`./gradlew :nela-calc:test -Pnela.updateSnapshots=true`).
- Conventions follow ADR 0005; legal content follows the reviewed rule set. When a rule changes, change it here and
  in a new rule-set version of the engine, never in an old one.
