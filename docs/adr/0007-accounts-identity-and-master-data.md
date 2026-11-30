# ADR 0007 – Accounts, sign-in and master data

Status: accepted, 30 Nov 2026 (build plan Stage 4)

## Context

Stage 4 brings landlord accounts (AC-03, NF-04, NF-05) and the property and tenancy master data (PT-01 to PT-04).
ERIKA has a tested identity module built around workspaces and mandatory 2FA; NELA's users are private landlords
who sign in once a year.

## Decisions

- **Identity adapted from ERIKA** (ADR 0002) into the module `identity`: Argon2id, server-side sessions (Spring
  Session JDBC, cookie `NELA_SESSION`, 12 h idle), CSRF double-submit cookie, lockout after 5 failed attempts,
  in-memory rate limit per client IP, email verification, password reset ending every session, hash-chained audit log
  (module `audit`).
- **2FA is optional** (NF-05 "2FA available"), unlike ERIKA: TOTP with ten single-use recovery codes, recommended on the
  account page. Sign-in asks for the code only when the user turned it on.
- **Roles:** OWNER and HELPER (Requirements §2). Owner-only paths are enforced in `SecurityConfiguration` (account
  changes, members, invitations, deleting properties); billing, finalising and sending join that list in Stages 7–8.
- **Helpers join by invitation**: a single-use link (14 days) to the invited address. A new user signs up with it (the
  link proves the address, so no extra verification); an existing user accepts it while signed in. Previews of a link
  use a `SECURITY DEFINER` function that returns exactly one invitation, so `account` and `invitation` have RLS for
  the app role but not forced for the owner (listed in `TenancyDatabaseIT`).
- **Terms and AVV (NF-04):** sign-up needs the current terms version (`nela.identity.terms-version`); each acceptance is
  stored in `terms_acceptance` with version and time and is audited. The legal texts are drafts until the lawyer signs
  them off.
- **Master data** in the modules `properties` (property, units, live area check) and `tenancies` (tenancies,
  prepayment history, agreed items). Every table carries `account_id` and forced RLS. Overlapping tenancies in one unit
  are refused by the service (friendly 409) and by a PostgreSQL exclusion constraint (`btree_gist`), so a concurrent
  request can't slip through. Agreed items are the engine's `CostCategory` names; absent means all BetrKV items.
- **Write conventions:** POSTs that create take an `Idempotency-Key`; edits need `If-Match` with the ETag (428 if
  missing, 412 on a stale version). Prepayments and agreed items are part of the tenancy resource and are replaced as a
  whole.
- **Wizard autosave (NF-03):** every form saves shortly after the last change, on blur and when the page is hidden;
  one save at a time per record, and changes made during a save are saved right after it.

## Consequences

- The breached-password check (ASVS 2.1.7, ERIKA's k-anonymity call) is not in yet; it comes with the security
  hardening in Stage 10.
- A local database created before Stage 4 lacks `btree_gist`; recreate it (docs/dev-setup.md). On staging,
  `create-nela.sql` creates the extension.
