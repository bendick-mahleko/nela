package de.nela.platform.tenancy

// Adapted from ERIKA de/erika/platform/tenancy/TenantTransactionFilter.kt (ADR 0002): keep behaviour in step when either side changes.

import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Profile
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.ContentCachingResponseWrapper

/**
 * Each request of a signed-in user runs in one transaction with `SET LOCAL app.account_id = <account
 * from the session>`, so row-level security filters every account table. The account never comes
 * from the URL or the body.
 *
 * Runs after Spring Security (which restores the principal from the session). Responses with status
 * >= 400 roll the transaction back, also when an exception handler turned the exception into a
 * response. The body is buffered and written after the transaction has ended, so Spring Session
 * never saves the session inside it (see ERIKA's notes on connection starvation).
 */
@Component
@Profile(RuntimeInstance.PROFILE_API)
@Order(Ordered.LOWEST_PRECEDENCE - 100)
class TenantTransactionFilter(
    transactionManager: PlatformTransactionManager,
    private val tenant: TenantContext,
) : OncePerRequestFilter() {
    private val tx = TransactionTemplate(transactionManager)

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) {
        val principal = NelaPrincipal.currentOrNull()
        if (principal == null) {
            filterChain.doFilter(request, response)
            return
        }
        val buffered = ContentCachingResponseWrapper(response)
        try {
            tx.executeWithoutResult { status ->
                tenant.enterAccount(principal.accountId)
                filterChain.doFilter(request, buffered)
                if (buffered.status >= 400) status.setRollbackOnly()
            }
        } finally {
            buffered.copyBodyToResponse()
        }
    }
}
