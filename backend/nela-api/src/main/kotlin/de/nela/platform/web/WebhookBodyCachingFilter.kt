package de.nela.platform.web

import de.nela.platform.runtime.RuntimeInstance
import jakarta.servlet.FilterChain
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Profile
import org.springframework.stereotype.Component
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.filter.OncePerRequestFilter
import org.springframework.web.util.ContentCachingRequestWrapper
import org.springframework.web.util.WebUtils

/**
 * Keeps the raw body of webhook requests (mail provider, Stripe), so their signatures can be checked
 * after the JSON was parsed for the generated controller interface.
 */
@Component
@Profile(RuntimeInstance.PROFILE_API)
class WebhookBodyCachingFilter : OncePerRequestFilter() {
    override fun shouldNotFilter(request: HttpServletRequest): Boolean = !request.requestURI.startsWith("/api/v1/webhooks/")

    override fun doFilterInternal(
        request: HttpServletRequest,
        response: HttpServletResponse,
        filterChain: FilterChain,
    ) = filterChain.doFilter(ContentCachingRequestWrapper(request, 256 * 1024), response)

    companion object {
        /** The raw body of the current webhook request. */
        fun body(): ByteArray {
            val request = (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request
            return WebUtils.getNativeRequest(request, ContentCachingRequestWrapper::class.java)?.contentAsByteArray ?: ByteArray(0)
        }
    }
}
