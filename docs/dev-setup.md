# Local development

## Prerequisites

- JDK 21 (Temurin), Docker, Node 24 with pnpm 12 (`corepack enable`).
- ERIKA's repository checked out next to NELA, because invoice-core is built from its source (ADR 0003).
  The default layout is:

  ```
  software_dev_projects/
    ERIKA/02-Impl/erika/invoice-core
    NELA/02-Impl/nela
  ```

  Elsewhere: pass `-Pnela.invoiceCoreDir=<path>` to Gradle and set `NELA_INVOICE_CORE_DIR=<path>` for Docker Compose.
  CI uses the commit pinned in `invoice-core.pin`; locally you build whatever your ERIKA checkout contains.

## Ports

NELA's local stack uses its own ports so it can run next to ERIKA's:

| Service | Port |
| --- | --- |
| PostgreSQL | 5442 |
| S3 (SeaweedFS) | 9100 |
| nela-api | 8180 (management 8181 inside the container only) |
| nela-web | 3100 |
| Mailpit (local mail) | SMTP 1035, UI http://localhost:8035 |
| ClamAV (receipt virus scan) | 3320 |

## Commands

```bash
# Infrastructure only (database, bucket), then run the apps from the IDE or the command line
docker compose -f infra/local/compose.yml up -d

# Back end (from backend/): format check, engine purity, unit, integration (Testcontainers), modularity
./gradlew check
./gradlew spotlessApply
NELA_HTTP_PORT=8180 NELA_MANAGEMENT_PORT=8181 ./gradlew :nela-api:bootRun --args='--spring.profiles.active=api,local'   # 8180: the web app expects it; ERIKA uses 8080
./gradlew :nela-api:bootRun --args='--spring.profiles.active=worker,local'

# Front end (from frontend/)
pnpm install
pnpm dev                 # http://localhost:3100, forwards /api/v1 to localhost:8180
pnpm lint && pnpm typecheck && pnpm build

# Whole stack in containers (nela-api, nela-worker, nela-web)
docker compose -f infra/local/compose.yml --profile app up -d --build --wait
E2E_BASE_URL=http://localhost:3100 E2E_EXPECT_API=true pnpm test:e2e   # from frontend/
```

All credentials in `infra/local/` and `application-local.yml` are development-only.

Receipts (Stage 5) are uploaded by the browser straight to SeaweedFS (`http://localhost:9100`, CORS set by
`s3-init`) and scanned by the local ClamAV, which needs about a minute and 1.2 GB of memory to load its signatures.
The worker retries until ClamAV answers; nothing is stored unscanned.

Every email NELA sends locally (address confirmation, password reset, invitations) lands in Mailpit.

Stage 4 added the PostgreSQL extension `btree_gist` to the database bootstrap. A local database created before
Stage 4 doesn't have it: recreate it with `docker compose -f infra/local/compose.yml down -v` (this deletes the
local test data).
