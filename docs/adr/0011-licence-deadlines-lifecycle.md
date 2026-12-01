# ADR 0011 – Licence, deadlines, carry-over and account lifecycle

Status: accepted, 1 Dec 2026 (build plan Stage 8)

## Context

Stage 8 lets NELA take money (AC-02), remind landlords of the 12-month deadline (AC-01), start the next year
(AC-04) and hand over or delete all data (AC-03). The lawyer's review runs in parallel; no findings have come in
yet.

## Decisions

- **Licence (module `billing`, adapted from ERIKA's billing module).** One annual Stripe subscription per account,
  bought through Stripe Checkout (card and SEPA direct debit, PayPal behind a flag) and renewed by Stripe Billing;
  the customer portal handles invoices, payment method and cancellation. The worker applies
  `customer.subscription.*` events (stored once in `stripe_event`, signed with the endpoint secret, older events
  never overwrite newer ones) to `billing_account`; `licence_until` is the end of the paid period.
  - **What is locked:** finalising (`LICENCE_REQUIRED`, 402). The final PDFs only exist after finalising, so they are
    locked with it. Calculating, reviewing and the draft stay free.
  - **Price models:** `nela.billing.price-model` = `FLAT` (one price per account) or `PER_UNIT` (quantity = number of
    units at checkout), with a Stripe price each, for the beta test. Changing the quantity of a running
    subscription when units are added is left for after the beta decision.
  - **Off by default** (`NELA_BILLING_ENABLED=false`): locally and in the closed beta everything is unlocked.
- **Deadlines (module `deadlines`).** A `deadline` row per period (due date from `Deadlines.statementDue`, BR-01),
  created from the `PeriodCreated` event and closed by the first `StatementDelivered`. Every morning the worker
  asks `deadline_reminders_due(day)` (SECURITY DEFINER, ids only) and queues one job per reminder; the job writes
  `deadline_reminder` once per period and kind (idempotent), mails the owners and publishes `DeadlineApproaching`.
  Reminders 3 months, 1 month and 2 weeks before; only the latest due one is sent, never a missed one late. The
  reminder run takes the day as an argument, so tests drive it with any date. The wizard shows the deadline as a
  banner on every step until the statement is sent.
- **Carry-over (AC-04).** `POST /periods/{id}/next` creates the following period of the same length with the rule
  set of its end date (`NO_RULE_SET` until a rule set exists, e.g. 2028 before BR-08 is answered). Property, units,
  tenancies and prepayments are master data and don't need copying; the keys used per cost category and the
  metering service carry over as suggestions (`period.key_defaults`). Recurring costs as drafts are CE-07
  (Release 1.1).
- **Export (AC-03).** `POST /exports` queues a job that builds a ZIP from every module's `ExportContributor`
  (each writes only its own tables as JSON, plus receipts and statement PDFs), stores it write-once and offers a
  pre-signed download for 7 days. No password hashes, 2FA secrets or tokens are exported.
- **Closing the account (AC-03).** The owner types the account name; `deletion_due_at` is set 30 days ahead, the
  owners get a mail, the Stripe subscription is cancelled at once, and the closure can be withdrawn until then. A
  daily worker run calls `delete_account` (SECURITY DEFINER, owned by `nela_owner`, refuses unless due) that deletes
  every row of the account – including the append-only statement and audit tables the app role can't touch – and
  users who belong to no other account; the job then removes the account's objects (`acc/<account>/`,
  `upload/<account>/`). A test checks that no table with `account_id` keeps a row.
- **Tenant data.** `POST /tenancies/{id}/anonymise` removes names, address and email of an ended tenancy. Finalised
  statements keep theirs, because the landlord must keep them for the retention period (to be confirmed with the
  lawyer and tax advisor, Sep 2027).
- **Roles:** checkout, portal, export, closure and anonymising are OWNER-only.

## Consequences

- Staging/production need the Stripe settings and the webhook endpoint (`docs/ops/billing.md`); the end-to-end run
  against Stripe's test mode happens there. The tests use a local stand-in for the Stripe API and events signed
  exactly as Stripe signs them.
- In a bucket with versioning, deleted objects keep old versions; the bucket needs a lifecycle rule that expires
  non-current versions (30 days) so a deletion is complete (`docs/ops/staging.md`).
- Spring Session rows of deleted users expire on their own (30 minutes); they refer to an account that no longer
  exists and grant nothing.
