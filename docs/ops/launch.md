# Launch and first season (Stage 12)

Launch: **Sunday 2 January 2028**. Season: January – May 2028 (ADR 0015). The go-live checklist of Stage 11
(lawyer sign-off, restore test on production, decisions in `docs/beta/decisions.md`) must be complete first.

## Before 2 January

1. **Scale up** for the season (expected peak: weekday evenings in February and March). NELA shares ERIKA's
   servers (`docs/ops/production.md`, ADR 0004), so scaling is vertical and planned together with ERIKA's
   operations (same operator, no change to ERIKA's repository):
   - App server: one more step up in a maintenance window before Christmas, and `NELA_BACKEND_MEMORY` raised so that
     each NELA backend container gets 2 GB. A second app server would need a load balancer in front of ERIKA too;
     not worth it for one season at the expected load.
   - Database server: check CPU and connections from the December load test; resize one step if the test went
     above 50 % CPU (a `pg_dump` first, `infra/backup`).
   - Run the k6 load test against staging at 3× the expected peak (`infra/load/season.js`), as in the beta.
2. **Stripe live**: in `/opt/nela/.env` replace the test keys with the live `NELA_STRIPE_SECRET_KEY`,
   `NELA_STRIPE_WEBHOOK_SECRET` and the live price ids; keep `NELA_BILLING_ENABLED=true` and the price model chosen
   in `docs/beta/decisions.md`. Create the live webhook endpoint `https://nela-app.de/api/v1/webhooks/stripe` with
   the same events as in test mode (`docs/ops/billing.md`). Make one real purchase with your own card and refund it.
3. **Beta off**: `NELA_BETA_ENABLED=false`. Beta licences stay valid until their end date.
4. **Support mailbox** `support@nela-app.de` exists, forwards to you, and has an auto-reply naming the usual answer
   time (one working day). Send a test request from `/hilfe` on production.
5. **Monitoring**: `nela-alerts.yml` is loaded on ERIKA's Prometheus (`promtool check rules`), and the first
   nightly reproducibility run has finished (`nela_reproducibility_last_run_age_seconds` ≥ 0).

## Release on 2 January

The freeze is already on, so the launch tag needs an exception:

```bash
git tag -a v1.0.0 -m "NELA 1.0.0" -m "Freeze-Exception: launch on 2 January 2028"
git push origin v1.0.0
```

CI builds, deploys to staging, waits for your approval in the `production` environment, checks the freeze and
deploys with health check and automatic rollback (`infra/production/deploy.sh`). Then: sign up with a fresh address,
prepare a one-unit statement, finalise it with the live licence, and check the PDF.

## During the season (January – May)

- **Freeze until 31 March**: only fix releases (`v1.0.1`, `v1.0.2`, …). A fix that changes a calculation needs a bug,
  a new reference case and a reason (CLAUDE.md, ADR 0014). An urgent exception is an annotated tag with
  `Freeze-Exception: <reason>` – write the reason so that you would accept it in May.
- **Every Monday** (15 minutes): run `infra/season/season-report.sql` on the database server
  (`psql -d nela -f season-report.sql` as superuser) and look at
  - the reproducibility runs (must be 0 differences every night);
  - delivered vs. disputed statements per week (target < 2 %), and the notes of new objections;
  - support requests per topic, and how many are still unanswered in the mailbox;
  - sign-ups, paying accounts, statements finalised per week;
  - failed jobs and bounces (the alerts should already have told you).
- **Alerts**: runbooks in `docs/ops/monitoring.md`. `NelaReproducibilityDifference` means: no deploys until the
  cause is found.
- **Objections**: the landlord records them on the delivery step. A pattern (same rule, same template text) is a bug
  with a reference case, not a support answer.

## After the season (June)

- Scale back: app server one step down and `NELA_BACKEND_MEMORY` back to the default, database server too if it
  was resized and the CPU stayed below 30 % in May (both in a maintenance window, agreed with ERIKA's operations).
- Season review in `docs/beta/decisions.md` style: dispute rate, support topics, what goes into Release 1.1
  (Stage 13). The freeze ends on 31 March by itself; Release 1.1 development starts in June.
