# OWASP ASVS 4.0.3 Level 1 – self-assessment (build plan Stage 10, NF-05)

Stand: 1 Dec 2026, release candidate before the beta. Status: **met**, **accepted** (risk known and accepted with a
reason) or **open** (to fix before the beta). Evidence points at code or tests in this repository.

| Area | Requirement (summary) | Status | Evidence |
| --- | --- | --- | --- |
| V1 Architecture | Trust boundaries, one-way ERIKA link, isolation from ERIKA | met | ADR 0004, ADR 0012; `NeighbourIsolationIT`, `ErikaLinkIT` |
| V2.1 Passwords | ≥ 12 characters, no composition rules, no email/account name in it | met | `PasswordPolicy`, `PasswordPolicyTest` |
| V2.1.7 | New passwords checked against breached passwords | met | k-anonymity check (Stage 10), fail open; `PasswordPolicyTest` |
| V2.2 Authenticator lifecycle | Lockout after failed logins, rate limit per IP, notification of changes | met | `AuthIT` (lockout, rate limit), password-changed mail |
| V2.5 Recovery | Reset links one-time, 1 h, no account enumeration | met | `AuthIT` |
| V2.8 One-time passwords | TOTP optional, secrets encrypted at rest, recovery codes hashed | met | `Totp`, `TotpSecretCipher`, `AuthIT` |
| V3 Sessions | Server-side sessions, new id at login, secure/HttpOnly/SameSite cookies, logout invalidates | met | `SecurityConfiguration`, Spring Session JDBC, `AuthIT` |
| V4 Access control | Deny by default; OWNER-only paths; tenant isolation by RLS forced on every account table | met | `SecurityConfiguration`, `RolesIT`, `TenancyDatabaseIT`, isolation tests in every stage |
| V5.1 Input validation | Contract validation (OpenAPI → bean validation), server-side checks of all amounts and dates | met | generated interfaces, service validations, ITs |
| V5.2 Sanitisation | No HTML from users rendered unescaped (React), PDF text drawn as text | met | front end; `StatementPdf` |
| V5.3 Output encoding / injection | Parameterised SQL only (JdbcClient), no dynamic SQL from input | met | repositories; export uses fixed table names |
| V5.5 Deserialisation | Jackson without default typing; XML parsed by invoice-core | met | `ProductionReadinessIT` (XXE, billion laughs) |
| V6 Cryptography | TLS via Caddy; TOTP secrets AES-GCM; tokens/codes only as SHA-256; random tokens from SecureRandom | met | `Secrets`, `TotpSecretCipher`, `costs.Secrets` |
| V7 Errors and logging | RFC 9457 without stack traces; no tenant names, amounts or receipt content in logs; audit log hash-chained | met | `Problems`, logging rules (CLAUDE.md), `AuditChainIT` |
| V8 Data protection | Data minimisation (pre-fill only, no invoice content), export, deletion after 30 days, backups encrypted | met | ADR 0008, ADR 0011, ADR 0013; `LifecycleIT` |
| V9 Communication | HTTPS only with HSTS; internal ERIKA calls with mutual TLS | met | `nela.caddy`, `InternalPort`, `ErikaLinkIT` |
| V10 Malicious code | Dependencies pinned; image scan (Trivy, HIGH/CRITICAL fail the build) | met | CI job "End-to-end"; local scan of both images 1 Dec 2026: 0 findings |
| V11 Business logic | Idempotency keys on creating POSTs, ETags on edits, frozen statements, licence check server-side | met | `Idempotency`, `Etags`, `StatementsIT`, `BillingIT` |
| V12 Files | Size limit 20 MB, direct upload to quarantine, ClamAV first (fail closed), magic-byte type check, write-once storage, download via short-lived links | met | ADR 0008; `CostsAndReceiptsIT` (EICAR), `ProductionReadinessIT` |
| V13 API | CSRF tokens for state-changing requests; webhooks signed (Stripe, mail) | met | `SecurityConfiguration`, `BillingIT`, `StatementsIT` |
| V14 Configuration | Security headers (HSTS, nosniff, referrer, permissions, CSP), no default credentials, secrets only from environment | met | `nela.caddy`, `proxy.ts` (CSP), `.env.example` files |

## Findings

| # | Finding | Status | Reason / plan |
| --- | --- | --- | --- |
| 1 | The breached-password check fails open when the API is down | accepted | As in ERIKA: sign-up must stay available; the other rules apply |
| 2 | XML parsing hardening relies on invoice-core's parser settings | accepted | Tested with XXE and billion-laughs payloads (`ProductionReadinessIT`); invoice-core is pinned (ADR 0003) |
| 3 | No WAF; rate limits only for sign-in | accepted | Same as ERIKA; Caddy logs and the 5xx alert watch for abuse |
| 4 | Penetration test by a third party | open (after beta) | Planned before the public launch (Stage 12) |
