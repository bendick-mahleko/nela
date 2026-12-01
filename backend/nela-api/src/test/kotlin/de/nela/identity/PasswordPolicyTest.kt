package de.nela.identity

import com.sun.net.httpserver.HttpServer
import de.nela.platform.web.NelaException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** ASVS 2.1.7 (Stage 10): new passwords against known breaches, k-anonymity, fail open. */
class PasswordPolicyTest {
    private val requests = CopyOnWriteArrayList<String>()
    private val breached = "Sommer2027!Sommer"
    private val server: HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/range/") { exchange ->
                requests += exchange.requestURI.path + "|" + exchange.requestHeaders.getFirst("Add-Padding")
                val sha1 = HexFormat.of().withUpperCase().formatHex(MessageDigest.getInstance("SHA-1").digest(breached.toByteArray()))
                // The real API answers with suffixes of the prefix's range, plus zero-count padding lines.
                val body = "0018A45C4D1DEF81644B54AB7F969B88D65:0\r\n${sha1.drop(5)}:42\r\nFFFFF00000000000000000000000000000A:0\r\n"
                exchange.sendResponseHeaders(200, body.length.toLong())
                exchange.responseBody.use { it.write(body.toByteArray()) }
            }
            start()
        }

    @AfterEach
    fun stop() = server.stop(0)

    private fun policy(api: String = "http://127.0.0.1:${server.address.port}") =
        PasswordPolicy(PasswordProperties(breachCheck = true, breachApi = api))

    @Test
    fun `a breached password is refused, and only the first five hash characters leave NELA`() {
        val e = assertFailsWith<NelaException> { policy().check(breached, "erika@example.org") }
        assertEquals("PASSWORD_BREACHED", e.code)
        val (path, padding) = requests.single().split('|')
        assertEquals(5, path.removePrefix("/range/").length, path)
        assertEquals("true", padding)
    }

    @Test
    fun `an unknown password passes, and an unreachable service doesn't block sign-up`() {
        policy().check("eine-lange-sichere-passphrase-nur-hier", "erika@example.org")
        assertFalse(policy("http://127.0.0.1:1").breached(breached))
        assertTrue(policy().breached(breached))
    }

    @Test
    fun `the other rules still apply`() {
        assertEquals("WEAK_PASSWORD", assertFailsWith<NelaException> { policy().check("zu-kurz", "a@b.de") }.code)
        assertEquals("WEAK_PASSWORD", assertFailsWith<NelaException> { policy().check("erika@example.org-123", "erika@example.org") }.code)
        assertEquals(
            "WEAK_PASSWORD",
            assertFailsWith<NelaException> { policy().check("haus-lindenstrasse-2027", "a@b.de", "Lindenstrasse") }.code,
        )
    }
}
