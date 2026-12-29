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

## Internal review before the pen test (28 Dec 2026)

A code review of sign-in and roles, account isolation, uploads and parsing, integrations and the web surface.
No path from one account to another account's data was found. Fixed, each with a test:

| # | Finding | Fix | Test |
| --- | --- | --- | --- |
| R1 | The internal-port guard compared the raw URI: `/api/v1/%69nternal/...` or `X-Forwarded-Prefix` reached the ERIKA endpoints on the public port without mutual TLS | Guard on the decoded servlet path; forwarded headers only from internal proxies (`forward-headers-strategy: native`) | `ErikaLinkIT` |
| R2 | Sign-in rate limit keyed on a client-chosen `Forwarded` header (reported) | Not reproducible with Spring 7, but the native strategy trusts `X-Forwarded-For` only from the private network | `ForwardedHeadersIT` (regression guard) |
| R3 | Uploads kept the uploader's extension (`.hta` as XML), XML checked only for a leading `<` | Stored name gets the extension of the checked type, format characters removed; XML must parse without DOCTYPE; HEIC needs a HEIF brand | `ReceiptRulesTest` |
| R4 | OCR loaded PDFs without a memory limit (Flate bomb) | Flate streams may inflate to 128 MB in total, checked before reading; memory-capped loading; production JVM exits on OOM | `OcrTest` |
| R5 | A deletion job retry deleted the files of an account whose closure was withdrawn | Files go only once the account row is gone | `LifecycleIT` |
| R6 | Invitations couldn't be withdrawn and stayed valid after removal | `DELETE /account/invitations/{id}`; a new invitation, an acceptance or a removal withdraws older ones | `RolesIT` |
| R7 | `past_due`/`unpaid` subscriptions counted as a licence | Only `active`, `trialing` and beta licences | `BillingIT` |
| R8 | Open redirect after sign-in via `/\evil.example` | `lib/safeNext.ts`: one leading `/`, no backslash or control characters | `skeleton.spec.ts` |
| R9 | CSV exports ran formulas (`=HYPERLINK(...)`) | `GermanCsv.cell` puts `'` before `= + - @` (numbers excepted) in every export; imports remove it again | `OcrTest` |
| R10 | 2FA could be set up with a session alone; password guesses on the 2FA pages unlimited | Set-up needs the password; 5 wrong passwords per user in 15 min; mail on every change | `AuthIT` |
| R11 | An unconfirmed sign-up blocked the address for good | A second sign-up points to the password reset, which confirms the address and replaces the password | `AuthIT` |

The lower findings, fixed on 29 Dec 2026:

| # | Finding | Fix | Test |
| --- | --- | --- | --- |
| L1 | Account export and receipt pack built in memory | Both written to a temporary file and streamed; receipt packs one at a time per account, 30 per hour | `LifecycleIT`, `StatementsIT` (regression) |
| L2 | The worker read an upload before checking its size | Size from the object's metadata first; above the declared size or 20 MB it is rejected unread | `CostsAndReceiptsIT` (regression) |
| L3 | Deleted files stayed recoverable as old versions for 30 days; unscanned uploads for about 31 | Account deletion removes every version and delete marker; old versions under `upload/` expire after 1 day | `LifecycleIT` |
| L4 | One-time tokens in Caddy's access log; older reset links valid after a reset | Caddy redacts `token=` and invitation tokens and drops cookies from the log; a successful reset ends the other reset links | `AuthIT`; log filter checked in Caddy 2.11 |
| L5 | Staging on the same site: a staging page could set the CSRF cookie and send a form | The CSRF token counts only in the `X-XSRF-TOKEN` header, never as a `_csrf` form field (a custom header needs a CORS preflight) | `AuthIT` |
| L6 | Mail webhook signature without a time | Signed text `<unix time>.<body>`, header `t=…,sha256=…`, 5 minutes tolerance | `StatementsIT` |
| L7 | Statement mails usable as a spam or phishing relay | At most 100 emails per account and day (`MAIL_LIMIT_REACHED`) | `StatementsIT` |
| L8 | Metrics on the management port open to every container on the shared network | `/actuator/prometheus` needs `Authorization: Bearer NELA_METRICS_TOKEN`; health stays open for deploy checks | `WalkingSkeletonIT` |
| L9 | Single-column foreign keys: a child row could point to another account's parent | `UNIQUE (account_id, id)` on parents and composite foreign keys for all 26 references (V14) | `TenancyDatabaseIT` |
| L10 | `TenancyDatabaseIT` only looked for `current_account_id()` in the policy text | Exact `USING` and `WITH CHECK` per table (two listed exceptions), one policy per table, the `SECURITY DEFINER` functions pinned, no views | `TenancyDatabaseIT` |
| L11 | `delete_account`'s membership check could never see other memberships | The check runs under the user's scope (V14) | `LifecycleIT` (regression guard) |
| L12 | Removing a member signed them out of every account | Only their sessions in that account end | `RolesIT` |
| L13 | Finished jobs (names, addresses) kept for ever | Purged daily: succeeded after 7 days, failed after 30; figure `jobs_past_retention`, alert `NelaJobRetentionNotRun` | `JobRetentionIT`, promtool |
| L14 | Any client certificate from ERIKA's CA accepted on the internal port | The certificate must name `erika-api` (`NELA_INTERNAL_CLIENT_NAME`) | `ErikaLinkIT` |
| L15 | No limit on request bodies | Caddy: 2 MB for `/api/*` (files go to the bucket directly) | Caddy validate |

Left as they are, with the reason:
- HELPER may `GET /billing`: the dispatch step shows helpers whether finalising is licensed; read only.
- Outbox mails still carry no account id: `delete_account` removes an account's jobs, which would drop the closure
  mails; the retention above limits how long their payloads stay.
- A separate domain for staging and ERIKA binding `state` to the browser session are decisions outside this
  repository; the header-only CSRF check closes the path the review described.
- ERIKA's ClamAV must run with `AlertExceedsMax yes` and `StreamMaxLength` of at least 21 MB, otherwise files over the
  scan limits pass as clean: check on the server during set-up (docs/ops/staging.md).
- Not security, but broken: a signed-in tax advisor can't accept a second invitation, and there is no way to switch
  between accounts.
