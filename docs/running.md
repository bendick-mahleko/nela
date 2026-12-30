# Running NELA – step by step

Two ways to run NELA: **locally** on a developer machine (everything in Docker, or the apps from the command line),
and **on the server** (staging and production on ERIKA's servers, deployed by CI). Details behind each step:
`docs/dev-setup.md`, `docs/ops/staging.md`, `docs/ops/production.md`, `docs/ops/launch.md`.

Every command comes in two forms: **Bash** (Linux, macOS, Git Bash or WSL on Windows) and **PowerShell** (Windows
PowerShell 5.1 or PowerShell 7). Run them from the repository root unless a step names another folder. Commands that
run *on the server* are Bash only, because the servers run Linux.

> **Windows PowerShell 5.1:** `curl` there is an alias for `Invoke-WebRequest`, not the real curl; `curl -s <url>`
> stops and asks for `Uri`. Use the PowerShell command shown, or call the real curl as `curl.exe`
> (included in Windows 10 and 11), e.g. `curl.exe -s http://localhost:8180/api/v1/health`.

---

## Part A – Locally

### A1. One-time preparation

1. Install **JDK 21** (Temurin), **Docker Desktop** (give it at least 6 GB of memory; ClamAV alone needs about
   1.2 GB), **Node 24** and **pnpm 12**:

   **Bash:**
   ```bash
   corepack enable
   ```

   **PowerShell:**
   ```powershell
   corepack enable
   ```
2. Check out both repositories side by side; NELA builds invoice-core from ERIKA's source (ADR 0003):
   ```
   software_dev_projects/
     ERIKA/02-Impl/erika/invoice-core
     NELA/02-Impl/nela
   ```
   Another layout: pass `-Pnela.invoiceCoreDir=<path>` to Gradle and set `NELA_INVOICE_CORE_DIR` for Docker Compose:

   **Bash:**
   ```bash
   export NELA_INVOICE_CORE_DIR=/path/to/erika/invoice-core
   ```

   **PowerShell:**
   ```powershell
   $env:NELA_INVOICE_CORE_DIR = "C:\path\to\erika\invoice-core"
   ```
3. Make sure these ports are free (they differ from ERIKA's, so both stacks can run together):

   | Service | Port |
   | --- | --- |
   | Web app | 3100 |
   | API | 8180 |
   | PostgreSQL | 5442 |
   | S3 (SeaweedFS) | 9100 |
   | Mailpit (SMTP / web UI) | 1035 / 8035 |
   | ClamAV | 3320 |

### A2. Run the whole app in containers (simplest)

From the repository root:

1. Build and start everything (database, bucket, mail, virus scanner, API, worker, web app):

   **Bash:**
   ```bash
   docker compose -f infra/local/compose.yml --profile app up -d --build --wait
   ```

   **PowerShell:**
   ```powershell
   docker compose -f infra/local/compose.yml --profile app up -d --build --wait
   ```
   The first build takes several minutes. ClamAV needs about a minute to load its signatures; receipts uploaded
   before that are scanned as soon as it is ready.
2. Check that the API, database, bucket and worker are up:

   **Bash:**
   ```bash
   curl -s http://localhost:8180/api/v1/health      # "status":"UP" with all components UP
   ```

   **PowerShell:**
   ```powershell
   Invoke-RestMethod http://localhost:8180/api/v1/health | ConvertTo-Json -Depth 5   # status UP, all components UP
   ```
3. Open **http://localhost:3100**, choose "Registrieren" and create an account.
4. Open **http://localhost:8035** (Mailpit): every email NELA sends locally lands here. Click the confirmation link,
   then sign in.
5. Stop the stack (data is kept):

   **Bash:**
   ```bash
   docker compose -f infra/local/compose.yml --profile app down
   ```

   **PowerShell:**
   ```powershell
   docker compose -f infra/local/compose.yml --profile app down
   ```
   Start again with step 1 (without `--build` if the code didn't change). To wipe all local data, add `-v` to
   `down`.

### A3. Run the apps from the command line (for development)

1. Start only the infrastructure. If the app containers from A2 are still running, stop them first: they hold
   port 8180, and a second worker would take jobs from yours.

   **Bash:**
   ```bash
   docker compose -f infra/local/compose.yml --profile app stop nela-api nela-worker nela-web
   docker compose -f infra/local/compose.yml up -d
   ```

   **PowerShell:**
   ```powershell
   docker compose -f infra/local/compose.yml --profile app stop nela-api nela-worker nela-web
   docker compose -f infra/local/compose.yml up -d
   ```
2. In `backend/`, start the API and the worker in two terminals. The API must listen on **8180** (the web app
   expects it there, and ERIKA's local API usually holds 8080), with its management port on 8181. The worker has
   no web server and needs no port.

   **Bash:**
   ```bash
   cd backend
   # terminal 1: API
   NELA_HTTP_PORT=8180 NELA_MANAGEMENT_PORT=8181 ./gradlew :nela-api:bootRun --args='--spring.profiles.active=api,local'
   # terminal 2: worker
   ./gradlew :nela-api:bootRun --args='--spring.profiles.active=worker,local'
   ```

   **PowerShell:**
   ```powershell
   cd backend
   # terminal 1: API
   $env:NELA_HTTP_PORT = "8180"; $env:NELA_MANAGEMENT_PORT = "8181"
   .\gradlew.bat :nela-api:bootRun --args="--spring.profiles.active=api,local"
   # terminal 2: worker
   .\gradlew.bat :nela-api:bootRun --args="--spring.profiles.active=worker,local"
   ```

   The API is ready when the log shows `Tomcat started on port 8180`; check it with the health command from A2.
3. In `frontend/`, start the web app:

   **Bash:**
   ```bash
   cd frontend
   pnpm install
   pnpm dev            # http://localhost:3100, forwards /api/v1 to localhost:8180
   ```

   **PowerShell:**
   ```powershell
   cd frontend
   pnpm install
   pnpm dev            # http://localhost:3100, forwards /api/v1 to localhost:8180
   ```
4. Sign up and confirm the address through Mailpit as in A2, steps 3–4.

### A4. Optional switches in the local stack

The local compose file turns on the beta tools (`NELA_BETA_ENABLED=true`). Payments are off unless
`NELA_BILLING_ENABLED=true` and Stripe test keys are set (`docs/ops/billing.md`); without billing, finalising is not
locked behind a licence.

### A4a. Demo accounts

With the stack running (A2 or A3), create two demo logins on the same landlord account: a three-flat house with
a finalised and delivered 2027 statement, and a 2028 period with meters, readings and the HeizkostenV split.

**Bash:**
```bash
python3 tools/demo/create-demo-accounts.py
```

**PowerShell:**
```powershell
python tools/demo/create-demo-accounts.py
```

| Login | Role | Password (local stack) |
| --- | --- | --- |
| demo-vermieterin@example.org | Owner ("Vermieterin") | Lindenstrasse-Demo-2027!nela |
| demo-helfer@example.org | Helper ("Helfer") | Lindenstrasse-Demo-2027!nela |

The script reads the confirmation and invitation emails from Mailpit and does nothing if the accounts already
exist. It only accepts localhost and `staging.*` hosts; everything else, production included, is refused.

On staging the local password above is not used: choose one and pass it with `--password` or
`NELA_DEMO_PASSWORD`, and keep it with the other staging secrets.

**Bash:**
```bash
NELA_DEMO_PASSWORD='<password>' python3 tools/demo/create-demo-accounts.py --base https://staging.nela-app.de --mailpit <staging Mailpit>
```

**PowerShell:**
```powershell
$env:NELA_DEMO_PASSWORD = '<password>'; python tools/demo/create-demo-accounts.py --base https://staging.nela-app.de --mailpit <staging Mailpit>
```

### A5. Run the tests

**Bash:**
```bash
# back end: formatting, engine purity, all unit and integration tests (needs Docker)
(cd backend && ./gradlew check)
# front end: lint and types
(cd frontend && pnpm lint && pnpm typecheck)
# browser tests against the running stack from A2
(cd frontend && E2E_BASE_URL=http://localhost:3100 E2E_EXPECT_API=true pnpm test:e2e)
```

**PowerShell:**
```powershell
# back end: formatting, engine purity, all unit and integration tests (needs Docker)
Push-Location backend; .\gradlew.bat check; Pop-Location
# front end: lint and types
Push-Location frontend; pnpm lint; if ($?) { pnpm typecheck }; Pop-Location
# browser tests against the running stack from A2
Push-Location frontend
$env:E2E_BASE_URL = "http://localhost:3100"; $env:E2E_EXPECT_API = "true"
pnpm test:e2e
Remove-Item Env:E2E_BASE_URL, Env:E2E_EXPECT_API
Pop-Location
```

### A6. Local troubleshooting

| Symptom | Fix |
| --- | --- |
| `docker compose … --build` fails with "failed to execute bake" or "context canceled" | A Gradle build was writing into the build context at the same time. Wait for it to finish and run the command again. |
| `docker compose … --build` fails with "frontend grpc server closed unexpectedly" (`failed to solve`) | Docker Compose's Bake build mode crashed. Build the classic way: Git Bash `COMPOSE_BAKE=false docker compose -f infra/local/compose.yml --profile app up -d --build --wait`; PowerShell `$env:COMPOSE_BAKE = "false"; docker compose -f infra/local/compose.yml --profile app up -d --build --wait`. The images are the same. If it still fails, restart Docker Desktop. |
| Health shows the worker DOWN | The worker is still starting or crashed: `docker compose -f infra/local/compose.yml logs nela-worker` (same in both shells) |
| `Port 8080 was already in use` (or 8180) when starting the API with `bootRun` | Another app holds the port (often ERIKA's API on 8080, or NELA's own `nela-api` container on 8180). Stop NELA's app containers and set `NELA_HTTP_PORT=8180`, `NELA_MANAGEMENT_PORT=8181` as in A3 step 2. Find the holder: `docker ps` or, in PowerShell, `Get-NetTCPConnection -LocalPort 8080 -State Listen` |
| `curl -s …` asks for "Uri" in PowerShell | `curl` is PowerShell's alias for `Invoke-WebRequest`: press Ctrl+C, then use `curl.exe -s …` or `Invoke-RestMethod …` |
| `.\gradlew.bat` is blocked or not found in PowerShell | Run it from `backend\` with the `.\` prefix; if scripts are blocked, `Set-ExecutionPolicy -Scope CurrentUser RemoteSigned` |
| Shell scripts in `infra/` fail on Windows | They are meant for the Linux servers; run them in Git Bash or WSL locally, and check that Git didn't convert them to CRLF (`git config core.autocrlf input`) |
| A receipt stays at "Beleg wird geprüft …" | ClamAV is still loading (about a minute) or has too little memory |
| Database errors about `btree_gist` | The local database predates Stage 4: `docker compose -f infra/local/compose.yml down -v`, then start again (deletes local data) |
| No confirmation email | Look in Mailpit (http://localhost:8035), not in a real mailbox |

---

## Part B – On the server

NELA runs next to ERIKA on ERIKA's servers, with its own database, bucket, credentials and `NELA_` variables
(ADR 0004). **Staging** is one server; **production** uses ERIKA's app server (Nuremberg) and database server
(Falkenstein, private network). Deploys go through CI; nobody copies images by hand.

### B1. One-time set-up (staging first, then production)

Do these in order. Steps that change ERIKA's files are made by ERIKA's operator in ERIKA's repository, never from
NELA's.

1. **Server size (production):** resize ERIKA's app server one step up; `NELA_BACKEND_MEMORY` caps each backend
   container (default 1.5 GB).
2. **Caddy (ERIKA's files):** ERIKA's Caddyfile imports `/etc/caddy/sites/*.caddy`, and its compose file mounts
   `/opt/erika/sites` into the Caddy container. Create `/opt/erika/sites` on the server.
3. **DNS:** point `staging.nela-app.de` (staging) or `nela-app.de` and `www.nela-app.de` (production) at the app
   server. Caddy fetches the certificates itself.
4. **Database:** generate two passwords and run `infra/<staging|production>/postgres/create-nela.sql` as the
   PostgreSQL superuser (the command is in the file's header). The last query must print `f | f`: ERIKA's role
   can't open `nela`, and NELA's can't open `erika`.
5. **Bucket:** create `nela-staging` (staging) or `nela` (production, plus `nela-replica` in Helsinki for backups)
   with versioning on and an access key for this bucket only. Add a CORS rule allowing `PUT` from the NELA domain,
   and lifecycle rules: objects under `upload/` expire after 1 day, non-current versions after 30 days. The JSON is
   in `infra/local/seaweedfs/init.sh`.
6. **Secrets file:** on the server (over SSH; the same `ssh` command works in Bash and PowerShell,
   e.g. `ssh deploy@staging-server`) create `/opt/nela/` and `/opt/nela/.env` from
   `infra/<staging|production>/.env.example`. Fill in the database passwords, bucket keys,
   `NELA_TOTP_ENCRYPTION_KEY` (`openssl rand -base64 32`), mail settings and, when ready, Stripe and the mail
   webhook secret (`openssl rand -hex 32`). Keep an encrypted copy outside the repository; never reuse ERIKA's
   values.
7. **Backups (production):** copy `infra/backup/*.sh` to `/opt/nela/backup/`, create
   `/opt/nela/backup/backup.env` from `infra/backup/backup.env.example` and an age key pair (private key offline),
   copy the units from `infra/backup/systemd/` to `/etc/systemd/system/`, then
   `systemctl enable --now nela-pg-dump.timer nela-bucket-replicate.timer nela-restore-drill.timer`.
8. **Monitoring (ERIKA's files, production):** add the lines from `infra/monitoring/prometheus-nela.yml` to ERIKA's
   Prometheus (scrape `nela-api`, load `nela-alerts.yml`, probe `/api/v1/health`) and two Uptime Kuma monitors for
   the web app and the API.
9. **GitHub (NELA's repository → Settings):**
   - only if ERIKA's repository is private: secret `ERIKA_READ_TOKEN` (read-only access to it, for invoice-core);
   - environment `staging` with `STAGING_SSH_KEY`, `STAGING_KNOWN_HOSTS`, `STAGING_SSH_TARGET`;
   - environment `production` with yourself as **required reviewer** and `PRODUCTION_SSH_KEY`,
     `PRODUCTION_KNOWN_HOSTS`, `PRODUCTION_SSH_TARGET`.
10. **ERIKA link (only when it goes live):** NELA's internal TLS files in `/opt/nela/internal-tls`, then
    `NELA_INTERNAL_PORT=8443` and `NELA_ERIKA_ENABLED=true` (`docs/integration/erika-link.md`).

### B2. Deploy a release

1. Make sure `main` is green in CI.
2. Tag the release and push the tag:

   **Bash:**
   ```bash
   git tag -a v1.1.0 -m "NELA 1.1.0"
   git push origin v1.1.0
   ```

   **PowerShell:**
   ```powershell
   git tag -a v1.1.0 -m "NELA 1.1.0"
   git push origin v1.1.0
   ```
   Between 1 January and 31 March only patch releases of the running version go to production. Anything else
   needs a line `Freeze-Exception: <reason>` in the tag message:

   **Bash:**
   ```bash
   git tag -a v1.1.0 -m "NELA 1.1.0" -m "Freeze-Exception: <reason>"
   ```

   **PowerShell:**
   ```powershell
   git tag -a v1.1.0 -m "NELA 1.1.0" -m "Freeze-Exception: <reason>"
   ```
3. CI builds and tests, pushes the images, copies `compose.yml`, `nela.caddy` and `deploy.sh` to `/opt/nela` on
   staging and runs `./deploy.sh <version>`. The script publishes the Caddy site, starts the new images, waits
   until `/api/v1/health` reports `UP` and rolls back to the previous version if it doesn't.
4. Check staging, sign in, open a statement:

   **Bash:**
   ```bash
   curl -s https://staging.nela-app.de/api/v1/health
   ```

   **PowerShell:**
   ```powershell
   Invoke-RestMethod https://staging.nela-app.de/api/v1/health | ConvertTo-Json -Depth 5
   ```
5. In GitHub → Actions, **approve** the "Deploy to production" job. It checks the season freeze, then deploys to
   production the same way, with health check and automatic rollback.
6. Check production (then Uptime Kuma green, no new alerts):

   **Bash:**
   ```bash
   curl -s https://nela-app.de/api/v1/health
   ```

   **PowerShell:**
   ```powershell
   Invoke-RestMethod https://nela-app.de/api/v1/health | ConvertTo-Json -Depth 5
   ```

### B3. Manual operations on the server

Connect first (the same command in Bash and PowerShell): `ssh <user>@<server>`. The commands below then run in the
server's Bash shell:

```bash
cd /opt/nela
docker compose ps                                  # are nela-api, nela-worker, nela-web running?
docker compose logs --tail 200 nela-api nela-worker
./deploy.sh 1.0.4                                  # redeploy or roll back to an earlier version by hand
curl -s http://127.0.0.1:8181/actuator/health/readiness   # API readiness on the loopback port
```

Restoring the database from a backup, the restore drill and the backup schedule are in `docs/ops/production.md`;
the alert runbooks in `docs/ops/monitoring.md`; the launch and season routine in `docs/ops/launch.md`.
