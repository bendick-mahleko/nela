package de.nela.platform.security

// Adapted from ERIKA de/erika/platform/security/ErikaPrincipal.kt (ADR 0002): keep behaviour in step when either side changes.

import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.AuthenticatedPrincipal
import org.springframework.security.core.Authentication
import org.springframework.security.core.authority.SimpleGrantedAuthority
import org.springframework.security.core.context.SecurityContextHolder
import java.io.Serializable
import java.util.UUID

/**
 * Role of a user in a landlord account (Requirements §2): OWNER (account holder and payer) may do
 * everything; HELPER (spouse, family member, part-time manager) enters master data and costs and
 * creates statements, but has no billing, no member management and can't delete the account;
 * TAX_ADVISOR (the landlord's Steuerberater, Release 2) only reads statements and cost lists.
 */
enum class AccountRole { OWNER, HELPER, TAX_ADVISOR }

/**
 * A fully signed-in user (password and, if turned on, the second factor), bound to one account.
 * Stored in the server-side session; the account never comes from the request.
 */
data class NelaPrincipal(
    val userId: UUID,
    val accountId: UUID,
    val role: AccountRole,
) : AuthenticatedPrincipal,
    Serializable {
    /** Name used by Spring Security and Spring Session (`principal_name`): the user ID. */
    override fun getName(): String = userId.toString()

    fun toAuthentication(): Authentication =
        UsernamePasswordAuthenticationToken.authenticated(this, null, listOf(SimpleGrantedAuthority("ROLE_${role.name}")))

    companion object {
        private const val serialVersionUID = 1L

        /** The principal of the current request, or null when not fully signed in. */
        fun currentOrNull(): NelaPrincipal? = SecurityContextHolder.getContext().authentication?.principal as? NelaPrincipal

        fun current(): NelaPrincipal = checkNotNull(currentOrNull()) { "No signed-in user in this request" }
    }
}
