# ADR 0013 – Production readiness

Status: accepted, 1 Dec 2026 (build plan Stage 10)

## Decisions

- **Same images and files as staging.** `infra/production` mirrors `infra/staging` (compose, Caddy site, deploy
  script), with production values: the database on the Falkenstein server over the private network, memory limits
  for the two backend containers, a public site with security headers (HSTS, nosniff, referrer and permissions
  policy) and `www` redirected. `/api/v1/internal/*` is blocked at Caddy as well as by the port guard.
- **Backups:** the whole cluster stays in ERIKA's pgBackRest backup; NELA adds a nightly age-encrypted `pg_dump` of
  `nela` alone (to restore NELA without touching ERIKA), a nightly bucket copy to a second data centre, and a monthly
  restore drill into a throw-away container. All write node_exporter textfile metrics. Every drill step fails
  loudly (a silent pass was found and fixed during the local rehearsal).
- **Monitoring on ERIKA's stack:** no worker HTTP endpoint; the API exposes operational figures computed in the
  database by `ops_metrics()` (SECURITY DEFINER, counts only), the calculation timer and failure counter. Alert
  rules for availability, calculation errors and speed, PDF and mail jobs, bounces, overdue reminders, stuck queue,
  Stripe events, backups and the restore drill; promtool unit tests in CI. Status page: ERIKA's Uptime Kuma.
- **Security:** the breached-password check from ERIKA (k-anonymity, fail open) closes the Stage 1 deviation;
  hostile XML (XXE, entity expansion) is tested end to end; Trivy scans both images in CI (no high or critical
  findings on 1 Dec 2026); ASVS L1 self-assessment in `docs/security/asvs-l1.md`.
- **Accessibility:** axe on every page and the whole flow; PDFs get language and title; untagged PDFs accepted for
  the beta; the manual WCAG pass is listed in `docs/accessibility/wcag-2.1-aa.md` for a person to do.
- **Performance:** measured through the real API: a 10-unit house with 20 costs, 20 uncached calculations
  (p95 < 3 s) and finalising with the PDF set (< 5 s) in `ProductionReadinessIT`; histograms and alerts in production.
- **Legal pages:** terms (with the no-legal-advice clause), privacy notice, imprint and AVV as drafts for the lawyer;
  operator details are placeholders the operator fills in before the start.

## Consequences

- The production deploy, the drill on the production backup and the ERIKA-side monitoring lines are operations
  steps listed in `docs/ops/production.md`; they can't be done from this repository.
