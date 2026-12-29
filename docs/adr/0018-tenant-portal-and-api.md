# ADR 0018 – Tenant portal and tenant API (OD-07)

Status: **proposed, 29 Dec 2026**. Nothing is built. The owner chose option B (access links) and deferred the tenant
API (option 4b) on 29 Dec 2026. Waits for the GDPR/AVV review named in the build plan (Stage 14): the questions
below went into `docs/legal/mieterportal-pruefung.md`.

## Context

The build plan's Stage 14 asks for "a tenant portal with receipt inspection and a tenant API (OD-07); the first time
tenants get NELA accounts, so the GDPR roles and the AVV need a fresh review".

What exists today:

- A finalised statement version is frozen and append-only (ADR 0010). Each tenant has a `tenant_statement` row
  (names, address, email, balance) and a PDF in `statement_document`.
- Delivery is an event log per tenant statement: email, post or by hand (ADR 0010). The 12-month objection period
  runs from the earliest delivery day (`Deadlines.objectionUntil`, ADR 0015).
- Objections are recorded by the landlord after the tenant has raised them outside NELA (`statement_objection`,
  ADR 0015).
- The receipt pack (OD-06, ADR 0016) is a ZIP of the receipts behind one tenant's statement, built from the frozen
  version, which the landlord downloads and hands over for the tenant's inspection.

So the tenant already receives everything on paper or by email. What a portal adds is online access to the same
documents, mainly the receipts, which today need a meeting, copies or a ZIP sent by the landlord.

Tenants have no relationship with NELA. The landlord is the controller for their data; NELA processes it for the
landlord under the AVV. Every option below must keep that, or deliberately change it.

## Options

### 1. How a tenant gets in

| | A. Tenant accounts | B. Access link per tenant statement | C. No portal |
| --- | --- | --- | --- |
| What it is | Tenants sign up with email and password, like landlords | The landlord releases a statement for online inspection; the tenant gets a long random link (email) or a QR code with a short code (letter) | Keep the receipt pack ZIP (OD-06) as the only way |
| GDPR | A new kind of NELA user. NELA would likely be an independent controller for the login data; new privacy notice, deletion on move-out, support for tenants | Stays processing for the landlord: the landlord decides per statement, the link opens only that statement, no tenant user exists | Nothing new |
| Security | Passwords, reset, 2FA, rate limits and account recovery for a large, untrained group | A bearer link: anyone who has it sees the statement. Mitigated by expiry, revocation, a second code for the letter, and no search indexing | Nothing new |
| Effort | Large: identity, roles, tenant-to-tenancy matching across landlords and years | Medium: one table, one public read path, a few pages | None |
| Tenant experience | Best when one tenant has many statements over years | Good for the yearly statement; a new link each year | Depends on the landlord |

**Recommendation: B.** It delivers the plan's goal (receipt inspection online) without making tenants NELA users,
which is the part of OD-07 that triggers most of the GDPR and AVV work. A later move to accounts stays possible.

### 2. What the tenant sees

Recommended scope, read-only:

- the tenant's own statement PDF, and later correction versions of the same tenancy and period;
- the receipts behind that statement: the same set as the receipt pack (OD-06), built from the frozen version, each
  receipt viewable and downloadable, with the `Belegverzeichnis`;
- the objection deadline as NELA already computes it, with a sentence that objections go to the landlord.

Not shown: other tenants' statements, the landlord summary, tenancy details, meter readings beyond what the PDF
already contains, or anything from a version that wasn't released.

**Receipts can contain other people's data** (for example a heating company's list of all units, or an invoice that
names another tenant). NELA can't redact automatically. Recommendation: the landlord sees the list of receipts before
releasing and can switch individual receipts off ("nur vor Ort einsehbar"); the tenant then sees that the receipt
exists but not its content. Whether this is enough, or whether some receipt types must be off by default, is a
question for the lawyer.

### 3. Objections through the portal

Letting the tenant raise an objection online would create a legal effect (receipt of the objection within the
deadline). Recommendation: **not in the first step.** The portal says how to object to the landlord; the landlord
keeps recording objections as today. A later step could add a form that creates an `OPEN` objection with the date
of receipt, after the lawyer has looked at the wording and proof of receipt.

### 4. Tenant API

The plan names a tenant API without a concrete consumer. Options:

- **a. Read-only JSON under the same link:** the tenant statement's positions, keys, shares, amounts and balance,
  versioned (`/api/v1/public/statements/{token}`), for tenant associations or the tenant's own tools.
- **b. Defer** until a consumer (for example a Mieterverein) asks for it.

**Recommendation: b, with a designed path to a.** The JSON is built from the same frozen data as the PDF, so adding
it later is cheap. Publishing an API without a user would freeze a format nobody has checked. `PeriodResult` gets
no new fields either way (ADR 0016); the JSON is a view.

## Proposed design (if B is chosen)

- **Module `portal`** (Spring Modulith). Depends only on a new published interface in `statements`
  (`TenantStatementAccess`: the released statement's documents and receipt list) and never reads other tables.
- **Table `tenant_access`** (account table: `account_id`, RLS forced, policy, index, `delete_account`, export):
  `tenant_statement_id`, `token_hash` (SHA-256, like invitations and ERIKA link codes), `code_hash` for letters,
  `released_by`, `released_at`, `expires_at`, `revoked_at`, `hidden_receipts`. Append-only except revocation.
- **Access log:** first and last opened day and a count per access, no IP address or user agent. Enough to show the
  landlord "opened on …" and to answer a tenant's dispute about access.
- **Expiry:** the end of the objection period plus 3 months, or 15 months after release if the statement wasn't
  delivered. The landlord can revoke at any time. Statements are never deleted by expiry, only the access.
- **Public read path** `/api/v1/public/statements/{token}/…`: no session, its own rate limit per IP and per token,
  token lookup through a `SECURITY DEFINER` function that returns only the account and tenant statement id, then
  `TenantContext.enterAccount`. Files are streamed through the API, never as bucket URLs.
- **Letters:** a QR code and a 6-character code on the cover letter need a new template version (released templates
  are never edited, ADR 0010) and a new PDF layout snapshot.
- **Web:** `/einsicht/{token}` (German UI, axe, 375 px), `noindex`, `Referrer-Policy: no-referrer`. Caddy already
  redacts `token=` in logs; the path form needs the same filter.
- **Switch:** `NELA_TENANT_PORTAL_ENABLED`, off by default. OWNER-only release and revocation (`SecurityConfiguration`).
- **Operations:** a figure in `ops_metrics()` (open accesses, accesses past expiry) and an alert (ADR 0013).

## Questions for the lawyer and the data protection review

1. With option B, does NELA stay a processor for the landlord, and which AVV changes are needed (new purpose
   "online inspection by tenants", access log, retention)?
2. Is a link sent by email, or printed with a code in the letter, an adequate way to grant inspection under § 259
   BGB, and does it replace inspection in person or copies, or only add to them?
3. Which receipts may be shown online without redaction, and is the landlord's per-receipt switch enough?
4. Who provides the tenant-facing privacy notice (the landlord as controller, with NELA's template), and what must it
   say?
5. How long may access stay open, and is the proposed expiry (objection period plus 3 months) right?
6. For a later step: what must an online objection form say, and what counts as proof of receipt?

## Not part of this proposal

Tenant accounts and passwords, uploads by tenants, messages between tenant and landlord, payments, and access for
property managers' tenants across several landlords.

## Consequences

- If accepted, the first step is the read-only portal with access links and receipt inspection. Objections online
  and the JSON API are separate later decisions.
- Until the review answers questions 1–5, nothing is built. ADR 0017's reason for not building OD-07 still holds.
