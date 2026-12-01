# ERIKA → NELA: what ERIKA has to build (build plan Stage 9)

Written for the ERIKA developers. NELA's side is finished (ADR 0012 in NELA's repository); ERIKA's side is built in
ERIKA's repository. Everything ERIKA calls on NELA is in NELA's `api/openapi.yaml` under the tags `erika` and
`erika-internal`.

## 1. Button and link flow

1. On a supplier invoice, ERIKA shows **"An NELA senden"** if the ERIKA user has linked NELA; otherwise
   **"Mit NELA verknüpfen"**.
2. Linking: create a random `state`, keep it in the user's session, and send the browser to
   `https://<nela-domain>/verknuepfen/erika?redirect_uri=<registered address>&state=<state>`.
   The return address must be registered in NELA (`NELA_ERIKA_REDIRECT_URIS`), e.g.
   `https://<erika-domain>/integrationen/nela/rueckkehr`.
3. NELA sends the browser back to `<redirect_uri>?code=<code>&state=<state>`. Check `state`, then exchange the code
   within 5 minutes, server to server:

   `POST https://nela-api:8443/api/v1/internal/erika/token` with `{"code": "...", "redirectUri": "<same address>"}`
   → `{"accessToken": "...", "label": "Lindenstraße 5, 04109 Leipzig"}`.
4. Store **only** the token, encrypted, for this ERIKA user (with the label to show "verknüpft mit …"). Never log it.

## 2. Push

`POST https://nela-api:8443/api/v1/internal/erika/costs` with the headers `Authorization: Bearer <token>` and
`Idempotency-Key: <ERIKA invoice id>`, and the body:

```json
{
  "fileName": "RE-2027-0815.pdf",
  "contentType": "application/pdf",
  "contentBase64": "<original file, at most 20 MB>",
  "invoice": {
    "supplier": "Stadtwerke Leipzig GmbH",
    "invoiceNumber": "RE-2027-0815",
    "issueDate": "2027-12-15",
    "grossAmount": "1070.00",
    "periodFrom": "2027-01-01",
    "periodTo": "2027-12-31"
  }
}
```

Answers: `201` with `{costId, receiptId, periodId, propertyId}` (a repeat with the same key returns the same cost);
`401 ERIKA_LINK_INVALID` – the link was revoked in NELA: delete the token and show "Verknüpfung aufgehoben";
`409 NO_OPEN_PERIOD` – tell the user to start a statement period in NELA. Problem details carry a stable `code`.

## 3. Unlink

When the user unlinks in ERIKA: `DELETE https://nela-api:8443/api/v1/internal/erika/link` with the token, then delete
it. If NELA answers 401, the link was already revoked; delete the token anyway.

## 4. Mutual TLS

- ERIKA gets a client certificate (EC P-256 or RSA 3072, 1 year) for `erika-api`, signed by an ERIKA-owned CA. The
  CA's **public** certificate goes to NELA (`/opt/nela/internal-tls/erika-client-ca.crt`); the private keys stay with
  ERIKA.
- ERIKA trusts NELA's server certificate for `nela-api` (the file `nela-api.crt` from NELA's operator).
- Calls go over the shared Docker network to `nela-api:8443`; the port is not reachable from the internet. Without a
  valid client certificate the TLS handshake fails.

## 5. Tests on ERIKA's side

Push without a link, with a revoked token and with a wrong certificate must fail; ERIKA must not store anything from
NELA except the token and the label.
