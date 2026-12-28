package de.nela.identity

import de.nela.support.Accounts.Companion.PASSWORD
import de.nela.support.TestInfrastructure
import org.junit.jupiter.api.Test
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.CookieManager
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import kotlin.test.assertEquals

/**
 * The sign-in rate limit is keyed on the client address, which only a trusted proxy may set
 * (X-Forwarded-For from Caddy on the private network). A client's own `Forwarded` header must not
 * give it a fresh key per request (security review, Dec 2026). Not an [de.nela.support.ApiIntegrationTest],
 * so that the low limit here overrides the suite's.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["management.server.port=0"],
)
@ActiveProfiles("api", "test")
class ForwardedHeadersIT {
    @LocalServerPort
    var port: Int = 0

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun lowLimit(registry: DynamicPropertyRegistry) {
            TestInfrastructure.register(registry)
            registry.add("nela.identity.login-rate-limit") { "3" }
        }
    }

    @Test
    fun `a spoofed Forwarded header doesn't get round the sign-in rate limit`() {
        // Plain requests without the test client's own X-Forwarded-For: only the spoofed header varies.
        val cookies = CookieManager()
        val http = HttpClient.newBuilder().cookieHandler(cookies).build()
        val base = "http://localhost:$port/api/v1/auth"
        http.send(HttpRequest.newBuilder(URI.create("$base/session")).GET().build(), HttpResponse.BodyHandlers.discarding())
        val xsrf =
            cookies.cookieStore.cookies
                .first { it.name == "XSRF-TOKEN" }
                .value
        val email = "forwarded-${UUID.randomUUID().toString().take(8)}@example.org"

        fun attempt(i: Int): Int =
            http
                .send(
                    HttpRequest
                        .newBuilder(URI.create("$base/login"))
                        .header("Content-Type", "application/json")
                        .header("X-XSRF-TOKEN", xsrf)
                        .header("Forwarded", "for=192.0.2.$i")
                        .POST(HttpRequest.BodyPublishers.ofString("""{"email":"$email","password":"$PASSWORD"}"""))
                        .build(),
                    HttpResponse.BodyHandlers.discarding(),
                ).statusCode()
        repeat(3) { assertEquals(401, attempt(it + 1)) }
        assertEquals(429, attempt(99))
    }
}
