# ADR 0010 – Finalising, PDFs and delivery

Status: accepted, 1 Dec 2026 (build plan Stage 7)

## Context

Stage 7 turns a checked draft into a frozen, versioned statement, renders it as PDFs and delivers it with a logged
date (UC-08, UC-09, OD-01 to OD-05, NF-06, N5). The plan named an HTML-to-PDF renderer (Gotenberg/Chromium).
ERIKA renders its report PDFs with PDFBox in the worker and checks PDF/A with veraPDF.

## Decisions

- **Module `statements`** (depends on `periods` only). `periods` publishes `PeriodFinalisation`: `prepare` recalculates
  and returns everything to freeze (input as JSON, the reviewed result view, recipients, property address);
  `markFinal`, `markSent`, `reopen` change the period's state, which stays owned by `periods`.
- **Frozen means frozen (N5).** `POST /periods/{id}/finalise` refuses with `SENDER_MISSING` or `PERIOD_HAS_BLOCKERS`
  and otherwise stores, in one transaction, `statement_version` (input snapshot, result view, engine, rule-set and
  template versions, sender, property address, content hash) and one `tenant_statement` per tenancy (address and
  email at that moment). The app role has **no UPDATE, DELETE or TRUNCATE** on `statement_version`,
  `tenant_statement`, `statement_document` and `delivery_event` (V6); a test proves even raw SQL fails.
  Snapshot columns are `json`, not `jsonb`, so the stored text is exactly what the SHA-256 covers.
- **Reproducibility.** The input snapshot is written by `PeriodInputJson` (lossless: decimals as strings) and the
  hash of the engine result's text is stored; `recalculatedResultHash` recalculates with the recorded rule set and
  must match (tested).
- **Corrections (NF-06).** `POST /periods/{id}/reopen` makes the period a draft again; the next finalising creates
  version n+1 with `corrects` set, shown as "korrigierte Abrechnung". Earlier versions stay readable and
  downloadable; only the newest can be sent (`STATEMENT_SUPERSEDED`).
- **PDFs with PDFBox, not Gotenberg** (deviation): as in ERIKA's `ReportPdf`, rendered by the worker
  (`statements.render`, idempotent, files stored write-once under `acc/<account>/<sha256>`). NELA adds **PDF/A-2b**:
  Liberation Sans embedded (SIL OFL, from `openpdf-fonts-extra`), XMP metadata, sRGB output intent; checked with
  veraPDF in tests. No extra container, no Chromium. PDFs are **not tagged** (PDF/UA) yet; that needs a structure tree
  and is left for the accessibility pass in Stage 10.
- **Documents per version:** one PDF per tenant (cover letter, statement with every BR-09 item, § 35a list if
  labour, prepayment letter if a new prepayment applies, the calculation steps if the setting is on), the landlord
  summary (PDF) with a CSV for Anlage V, and a print bundle of all tenants. Every page names the rule-set, engine and
  template versions and the SHA-256 of the version.
- **Letter texts are versioned templates** (`statements/templates/<version>.json`, like the rule sets in ADR 0006):
  no legal wording in code; a version records its template version; a template in use is never edited.
  `2027.1` is the draft for the lawyer (`docs/legal/vorlagen-pruefung-2027.md`).
- **Sender and bank details** (`statement_settings`, OWNER only) are frozen into each version; the IBAN is checked
  with its checksum.
- **Delivery (OD-04)** is an append-only event log per tenant: email is `QUEUED` → `SENT` (worker, with the PDF
  attached, our own Message-ID, Reply-To the landlord) → `DELIVERED`/`BOUNCED` from the provider's webhook; post and
  hand delivery are recorded as `HANDED_OVER` with the day (between finalising and today). The mail body has no
  amounts. The first delivery marks the period `SENT`.
- **Mail webhook** `POST /api/v1/webhooks/mail`: no session, no CSRF; authenticated by HMAC-SHA256 of the raw body
  with `NELA_MAIL_WEBHOOK_SECRET` (off when empty); since the security review (Dec 2026) the signed text is
  `<unix time>.<body>`, header `t=…,sha256=…`, and a time more than 5 minutes off is refused (no replay). The account is found by Message-ID through the SECURITY DEFINER
  function `delivery_account_by_message`, so RLS on `delivery_event` is enabled but not forced (listed in
  `TenancyDatabaseIT`). The payload `{messageId, event, occurredAt}` is NELA's; the EU provider's format is mapped
  onto it when the provider is chosen (Stage 10).
- **Roles:** finalising, reopening, delivery and the sender settings are OWNER-only (`SecurityConfiguration`);
  helpers can look. The licence lock on finalising follows in Stage 8.

## Consequences

- Stage 8 (licence) adds the payment check in front of `finalise`; Stage 8 account deletion has to run as
  `nela_owner`, because the app role can't delete statement rows.
- ⚖ for the lawyer: payment term (30 days), wording of the objection period, the prepayment adjustment ("ab der
  nächsten Mietzahlung nach Zugang"), whether email counts as text form for the statement, and the trace appendix.
