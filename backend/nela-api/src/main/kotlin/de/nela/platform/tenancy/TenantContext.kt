package de.nela.platform.tenancy

// Adapted from ERIKA de/erika/platform/tenancy/TenantContext.kt (ADR 0002): keep behaviour in step when either side changes.

import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

/**
 * Scopes the current database transaction to a landlord account for row-level security
 * (Software Design §5: every table carries account_id and is protected by RLS).
 * `set_config(..., true)` is `SET LOCAL`, so the setting ends with the transaction and never
 * leaks to the next user of the pooled connection.
 *
 * Must be called inside a transaction; outside one, `SET LOCAL` would have no effect, so this
 * fails fast instead. From Stage 4 a request filter calls it with the account from the session;
 * the account never comes from the URL or the body.
 */
@Component
class TenantContext(
    private val jdbc: JdbcClient,
) {
    fun enterAccount(accountId: UUID) = set(ACCOUNT, accountId)

    /** Lets the user see their own memberships before an account is chosen (sign-in only). */
    fun enterUser(userId: UUID) = set(USER, userId)

    /** Ends the user scope again inside the same transaction (NELA only: the session's account list). */
    fun leaveUser() = set(USER, "")

    private fun set(
        name: String,
        value: Any,
    ) {
        check(TransactionSynchronizationManager.isActualTransactionActive()) {
            "Tenant scope ($name) needs an active transaction"
        }
        jdbc
            .sql("SELECT set_config(:name, :value, true)")
            .param("name", name)
            .param("value", value.toString())
            .query(String::class.java)
            .single()
    }

    companion object {
        const val ACCOUNT = "app.account_id"
        const val USER = "app.user_id"
    }
}
