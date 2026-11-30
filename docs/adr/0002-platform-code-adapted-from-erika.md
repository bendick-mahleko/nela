# ADR 0002 – Platform code adapted from ERIKA, not yet a shared library

Status: accepted, 30 Nov 2026 (build plan Stage 1)

## Context

The design (decision N2) assumes a shared library `platform-commons` with identity, billing, audit, PDF, mail and
storage. In ERIKA this code is not a library: it is the package `de.erika.platform` (about 1,900 lines) plus the
`identity`, `billing` and `audit` modules inside ERIKA's back end, built around ERIKA's *workspace* tenant model.
ERIKA's MARA build plan also records that no `platform-commons` was extracted.

Extracting a library now would mean refactoring ERIKA's back end, which is in active use and has work in progress,
before NELA has written its first feature.

## Decision

- NELA gets its own package `de.nela.platform`, adapted from ERIKA's code: job queue, worker, runtime roles, object
  storage, problem details, request IDs, health, startup probe. "Workspace" becomes "account", `erika.*`
  properties become `nela.*`.
- Identity, billing, audit, PDF and mail are adapted the same way in the stage that needs them (4, 7, 8), copying
  ERIKA's tested behaviour, not inventing new behaviour.
- ERIKA's repository is not changed.

## Consequences

- Fixes in shared behaviour must be applied in both apps. Each copied file names its ERIKA origin in a comment.
- Extracting a real `platform-commons` stays possible once both apps have settled; it is a separate piece of work
  with its own plan, not part of a NELA stage.
