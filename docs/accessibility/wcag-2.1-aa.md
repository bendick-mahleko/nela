# WCAG 2.1 AA – accessibility pass (build plan Stage 10, NF-09)

Stand: 1 Dec 2026.

## Automated (every build)

axe-core with the WCAG 2.0/2.1 A and AA rules runs on every page in every Playwright test, at desktop width and at
375 px (44 browser tests). The full flow (`full-flow.spec.ts`) checks every wizard step on the way. Pages may not
scroll sideways at 375 px.

## Manual pass – to be done by a person before the beta

| Check | How | Status |
| --- | --- | --- |
| Keyboard only | Whole flow with Tab/Shift-Tab/Enter/Space; visible focus everywhere; no traps | to do |
| Screen reader | NVDA + Firefox and VoiceOver + Safari through the full flow; labels, live regions (save state, receipt upload), error messages | to do |
| Zoom 200 % and reflow 320 px | Browser zoom 200 % and 400 %; nothing cut off | to do |
| Contrast in all states | Hover, focus, disabled, error, the amber/red banners | to do |
| Formula disclosures | `<details>` behind each amount: reachable, announced | to do |
| Time limits | Autosave instead of time-outs; session expiry message | to do |

## Findings

| # | Finding | Status | Reason / plan |
| --- | --- | --- | --- |
| 1 | Statement PDFs are PDF/A-2b with language and title, but not tagged (no structure tree, PDF/UA) | accepted for the beta | The same figures are accessible in the review screen; tagging the PDFBox output is planned for Release 1.1 |
| 2 | The manual pass above | open | Needs a person with assistive technology; results go into this file |
