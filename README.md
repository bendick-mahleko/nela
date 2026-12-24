# NELA – Nebenkosten erfassen, leicht abrechnen

Guided annual operating-cost statements (Betriebskostenabrechnung) for private landlords with 1–10 units.
NELA runs beside ERIKA on the same servers, with its own database, bucket and credentials.

| Part | Path | What it is |
| --- | --- | --- |
| `nela-calc` | `backend/nela-calc` | Pure calculation engine (Kotlin library: no Spring, database, IO or clock) |
| `nela-api` | `backend/nela-api` | Spring Boot back end; one image runs as container `nela-api` or `nela-worker` |
| `nela-web` | `frontend` | Next.js wizard (German UI) |
| API contract | `api/openapi.yaml` | Source of truth for server interfaces and the TypeScript client |
| Infrastructure | `infra/` | Local stack, Dockerfiles, staging on ERIKA's server |

- Build plan: kept outside the repository
- Local setup: [docs/dev-setup.md](docs/dev-setup.md)
- Decisions: [docs/adr/](docs/adr/)
- Running NELA locally and on the server: [docs/running.md](docs/running.md)
- Staging: [docs/ops/staging.md](docs/ops/staging.md)
