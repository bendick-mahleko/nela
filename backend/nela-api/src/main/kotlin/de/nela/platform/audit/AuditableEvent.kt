package de.nela.platform.audit

// Adapted from ERIKA de/erika/platform/audit/AuditableEvent.kt (ADR 0002): keep behaviour in step when either side changes.

import java.util.UUID

/**
 * A domain event that the `audit` module records in the account's hash-chained audit log
 * (Software Design §8). Published with Spring's ApplicationEventPublisher inside the transaction
 * that makes the change, so the change and its audit entry commit together.
 *
 * [details] must never contain tenant names, amounts, receipt content, passwords, tokens or secrets.
 */
interface AuditableEvent {
    val accountId: UUID

    /** The user who caused the event; null for system actions. */
    val actorId: UUID?

    /** Stable action name, e.g. `identity.login.succeeded`. */
    val action: String

    val details: Map<String, String> get() = emptyMap()
}
