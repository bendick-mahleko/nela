package de.nela.costs

import de.nela.support.ApiIntegrationTest
import de.nela.support.Houses
import de.nela.support.Houses.ok
import de.nela.support.TestClient
import de.nela.support.items
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.BasicConstraints
import org.bouncycastle.asn1.x509.Extension
import org.bouncycastle.asn1.x509.GeneralName
import org.bouncycastle.asn1.x509.GeneralNames
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.core.env.Environment
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.json.JsonMapper
import java.math.BigInteger
import java.net.ServerSocket
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.cert.X509Certificate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.Base64
import java.util.Date
import java.util.UUID
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Build plan Stage 9 exit gate: a linked user sends an ERIKA invoice and sees it as a draft cost in
 * NELA; an unlinked user can't. A push without a link, with a revoked token or with a wrong
 * certificate is rejected, and NELA holds no ERIKA credentials. ERIKA is played by an HTTP client with
 * ERIKA's client certificate on NELA's internal port (real mutual TLS).
 */
class ErikaLinkIT : ApiIntegrationTest() {
    @Autowired
    lateinit var environment: Environment

    private val json = JsonMapper.builder().build()

    companion object {
        const val REDIRECT = "https://erika.test/integrationen/nela/rueckkehr"
        private val dir: Path = Files.createTempDirectory("erika-link-tls")
        private val internalPort = ServerSocket(0).use { it.localPort }

        private fun keys(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(256) }.generateKeyPair()

        private fun cert(
            subject: String,
            keys: KeyPair,
            issuer: String,
            issuerKeys: KeyPair,
            ca: Boolean,
            localhost: Boolean = false,
        ): X509Certificate {
            val now = Instant.now()
            val builder =
                JcaX509v3CertificateBuilder(
                    X500Name(issuer),
                    BigInteger.valueOf(now.toEpochMilli()),
                    Date.from(now.minus(1, ChronoUnit.DAYS)),
                    Date.from(now.plus(30, ChronoUnit.DAYS)),
                    X500Name(subject),
                    keys.public,
                ).addExtension(Extension.basicConstraints, true, BasicConstraints(ca))
            if (localhost) {
                builder.addExtension(
                    Extension.subjectAlternativeName,
                    false,
                    GeneralNames(arrayOf(GeneralName(GeneralName.dNSName, "localhost"), GeneralName(GeneralName.iPAddress, "127.0.0.1"))),
                )
            }
            return JcaX509CertificateConverter().getCertificate(
                builder.build(JcaContentSignerBuilder("SHA256withECDSA").build(issuerKeys.private)),
            )
        }

        private fun pem(
            type: String,
            der: ByteArray,
        ) = "-----BEGIN $type-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END $type-----\n"

        // ERIKA's CA and client certificate; a rogue client from another CA; NELA's own server certificate.
        private val erikaCaKeys = keys()
        private val erikaCa = cert("CN=ERIKA Link CA", erikaCaKeys, "CN=ERIKA Link CA", erikaCaKeys, ca = true)
        private val erikaKeys = keys()
        val erikaClient = erikaKeys to cert("CN=erika-api", erikaKeys, "CN=ERIKA Link CA", erikaCaKeys, ca = false)
        private val rogueCaKeys = keys()
        private val rogueKeys = keys()
        val rogueClient = rogueKeys to cert("CN=erika-api", rogueKeys, "CN=Rogue CA", rogueCaKeys, ca = false)
        private val otherServiceKeys = keys()

        /** Another of ERIKA's services with a certificate from the same CA (not the API). */
        val otherService = otherServiceKeys to cert("CN=erika-billing", otherServiceKeys, "CN=ERIKA Link CA", erikaCaKeys, ca = false)
        private val nelaKeys = keys()
        val nelaServer = cert("CN=nela-api", nelaKeys, "CN=nela-api", nelaKeys, ca = false, localhost = true)

        @JvmStatic
        @DynamicPropertySource
        fun erika(registry: DynamicPropertyRegistry) {
            val certFile = dir.resolve("nela.crt").also { Files.writeString(it, pem("CERTIFICATE", nelaServer.encoded)) }
            val keyFile = dir.resolve("nela.key").also { Files.writeString(it, pem("PRIVATE KEY", nelaKeys.private.encoded)) }
            val caFile = dir.resolve("erika-ca.crt").also { Files.writeString(it, pem("CERTIFICATE", erikaCa.encoded)) }
            registry.add("nela.erika.enabled") { "true" }
            registry.add("nela.erika.redirect-uris") { REDIRECT }
            registry.add("nela.internal.port") { internalPort.toString() }
            registry.add("nela.internal.certificate") { certFile.toString() }
            registry.add("nela.internal.private-key") { keyFile.toString() }
            registry.add("nela.internal.client-ca") { caFile.toString() }
            registry.add("nela.internal.client-name") { "erika-api" }
        }

        /** ERIKA's HTTP client: its client certificate (or none), trusting NELA's server certificate. */
        fun erikaHttp(client: Pair<KeyPair, X509Certificate>?): HttpClient {
            val trust = KeyStore.getInstance("PKCS12").apply { load(null) }.apply { setCertificateEntry("nela", nelaServer) }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(trust) }
            val kmf =
                client?.let { (keys, cert) ->
                    val password = "test-only".toCharArray()
                    val store =
                        KeyStore
                            .getInstance(
                                "PKCS12",
                            ).apply { load(null) }
                            .apply { setKeyEntry("erika", keys.private, password, arrayOf(cert)) }
                    KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(store, password) }
                }
            val ssl = SSLContext.getInstance("TLS").apply { init(kmf?.keyManagers, tmf.trustManagers, null) }
            return HttpClient.newBuilder().sslContext(ssl).build()
        }
    }

    private val erika = erikaHttp(erikaClient)
    private val internal get() = "https://localhost:$internalPort/api/v1/internal/erika"

    private fun internalCall(
        http: HttpClient,
        method: String,
        path: String,
        body: Any?,
        vararg headers: Pair<String, String>,
    ): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI.create("$internal$path")).header("Content-Type", "application/json")
        headers.forEach { (k, v) -> builder.header(k, v) }
        val publisher =
            body?.let { HttpRequest.BodyPublishers.ofString(json.writeValueAsString(it)) } ?: HttpRequest.BodyPublishers.noBody()
        return http.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun code(redirect: String): Pair<String, String> {
        val query =
            URI.create(redirect).rawQuery.split('&').associate {
                it.substringBefore('=') to
                    URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
            }
        return query.getValue("code") to query.getValue("state")
    }

    /** The landlord consents in NELA; ERIKA exchanges the code for the token. */
    private fun link(
        client: TestClient,
        property: String,
    ): String {
        val redirect =
            client
                .post(
                    "/api/v1/erika-link/authorize",
                    mapOf(
                        "redirectUri" to REDIRECT,
                        "state" to "s-123",
                        "defaultPropertyId" to property,
                    ),
                ).ok()
                .path("url")
                .asString()
        val (code, state) = code(redirect)
        assertEquals("s-123", state)
        val exchanged = internalCall(erika, "POST", "/token", mapOf("code" to code, "redirectUri" to REDIRECT))
        assertEquals(200, exchanged.statusCode(), exchanged.body())
        val token = json.readTree(exchanged.body())
        assertEquals("Lindenstraße 5, 04109 Leipzig", token.path("label").asString())
        return token.path("accessToken").asString()
    }

    private val pdf = "%PDF-1.4\n1 0 obj << /Type /Catalog >> endobj\ntrailer << /Root 1 0 R >>\n%%EOF\n".toByteArray()

    private fun push(
        token: String?,
        supplier: String = "Stadtwerke Leipzig GmbH",
        key: String = UUID.randomUUID().toString(),
        http: HttpClient = erika,
    ): HttpResponse<String> =
        internalCall(
            http,
            "POST",
            "/costs",
            mapOf(
                "fileName" to "RE-2027-0815.pdf",
                "contentType" to "application/pdf",
                "contentBase64" to Base64.getEncoder().encodeToString(pdf),
                "invoice" to
                    mapOf(
                        "supplier" to supplier,
                        "invoiceNumber" to "RE-2027-0815",
                        "issueDate" to "2027-12-15",
                        "grossAmount" to "1070.00",
                        "periodFrom" to "2027-01-01",
                        "periodTo" to "2027-12-31",
                    ),
            ),
            *listOfNotNull(token?.let { "Authorization" to "Bearer $it" }, "Idempotency-Key" to key).toTypedArray(),
        )

    @Test
    fun `a linked user's ERIKA invoice arrives as a draft cost with its receipt`() {
        val owner = accounts.owner("erika")
        val client = owner.client
        val house = Houses.create(client)
        val token = link(client, house.property)

        val linked = client.get("/api/v1/erika-link").ok()
        assertTrue(linked.path("linked").asBoolean())
        assertEquals(house.property, linked.path("defaultPropertyId").asString())

        val key = "erika-invoice-4711"
        val pushed = push(token, key = key)
        assertEquals(201, pushed.statusCode(), pushed.body())
        val result = json.readTree(pushed.body())
        assertEquals(house.period, result.path("periodId").asString())
        assertEquals(house.property, result.path("propertyId").asString())
        val again = push(token, key = key)
        assertEquals(
            result.path("costId").asString(),
            json.readTree(again.body()).path("costId").asString(),
            "the same invoice twice is one cost",
        )

        // The draft cost: amounts and supplier from ERIKA, category suggested, no key until the landlord chooses one.
        val cost = client.get("/api/v1/costs/${result.path("costId").asString()}").ok()
        assertEquals("ERIKA", cost.path("source").asString())
        assertEquals("1070.00", cost.path("amount").asString())
        assertEquals("Stadtwerke Leipzig GmbH", cost.path("supplier").asString())
        assertEquals("Stadtwerke Leipzig GmbH RE-2027-0815", cost.path("description").asString())
        assertTrue(cost.path("key").isMissingNode, "no key: the landlord reviews the draft")
        val blockers =
            client
                .get("/api/v1/periods/${house.period}/calculation")
                .ok()
                .path("warnings")
                .items()
        assertTrue(
            blockers.any {
                it.path("code").asString() == "COST_WITHOUT_KEY" &&
                    it.path("targetId").asString() == result.path("costId").asString()
            },
        )

        // The file went through the same scan and checks as an upload.
        val receiptId = result.path("receiptId").asString()
        var state = ""
        repeat(150) {
            state =
                client
                    .get("/api/v1/receipts/$receiptId")
                    .tree
                    .path("state")
                    .asString()
            if (state == "READY") return@repeat
            Thread.sleep(200)
        }
        assertEquals(
            "READY",
            client
                .get("/api/v1/receipts/$receiptId")
                .tree
                .path("state")
                .asString(),
        )

        // The supplier now appears in the link settings and can be sent to another property.
        val second = Houses.create(client, from = "2027-01-01", to = "2027-12-31")
        val settings = client.get("/api/v1/erika-link")
        assertEquals(
            listOf("Stadtwerke Leipzig GmbH"),
            settings.tree
                .path("suppliers")
                .items()
                .map { it.path("supplier").asString() },
        )
        val saved =
            client.send(
                "PUT",
                "/api/v1/erika-link",
                mapOf(
                    "defaultPropertyId" to house.property,
                    "suppliers" to listOf(mapOf("supplier" to "Stadtwerke Leipzig GmbH", "propertyId" to second.property)),
                ),
                "If-Match" to settings.header("ETag")!!,
            )
        assertEquals(200, saved.status, saved.toString())
        val routed = json.readTree(push(token).body())
        assertEquals(second.property, routed.path("propertyId").asString())
        assertEquals(second.period, routed.path("periodId").asString())
    }

    @Test
    fun `pushes without a link, with a revoked token or a wrong certificate are rejected`() {
        val owner = accounts.owner("erika-reject")
        val client = owner.client
        val house = Houses.create(client)

        // No link at all.
        assertTrue(push(null).statusCode() in setOf(400, 401), "a push without the Authorization header is refused")
        assertEquals(401, push("not-a-token").statusCode())

        // Codes: only registered return addresses, once, with the same address.
        val bad =
            client.post(
                "/api/v1/erika-link/authorize",
                mapOf(
                    "redirectUri" to "https://evil.test/cb",
                    "state" to "x",
                    "defaultPropertyId" to house.property,
                ),
            )
        assertEquals("REDIRECT_URI_NOT_ALLOWED", bad.code)
        val redirect =
            client
                .post(
                    "/api/v1/erika-link/authorize",
                    mapOf(
                        "redirectUri" to REDIRECT,
                        "state" to "x",
                        "defaultPropertyId" to house.property,
                    ),
                ).ok()
                .path("url")
                .asString()
        val (code, _) = code(redirect)
        assertEquals(
            400,
            internalCall(erika, "POST", "/token", mapOf("code" to code, "redirectUri" to "https://erika.test/other")).statusCode(),
        )
        assertEquals(200, internalCall(erika, "POST", "/token", mapOf("code" to code, "redirectUri" to REDIRECT)).statusCode())
        assertEquals(
            400,
            internalCall(erika, "POST", "/token", mapOf("code" to code, "redirectUri" to REDIRECT)).statusCode(),
            "a code works once",
        )

        // Revoked in NELA: the token stops working at once.
        val token = link(client, house.property)
        assertEquals(201, push(token).statusCode())
        assertEquals(204, client.delete("/api/v1/erika-link").status)
        assertEquals(401, push(token).statusCode())
        assertTrue(
            !client
                .get("/api/v1/erika-link")
                .tree
                .path("linked")
                .asBoolean(),
        )

        // Revoked from ERIKA's side.
        val token2 = link(client, house.property)
        assertEquals(204, internalCall(erika, "DELETE", "/link", null, "Authorization" to "Bearer $token2").statusCode())
        assertEquals(401, push(token2).statusCode())

        // Wrong or missing client certificate: no TLS connection at all.
        val token3 = link(client, house.property)
        assertFailsWith<java.io.IOException> { push(token3, http = erikaHttp(rogueClient)) }
        assertFailsWith<java.io.IOException> { push(token3, http = erikaHttp(null)) }
        // A certificate from ERIKA's CA, but for another of its services: refused by name.
        assertEquals(403, push(token3, http = erikaHttp(otherService)).statusCode())
        assertEquals(201, push(token3).statusCode())

        // The internal endpoints don't exist on the public port, and the public API doesn't exist on the internal one.
        val public = TestClient(baseUrl).post("/api/v1/internal/erika/token", mapOf("code" to "x", "redirectUri" to REDIRECT))
        assertEquals(404, public.status)
        // Nor with an encoded path or a proxy header that changes the request URI (security review, Dec 2026).
        val plain = HttpClient.newHttpClient()
        listOf(
            "/api/v1/%69nternal/erika/token" to null,
            "/api/v1/internal/erika/token" to ("X-Forwarded-Prefix" to "/x"),
        ).forEach { (path, header) ->
            val request =
                HttpRequest
                    .newBuilder(URI.create("$baseUrl$path"))
                    .header("Content-Type", "application/json")
                    .apply { header?.let { (k, v) -> header(k, v) } }
                    .POST(HttpRequest.BodyPublishers.ofString("""{"code":"$code","redirectUri":"$REDIRECT"}"""))
                    .build()
            assertEquals(404, plain.send(request, HttpResponse.BodyHandlers.ofString()).statusCode(), path)
        }
        val other =
            erika.send(
                HttpRequest.newBuilder(URI.create("https://localhost:$internalPort/api/v1/health")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        assertEquals(404, other.statusCode())

        // Helpers can't link or unlink.
        val helper = accounts.helperOf(owner).client
        assertEquals(
            403,
            helper
                .post(
                    "/api/v1/erika-link/authorize",
                    mapOf(
                        "redirectUri" to REDIRECT,
                        "state" to "x",
                        "defaultPropertyId" to house.property,
                    ),
                ).status,
        )
        assertEquals(403, helper.delete("/api/v1/erika-link").status)
    }

    @Test
    fun `a token only reaches its own account, and NELA holds no ERIKA credentials`() {
        val a = accounts.owner("erika-a").client
        val houseA = Houses.create(a)
        val tokenA = link(a, houseA.property)
        val b = accounts.owner("erika-b").client
        Houses.create(b)
        val pushed = json.readTree(push(tokenA).body())
        assertEquals(404, b.get("/api/v1/costs/${pushed.path("costId").asString()}").status)
        assertTrue(
            !b
                .get("/api/v1/erika-link")
                .tree
                .path("linked")
                .asBoolean(),
        )

        // NELA's configuration has its own certificate, key and ERIKA's public CA certificate – no ERIKA secret.
        val erikaKeys =
            listOf(
                "nela.erika.enabled",
                "nela.erika.redirect-uris",
                "nela.internal.port",
                "nela.internal.certificate",
                "nela.internal.private-key",
                "nela.internal.client-ca",
            )
        erikaKeys.forEach { assertTrue(environment.containsProperty(it), it) }
        assertTrue(Files.readString(Path.of(environment.getProperty("nela.internal.client-ca")!!)).contains("BEGIN CERTIFICATE"))
        assertTrue(!Files.readString(Path.of(environment.getProperty("nela.internal.client-ca")!!)).contains("PRIVATE KEY"))
        val stored =
            tx.execute {
                jdbc
                    .sql(
                        "SELECT count(*) FROM information_schema.columns WHERE table_schema = 'nela' AND table_name LIKE 'erika%' AND column_name LIKE '%secret%'",
                    ).query(Int::class.java)
                    .single()
            }
        assertEquals(0, stored)
    }
}
