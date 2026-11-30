# ADR 0003 – invoice-core built from ERIKA's source at a pinned commit

Status: accepted, 30 Nov 2026 (build plan Stage 1)

## Context

NELA reads XRechnung and ZUGFeRD receipts with ERIKA's `invoice-core` (design decision N2, requirement CE-02). ERIKA
itself builds invoice-core from source as a Gradle composite build (ERIKA ADR 0020); there is no published artefact.

## Decision

- `backend/settings.gradle.kts` includes invoice-core as a composite build. The declared dependency
  `de.erika:invoice-core:0.7.0` is substituted by the included build.
- Locally the build uses the ERIKA checkout next to NELA (`-Pnela.invoiceCoreDir` overrides the path).
- CI and image builds check out exactly the commit in `invoice-core.pin` from ERIKA's repository. The back-end
  Dockerfile receives it as the named build context `invoice-core`.

## Consequences

- Updating invoice-core is a deliberate change of `invoice-core.pin` plus a full check.
- CI needs read access to ERIKA's repository (secret `ERIKA_READ_TOKEN`).
- Publishing invoice-core to a package registry would remove the checkout; revisit when ERIKA publishes it.
