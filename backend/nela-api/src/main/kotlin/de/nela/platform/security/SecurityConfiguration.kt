package de.nela.platform.security

// Adapted from ERIKA de/erika/platform/security/SecurityConfiguration.kt (ADR 0002): keep behaviour in step when either side changes.

import de.nela.platform.runtime.RuntimeInstance
import jakarta.servlet.http.HttpServletResponse
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpMethod
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.security.config.annotation.web.builders.HttpSecurity
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity
import org.springframework.security.web.SecurityFilterChain
import tools.jackson.databind.json.JsonMapper

/**
 * HTTP security for the API. Stage 1 baseline: deny by default.
 *
 * Only the public health endpoint and the actuator (on the separate management port, which the
 * reverse proxy doesn't route) are open; every other request gets 401 as RFC 9457 problem
 * details. Stage 4 adds sign-in (server-side sessions, Argon2id, optional TOTP), CSRF tokens and
 * the OWNER/HELPER role checks, following ERIKA's SecurityConfiguration.
 */
@Configuration(proxyBeanMethods = false)
@Profile(RuntimeInstance.PROFILE_API)
@EnableWebSecurity
class SecurityConfiguration {
    @Bean
    fun securityFilterChain(
        http: HttpSecurity,
        json: JsonMapper,
    ): SecurityFilterChain {
        http
            .formLogin { it.disable() }
            .httpBasic { it.disable() }
            .logout { it.disable() }
            .requestCache { it.disable() }
            .anonymous { it.disable() }
            .authorizeHttpRequests {
                it
                    .requestMatchers(HttpMethod.GET, "/api/v1/health")
                    .permitAll()
                    .requestMatchers(HttpMethod.GET, "/actuator/health/**", "/actuator/health", "/actuator/info", "/actuator/prometheus")
                    .permitAll()
                    .requestMatchers("/error")
                    .permitAll()
                    // Needs a signed-in user. Nobody can sign in before Stage 4, so this answers 401;
                    // `authenticated()` (unlike `denyAll()`) asks for the user, which gives 401, not 403.
                    .requestMatchers("/api/v1/**")
                    .authenticated()
                    .anyRequest()
                    .denyAll()
            }.exceptionHandling {
                it
                    .authenticationEntryPoint { _, response, _ ->
                        problem(json, response, HttpStatus.UNAUTHORIZED, "UNAUTHORIZED", "Sign-in required.")
                    }.accessDeniedHandler { _, response, _ ->
                        problem(json, response, HttpStatus.FORBIDDEN, "FORBIDDEN", "This action is not allowed.")
                    }
            }
        return http.build()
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
