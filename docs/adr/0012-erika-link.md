# ADR 0012 – The ERIKA link

Status: accepted, 1 Dec 2026 (build plan Stage 9)

## Context

Users of both apps can press "An NELA senden" on an ERIKA supplier invoice, but only after they linked the
accounts (design decision N8). This is the only connection between the apps and it runs one way: ERIKA pushes to
NELA; NELA can't read anything in ERIKA (ADR 0004). NELA's repository must not change ERIKA's.

## Decisions

- **Consent, OAuth-style.** ERIKA sends the browser to `/verknuepfen/erika?redirect_uri=…&state=…`. The NELA
  owner sees what ERIKA may do (send invoices as draft costs, read nothing) and picks the default property.
  NELA answers with a one-time code (5 minutes, stored as SHA-256) on ERIKA's **registered** return address
  (`NELA_ERIKA_REDIRECT_URIS`, exact match; anything else is refused, so codes can't leak to other sites).
- **Token.** ERIKA's back end exchanges the code server to server for an opaque 256-bit token, bound to the NELA
  account and the consenting user; NELA stores only its SHA-256. One active link per account; a new link revokes
  the old one. The owner revokes in NELA (`DELETE /erika-link`), ERIKA revokes from its side
  (`DELETE /internal/erika/link`); the token stops working at once.
- **Mutual TLS on an internal port.** `nela-api` opens a second Tomcat connector (`NELA_INTERNAL_PORT`, 8443 on
  staging) that requires a client certificate signed by ERIKA's CA. It isn't published or routed by Caddy; only
  containers on the shared Docker network reach it. `/api/v1/internal/**` answers only on that port, and that port
  answers nothing else (`InternalPortGuard`). A wrong or missing certificate fails the TLS handshake. Every call
  also needs the link token: the certificate says "this is ERIKA", the token says "for this NELA account".
- **NELA holds no ERIKA credentials.** It has its own server certificate and key, ERIKA's public CA certificate,
  and hashes of the codes and tokens it issued. ERIKA holds the token and its own client key.
- **The push** (`POST /internal/erika/costs`, `Idempotency-Key` = ERIKA's invoice id) carries the original file
  (PDF or XML, Base64, at most 20 MB) and the values ERIKA already parsed (supplier, number, date, gross amount,
  invoicing period). NELA:
  - stores the file as a receipt and runs it through the same pipeline as a browser upload: ClamAV first, type
    check, write-once storage, invoice-core pre-fill (ADR 0008) – ERIKA's checks are not trusted;
  - creates a **draft cost** (`source = ERIKA`) in the open period of the supplier's property: category suggested
    from the supplier, amount fully passable, the invoicing period if it touches the statement period, and **no key**
    – so it blocks finalising until the landlord has looked at it (BR-09);
  - remembers the supplier; the owner can send each supplier's invoices to another property (`PUT /erika-link`);
  - refuses with `NO_OPEN_PERIOD` if the property has no draft period.
- **Module:** the link and the intake live in `costs` (which owns receipts and costs); `costs` asks `periods` for the
  open period through its `PeriodLookup` port. No new module dependency.
- **ERIKA's side** (button, token store, push call, its client certificate) is specified in
  `docs/integration/erika-link.md` and built in ERIKA's repository, not from here.

## Consequences

- The link is off (`NELA_ERIKA_ENABLED=false`, `NELA_INTERNAL_PORT=0`) until ERIKA's side is deployed; nothing
  else depends on it (build plan: first thing to cut).
- A consenting user who later leaves the account doesn't revoke the link automatically; the owner sees it under
  "Konto" and can revoke it. Revisit if helpers may ever link.
- Certificates expire: renewing NELA's server certificate or ERIKA's CA is an operations task (Stage 10 monitoring).
