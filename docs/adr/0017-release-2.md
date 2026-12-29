# ADR 0017 – Release 2: CSV import, tax advisor, OCR

Status: accepted for the parts built, 24 Dec 2026 (build plan Stage 14)

## Context

Release 2 (Nov 2028 – Jan 2029) holds the Could items: RuleSet2029, a tenant portal and tenant API (OD-07), OCR for
paper receipts (CE-08), direct imports from metering services, a CSV import of units and tenants (PT-06),
commercial leases and a read-only tax-advisor role. Several of these depend on decisions outside the code.

## Decisions

- **Built now:** the CSV import (PT-06), the tax-advisor role and OCR (CE-08). They need no legal or partner input.
- **Not built, and why:**
  - *RuleSet2029* needs the lawyer's reading of the amendment items that apply from 1 Jan 2029 (BR-08, questions in
    `docs/legal/frage-co2-5050.md`). A rule set is legal content; it is not written before that answer.
  - *Tenant portal and API (OD-07)* gives tenants NELA accounts for the first time. The plan requires a fresh GDPR
    role analysis and a revised AVV first (who is controller for tenant logins, retention, deletion on move-out).
  - *Commercial leases* differ in VAT and passable costs; the plan makes them a separate decision with the lawyer.
  - *Direct metering-service imports* need API access from ista, Techem or Brunata; none is available to us. The
    CSV template stays the way in (CA-04).
- **CSV import (PT-06):** one German CSV line per tenancy (a line without a tenant is a unit only), template with
  the property's units listed. Units are matched by name; an existing unit's area and occupants are never changed
  by an import (`UNIT_CONFLICT` if the file says otherwise). A preview saves nothing; the import is all or nothing
  in the request's transaction and refuses any faulty line (`IMPORT_INVALID` with each line's error). It lives in
  `tenancies`, which already depends on `properties`; `PropertyDirectory.addUnit` is the new published method. The
  German CSV helpers moved to `platform.csv.GermanCsv` and the heating import uses them unchanged.
- **Tax advisor:** role `TAX_ADVISOR`, invited by the owner like a helper. It may only GET an allowlist
  (`SecurityConfiguration.TAX_ADVISOR_READS`: properties, units, periods, costs with receipts, statements with
  their documents and receipt packs) and use 2FA and support. No tenancy details, meters, billing, members, exports
  or ERIKA link, and no writes. One exception (security review, Dec 2026): the advisor may accept another
  landlord's invitation (`POST /invitations/{token}/accept`) and switch between its accounts
  (`PUT /me/current-account`); both only change the advisor's own membership or session, never an account's data.
  The invitation page tells the advisor what the role can see. The web app sends the advisor to `/unterlagen` (statements' landlord documents and
  the cost list per period) instead of the wizard. Statement PDFs name tenants; the advisor is bound by
  professional secrecy and is the landlord's choice, so this is stated in the privacy notice update, not blocked.
- **OCR (CE-08):** runs in the worker on NELA's own server (Tesseract with German, installed in the back-end image;
  `NELA_OCR_ENABLED`), so no receipt leaves it. A PDF's own text layer is used first; scans and photos (JPEG, PNG)
  go through Tesseract. `ReceiptTextParser` takes only the total and the invoice date; the text is never stored or
  logged (ADR 0008). E-invoices keep priority. The pre-fill is marked `format: "OCR"` and the landlord confirms it.

## Consequences

- Release 2's exit gate is met only for the items built; the other four stay open with their owners (lawyer, data
  protection review, metering services).
- The back-end image grows by Tesseract (about 40 MB).
