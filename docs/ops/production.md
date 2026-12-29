# Production (build plan Stage 10, ADR 0013)

NELA adds three containers, one database and one bucket to ERIKA's production servers (Software Design §9):
`nela-web`, `nela-api`, `nela-worker` on the Nuremberg app server; the `nela` database on the Falkenstein database
server (private network only); the `nela` bucket with its own keys; the Caddy route for `nela-app.de`.

## One-time set-up

1. **App server size.** Resize ERIKA's app server one step up (two more JVMs); `NELA_BACKEND_MEMORY` caps each
   backend container (default 1.5 GB, heap 70 %).
2. **Database.** On the database server run `infra/production/postgres/create-nela.sql` as the superuser with two
   new passwords. Its last query must print `f | f` (ERIKA's role can't open `nela`, NELA's can't open `erika`).
   The cluster is already in ERIKA's pgBackRest backup (WAL + nightly full).
3. **Bucket.** `nela` at the object storage in Falkenstein, versioning on, own access key; CORS `PUT` from
   `https://nela-app.de`; lifecycle rules: `upload/` after 1 day (old versions too), other non-current versions after 30 days. A second
   bucket `nela-replica` in Helsinki for the nightly copy.
4. **Secrets.** `/opt/nela/.env` from `infra/production/.env.example` (mail: Brevo with its own SMTP key
   `nela-production`, see `docs/ops/staging.md` step 5); internal TLS files in
   `/opt/nela/internal-tls` (only when the ERIKA link goes live, ADR 0012); `/opt/nela/backup/backup.env` from
   `infra/backup/backup.env.example` and an age key pair for the dumps (private key offline).
5. **Changes in ERIKA's production files** (made by ERIKA's operator, not from this repository):
   - Caddy: import `/etc/caddy/sites/*.caddy` and mount NELA's sites directory (as on staging);
   - Prometheus: the lines in `infra/monitoring/prometheus-nela.yml` (scrape `nela-api`, load `nela-alerts.yml`,
     probe `https://nela-app.de/api/v1/health`); `NELA_METRICS_TOKEN` from `/opt/nela/.env` goes into
     `/etc/prometheus/secrets/nela-metrics-token` (mode 0400), since the metrics need it as a bearer token;
   - Uptime Kuma (status page): monitors "NELA Web" (`https://nela-app.de`) and "NELA API"
     (`https://nela-app.de/api/v1/health`, keyword `"UP"`).
6. **Timers.** Copy `infra/backup/*.sh` to `/opt/nela/backup/` and the units in `infra/backup/systemd/` to
   `/etc/systemd/system/`: dump and restore drill on the database server, bucket copy on the app server;
   `systemctl enable --now nela-pg-dump.timer nela-bucket-replicate.timer nela-restore-drill.timer`.
7. **DNS** for `nela-app.de` and `www.nela-app.de` to the app server; Caddy gets the certificates.
8. **Stripe live mode** only at launch (Stage 12); until then `NELA_BILLING_ENABLED=false` or test keys.

## Deploy

CI builds the images; `cd /opt/nela && ./deploy.sh <tag>` pulls, starts, checks readiness on the loopback
management port and `/api/v1/health` through Caddy, and rolls back on failure (migrations are expand-only).

## Backups

| What | How | When | Kept |
| --- | --- | --- | --- |
| Whole cluster incl. `nela` | ERIKA's pgBackRest (WAL archiving + full) | continuous / nightly | ERIKA's policy |
| `nela` alone | `nela-dump.sh`: `pg_dump` → age-encrypted → bucket in Helsinki | 02:30 | 35 days, monthly 13 months |
| Bucket | `nela-replicate-bucket.sh`: `rclone sync` to `nela-replica` (deletions propagated, quarantine excluded) | 03:15 | as source |

Encryption at rest: the dumps are encrypted with age before they leave the server; the buckets and volumes use
the provider's encryption at rest.

## Restore drill (MVP acceptance item)

`nela-restore-drill.sh --latest` restores the newest dump into a throw-away PostgreSQL container and checks that
`pg_restore` succeeds, the schema version is present, every account table has row-level security, and the row
counts meet `infra/backup/nela-expect.txt`. It runs monthly and on demand; `nela_restore_drill_*` metrics feed the
alert `NelaRestoreDrillFailed`.

**Restoring for real** (only `nela`, ERIKA untouched): stop `nela-api` and `nela-worker`; rename the database
(`ALTER DATABASE nela RENAME TO nela_broken`); create an empty `nela` owned by `nela_owner`;
`age -d -i key dump.age | pg_restore -U postgres -d nela --exit-on-error`; start the containers; check
`/api/v1/health`. For a point in time between dumps use ERIKA's pgBackRest into a separate instance and dump
`nela` from there.

**Rehearsal on 1 Dec 2026** with the local stack (`nela-restore-drill.sh --local`): 35 tables, identical row counts,
schema version 8, RLS on every account table – passed in 6 s. **Again on 29 Dec 2026**: 43 tables, identical row
counts, schema version 14, RLS on every account table – passed in 49 s; a missing source or a container that doesn't
start fails with exit 1 and `nela_restore_drill_last_status 0`. The drill on the production backup follows after
the first production deploy.
