# ADR 0001 – Modular monolith with a separate engine library

Status: accepted, 30 Nov 2026 (build plan Stage 1)

## Context

The design (§3, §4, decisions N1–N3) asks for six feature modules on top of a pure calculation engine, an invoice
reader shared with ERIKA and platform code shared with ERIKA. NELA is built by one developer and runs as three
containers (web, api, worker).

## Decision

- One Gradle build in `backend/` with two subprojects:
  - `nela-calc`: the engine as a plain Kotlin library with `explicitApi()` and no dependencies besides the Kotlin
    standard library. `CalcPurityTest` (ArchUnit) fails the build if engine code depends on anything outside
    `java.lang`, `java.math`, `java.time`, `java.util` and Kotlin, reads the clock or uses randomness.
  - `nela-api`: one Spring Boot application. The Spring profile selects the role: `api` (container `nela-api`,
    runs migrations) or `worker` (container `nela-worker`). Same image for both, as in ERIKA.
- Feature modules are packages below `de.nela` (`properties`, `tenancies`, `costs`, `periods`, `statements`,
  `deadlines`), each declared with `@ApplicationModule` and its allowed dependencies. `ModularityTest` (Spring
  Modulith) verifies them on every build.
- Background jobs use a PostgreSQL job table with `FOR UPDATE SKIP LOCKED`, as in ERIKA.

## Initial module dependencies

| Module | May use |
| --- | --- |
| properties | platform, contract |
| tenancies | platform, contract, properties |
| costs | platform, contract, properties |
| periods | platform, contract, properties, tenancies, costs |
| statements | platform, contract, periods, billing |
| deadlines | platform, contract, periods, statements, identity |
| billing | platform, contract, properties, identity |
| beta | platform, contract, periods |

`platform` and the generated `contract` are open modules. The table is revised when a stage adds real code; any
change goes through this ADR.

Revisions: Stage 8 (ADR 0011) added `billing` (the licence, adapted from ERIKA's billing module), let `statements`
ask `billing` for the licence before finalising, let `deadlines` and `billing` use `identity` (owners' email
addresses; cancelling the subscription when an account is closed). Identity, audit and billing are modules of
their own beside the six feature modules. Stage 11 (ADR 0014) added `beta` for the beta tools, behind a switch.
