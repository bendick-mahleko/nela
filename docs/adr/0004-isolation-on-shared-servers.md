# ADR 0004 – Isolation from ERIKA on shared servers

Status: accepted, 30 Nov 2026 (build plan Stage 1)

## Context

NELA runs on ERIKA's app server, PostgreSQL server and object storage (design §2, §9, decision N1). The only
intended connection between the two apps is ERIKA pushing a supplier invoice to NELA after the user has linked the
accounts (Stage 9).

## Decision

- **Database:** own database `nela` with roles `nela_owner` (migrations) and `nela_app` (DML only, no BYPASSRLS).
  `CONNECT` is revoked from `PUBLIC`, so ERIKA's roles can't open `nela`; ERIKA revokes the same on `erika`.
- **Object storage:** own bucket with its own access key that can reach only that bucket.
- **Containers:** own Compose project `nela`; it joins ERIKA's Docker network only to be reached by ERIKA's Caddy and
  to reach the PostgreSQL server. NELA has its own site block (`infra/staging/nela.caddy`) on the shared Caddy.
- **Configuration:** all variables are prefixed `NELA_`; secrets are generated per app and never shared.
- **Row-level security** per landlord account inside `nela` (`current_account_id()`), checked for every table by
  `TenancyDatabaseIT`.

## Verification

- `NeighbourIsolationIT` runs PostgreSQL and S3 with a simulated ERIKA set up like ERIKA's bootstrap and proves
  that neither app's database roles or storage keys can open the other's data.
- `create-nela.sql` ends with a query that prints whether either app role can connect to the other's database
  (expected `f | f`).
