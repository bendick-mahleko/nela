package de.nela.platform.security

// Adapted from ERIKA de/erika/platform/security/SecurityConfiguration.kt (ADR 0002): keep behaviour in step when either side changes.

import de.nela.platform.runtime.RuntimeInstance
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.authorization.AuthorityAuthorizationManager
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.web.SecurityFilterChain
import org.springframework.security.web.access.intercept.RequestAuthorizationContext
import org.springframework.security.web.context.HttpSessionSecurityContextRepository
import org.springframework.security.web.context.SecurityContextRepository
import org.springframework.security.web.csrf.CookieCsrfTokenRepository
import org.springframework.security.web.csrf.CsrfException
import org.springframework.security.web.csrf.CsrfFilter
import tools.jackson.databind.json.JsonMapper

/**
 * HTTP security for the API (Software Design §8):
 * - server-side sessions (Spring Session JDBC); the SecurityContext lives in the session,
 * - CSRF tokens for every state-changing request (cookie `XSRF-TOKEN`, header `X-XSRF-TOKEN`),
 * - everything needs a fully signed-in user except health, the sign-in flow, invitation previews and
 *   the mail provider's and Stripe's webhooks (signed instead, no CSRF token),
 * - OWNER-only: account changes, members and invitations, deleting properties, the letter sender
 *   and bank details, finalising, correcting and sending statements, the licence, export, closing the
 *   account and anonymising tenancies; HELPER may do the rest (Requirements §2),
 * - TAX_ADVISOR (Release 2, ADR 0017) only reads properties, periods, costs with their receipts and the
 *   finalised statements with their documents, and may use 2FA and support; no tenancy details, no
 *   billing, no changes,
 * - errors as RFC 9457 problem details with a stable code.
 */
@Configuration(proxyBeanMethods = false)
@Profile(RuntimeInstance.PROFILE_API)
@EnableWebSecurity
class SecurityConfiguration {
    @Bean
    fun securityContextRepository(): SecurityContextRepository = HttpSessionSecurityContextRepository()

    @Bean
    fun securityFilterChain(
        http: HttpSecurity,
        contextRepository: SecurityContextRepository,
        json: JsonMapper,
        @Value("\${nela.identity.secure-cookies:true}") secureCookies: Boolean,
        @Value("\${nela.management.metrics-token:}") metricsToken: String,
    ): SecurityFilterChain {
        val anyRole = AuthorityAuthorizationManager.hasAnyRole<RequestAuthorizationContext>("OWNER", "HELPER")
        val owner = AuthorityAuthorizationManager.hasRole<RequestAuthorizationContext>("OWNER")
        val readers = AuthorityAuthorizationManager.hasAnyRole<RequestAuthorizationContext>("OWNER", "HELPER", "TAX_ADVISOR")
        http
            .csrf {
                it.spa()
                it.ignoringRequestMatchers("/api/v1/webhooks/**", "/api/v1/internal/**")
                // The web app reads the token cookie, so it can't be HttpOnly; SameSite=Strict and Secure.
                it.csrfTokenRepository(
                    CookieCsrfTokenRepository.withHttpOnlyFalse().apply {
                        setCookieCustomizer { cookie -> cookie.sameSite("Strict").secure(secureCookies) }
                    },
                )
            }.addFilterBefore(CsrfHeaderOnlyFilter(), CsrfFilter::class.java)
            .securityContext { it.securityContextRepository(contextRepository) }
            .sessionManagement { it.sessionFixation { fixation -> fixation.changeSessionId() } }
            .formLogin { it.disable() }
            .httpBasic { it.disable() }
            .logout { it.disable() }
            .requestCache { it.disable() }
            .anonymous { it.disable() }
            .authorizeHttpRequests {
                it
                    .requestMatchers(HttpMethod.GET, "/api/v1/health")
                    .permitAll()
                    .requestMatchers("/api/v1/auth/**", "/error")
                    .permitAll()
                    .requestMatchers(HttpMethod.GET, "/api/v1/invitations/*")
                    .permitAll()
                    .requestMatchers(HttpMethod.POST, "/api/v1/webhooks/mail", "/api/v1/webhooks/stripe")
                    .permitAll()
                    // ERIKA's calls: mutual TLS on the internal port plus the link token (ADR 0012).
                    .requestMatchers("/api/v1/internal/**")
                    .permitAll()
                    // Actuator runs on the separate management port, which the reverse proxy doesn't route. Health
                    // stays open (deploy checks); the metrics need Prometheus's bearer token.
                    .requestMatchers(HttpMethod.GET, "/actuator/health/**", "/actuator/health", "/actuator/info")
                    .permitAll()
                    .requestMatchers(MetricsToken(metricsToken))
                    .permitAll()
                    .requestMatchers(HttpMethod.PATCH, "/api/v1/account")
                    .access(owner)
                    .requestMatchers("/api/v1/account/members/**", "/api/v1/account/invitations/**")
                    .access(owner)
                    .requestMatchers(HttpMethod.DELETE, "/api/v1/properties/*")
                    .access(owner)
                    .requestMatchers(HttpMethod.PUT, "/api/v1/statement-settings", "/api/v1/tenant-statements/*/objection")
                    .access(owner)
                    .requestMatchers(
                        HttpMethod.POST,
                        "/api/v1/periods/*/finalise",
                        "/api/v1/periods/*/reopen",
                        "/api/v1/statements/*/deliveries",
                    ).access(owner)
                    .requestMatchers("/api/v1/account/closure", "/api/v1/exports", "/api/v1/exports/**")
                    .access(owner)
                    .requestMatchers(HttpMethod.POST, "/api/v1/erika-link/authorize")
                    .access(owner)
                    .requestMatchers(HttpMethod.PUT, "/api/v1/erika-link")
                    .access(owner)
                    .requestMatchers(HttpMethod.DELETE, "/api/v1/erika-link")
                    .access(owner)
                    .requestMatchers(
                        HttpMethod.POST,
                        "/api/v1/billing/checkout",
                        "/api/v1/billing/portal",
                        "/api/v1/billing/beta-code",
                        "/api/v1/tenancies/*/anonymise",
                    ).access(owner)
                    // The tax advisor's read-only view; every other path below needs OWNER or HELPER.
                    .requestMatchers(HttpMethod.GET, *TAX_ADVISOR_READS)
                    .access(readers)
                    .requestMatchers("/api/v1/me/**")
                    .access(readers)
                    // Joining another account by invitation is the user's own step, not a change to the current
                    // account: a tax advisor accepts a second landlord's invitation too (security review 2026-12).
                    .requestMatchers(HttpMethod.POST, "/api/v1/invitations/*/accept")
                    .access(readers)
                    .requestMatchers(HttpMethod.POST, "/api/v1/support")
                    .access(readers)
                    .requestMatchers("/api/v1/**")
                    .access(anyRole)
                    .anyRequest()
                    .denyAll()
            }.exceptionHandling {
                it
                    .authenticationEntryPoint { _, response, _ ->
                        problem(json, response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Sign-in required.")
                    }.accessDeniedHandler { _, response, ex ->
                        if (ex is CsrfException) {
                            problem(json, response, HttpStatus.FORBIDDEN, "CSRF_TOKEN_INVALID", "Missing or invalid CSRF token.")
                        } else {
                            problem(json, response, HttpStatus.FORBIDDEN, "FORBIDDEN", "Your role does not allow this action.")
                        }
                    }
            }
        return http.build()
    }

    companion object {
        /** GET paths the tax advisor may read: no tenancies, meters, billing, members, exports or ERIKA link. */
        val TAX_ADVISOR_READS =
            arrayOf(
                "/api/v1/account",
                "/api/v1/rule-sets",
                "/api/v1/properties",
                "/api/v1/properties/*",
                "/api/v1/properties/*/units",
                "/api/v1/properties/*/periods",
                "/api/v1/periods/*",
                "/api/v1/periods/*/costs",
                "/api/v1/periods/*/cost-categories",
                "/api/v1/periods/*/statements",
                "/api/v1/costs/*",
                "/api/v1/receipts/*",
                "/api/v1/receipts/*/file",
                "/api/v1/statements/*",
                "/api/v1/statements/*/documents/*",
                "/api/v1/statements/*/tenants/*/receipts",
            )
    }

    private fun problem(
        json: JsonMapper,
        response: HttpServletResponse,
        status: HttpStatus,
        code: String,
        detail: String,
    ) {
        response.status = status.value()
        response.contentType = MediaType.APPLICATION_PROBLEM_JSON_VALUE
        json.writeValue(
            response.outputStream,
            mapOf("type" to "about:blank", "title" to status.reasonPhrase, "status" to status.value(), "detail" to detail, "code" to code),
        )
    }
}

/**
 * The CSRF token counts only in the `X-XSRF-TOKEN` header, never as a `_csrf` form field (NELA addition,
 * security review 2026-12). A page on a sibling subdomain (staging) can set an `XSRF-TOKEN` cookie for the
 * whole site and send a plain form with that token; a custom header, however, needs a CORS preflight,
 * which the API never grants.
 */
internal class CsrfHeaderOnlyFilter : org.springframework.web.filter.OncePerRequestFilter() {
    override fun doFilterInternal(
        request: jakarta.servlet.http.HttpServletRequest,
        response: HttpServletResponse,
        chain: jakarta.servlet.FilterChain,
    ) {
        chain.doFilter(
            object : jakarta.servlet.http.HttpServletRequestWrapper(request) {
                override fun getParameter(name: String): String? = if (name == PARAMETER) null else super.getParameter(name)

                override fun getParameterValues(name: String): Array<String>? =
                    if (name == PARAMETER) null else super.getParameterValues(name)

                override fun getParameterMap(): Map<String, Array<String>> = super.getParameterMap().filterKeys { it != PARAMETER }

                override fun getParameterNames(): java.util.Enumeration<String> =
                    java.util.Collections.enumeration(super.getParameterMap().keys.filter { it != PARAMETER })
            },
            response,
        )
    }

    private companion object {
        const val PARAMETER = "_csrf"
    }
}

/** `GET /actuator/prometheus` with `Authorization: Bearer <nela.management.metrics-token>` (NELA addition). */
internal class MetricsToken(
    token: String,
) : org.springframework.security.web.util.matcher.RequestMatcher {
    private val expected = token.trim().takeIf { it.isNotEmpty() }?.let { "Bearer $it".toByteArray() }

    override fun matches(request: jakarta.servlet.http.HttpServletRequest): Boolean {
        if (expected == null || request.method != "GET" || request.requestURI != "/actuator/prometheus") return false
        val given = request.getHeader("Authorization")?.toByteArray() ?: return false
        return java.security.MessageDigest.isEqual(expected, given)
    }
}
