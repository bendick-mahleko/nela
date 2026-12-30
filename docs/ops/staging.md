# Staging on ERIKA's server

NELA adds three containers (`nela-web`, `nela-api`, `nela-worker`), one database (`nela`) and one bucket to ERIKA's
staging server (Software Design §9, ADR 0004). It shares ERIKA's Caddy and PostgreSQL server but has its own
database roles, bucket keys and secrets.

## One-time set-up

Do these once, in this order. Steps 1 and 2 change ERIKA's staging set-up, so make them in ERIKA's repository
(`infra/staging/`), not by hand on the server.

1. **Caddy imports NELA's site.** In ERIKA's `infra/staging/Caddyfile`, add `import /etc/caddy/sites/*.caddy` at
   the end, and in ERIKA's `infra/staging/compose.yml` mount `/opt/erika/sites:/etc/caddy/sites:ro` into the `caddy`
   service. Create `/opt/erika/sites` on the server.
2. **DNS.** Point `staging.nela-app.de` (or the chosen staging domain) at the staging server.
3. **Database.** Generate two passwords and run `infra/staging/postgres/create-nela.sql` as the PostgreSQL
   superuser (the command is in the file's header). Its last query must print `f | f`: ERIKA's app role can't open
   `nela`, and NELA's can't open `erika`.
4. **Bucket.** At Hetzner, S3 keys reach every bucket of their project, so create a project used only by NELA
   staging, with an S3 key there; never reuse ERIKA's key. Then run `infra/staging/bucket/setup-bucket.sh` (the
   command is in its header): it creates `nela-staging` and sets versioning, a CORS rule allowing `PUT` from
   `https://staging.nela-app.de` (browser receipt uploads), and two expiry rules (objects under `upload/` after
   one day, non-current versions after 30 days), and reads them back. Receipts are scanned by ERIKA's `clamav`
   service on the shared network (ADR 0008).
5. **Server directory.** Run `python infra/staging/make-env.py <file outside the repository>`: it copies
   `infra/staging/.env.example` with new database passwords and TOTP key and lists the values still to fill in
   (bucket key, SMTP). Copy the file to `/opt/nela/.env` (mode 0600) and keep an encrypted copy outside the
   repository; step 3 uses its two database passwords.
   **Mail (Brevo).** NELA sends through Brevo's SMTP relay (Sendinblue SAS, Paris; chosen Dec 2026). In Brevo:
   accept the data-processing agreement (part of Brevo's terms, appendix 3), add `nela-app.de` as a sending domain and
   enter the records it shows at the registrar: the Brevo code (TXT), DKIM (two CNAMEs `brevo1._domainkey`,
   `brevo2._domainkey`) and DMARC (`v=DMARC1; p=none; rua=mailto:<address>` first; keep an existing DMARC record).
   Brevo no longer asks for an SPF record. Add and verify the sender `no-reply@nela-app.de`. A new account can't send
   over SMTP yet and shows no SMTP login: open a support ticket (help icon → Support and Tickets) asking to activate
   transactional sending, with the use (sign-up, password reset, invitations, statements to tenants) and the
   expected volume; the review takes a business day or two. Then create an SMTP key `nela-staging` under
   "SMTP & API" → SMTP (shown only once). `NELA_SMTP_HOST=smtp-relay.brevo.com`, port 587
   (STARTTLS; 2525 if 587 is blocked), `NELA_SMTP_USER` = the SMTP login shown there, `NELA_SMTP_PASSWORD` = the key.
   Production gets its own key (`nela-production`), so either can be revoked alone.
   Since Stage 7, `NELA_MAIL_WEBHOOK_SECRET` (`openssl rand -hex 32`) enables delivery reports: the mail provider
   posts to `/api/v1/webhooks/mail` with `X-Nela-Signature: t=<unix time>,sha256=<HMAC of "time.body">` (ADR 0010;
   more than 5 minutes off is refused). Brevo's webhooks don't sign in this format, so delivery reports need a small
   adapter first; until then leave it empty and statements are shown as "sent", not "delivered".
   Since Stage 8: payments are off until `NELA_BILLING_ENABLED=true` and the Stripe settings in
   `docs/ops/billing.md` are set. The bucket needs a lifecycle rule expiring **non-current versions** after 30
   days; deleting a closed account (AC-03) also removes the older versions of its files right away.
   Since Stage 9 (ERIKA link, ADR 0012): put NELA's server certificate and key for the internal port
   (`nela-api.crt`, `nela-api.key`, with `nela-api` as subject alternative name) and the **public** CA certificate
   that signs ERIKA's client certificate (`erika-client-ca.crt`) into `/opt/nela/internal-tls` (mode 0750, key
   0640). ERIKA's client certificate must carry the name `erika-api` (DNS subject alternative name or common
   name; `NELA_INTERNAL_CLIENT_NAME` to change it), so other services signed by the same CA can't call NELA.
   NELA never holds ERIKA's private key or any ERIKA secret. ERIKA's ClamAV must run with `AlertExceedsMax yes` and
   `StreamMaxLength 21M` (or more), so files over the scan limits are refused instead of passing as clean. Then set `NELA_INTERNAL_PORT=8443`,
   `NELA_ERIKA_ENABLED=true` and ERIKA's return address; the steps for ERIKA are in
   `docs/integration/erika-link.md`.
6. **GitHub.** In NELA's repository set `STAGING_SSH_KEY`, `STAGING_KNOWN_HOSTS` and `STAGING_SSH_TARGET`
   (environment `staging`). CI reads invoice-core from ERIKA's public repository with its own token; only if
   that repository becomes private, add the secret `ERIKA_READ_TOKEN` (read-only access to it).

## Deploying

Push a tag `v*`. CI builds and tests everything, pushes the images, copies `compose.yml`, `nela.caddy` and
`deploy.sh` to `/opt/nela` and runs `./deploy.sh <version>`. The script publishes the Caddy site, starts the new
images, waits until `https://<domain>/api/v1/health` reports `UP` (database, bucket and worker) and rolls back to
the previous tag if it doesn't.

## Stage 1 exit check on staging

After the first deploy:

```bash
curl -s https://staging.nela-app.de/api/v1/health          # "status":"UP", all three components UP
cd /opt/nela && docker compose logs nela-worker | grep "Startup probe from API instance"
```

The worker log line proves the path nela-api → `nela` database → nela-worker → `nela` bucket.
