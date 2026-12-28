package de.nela.billing

import com.sun.net.httpserver.HttpServer
import de.nela.support.ApiIntegrationTest
import de.nela.support.Houses
import de.nela.support.Houses.ok
import de.nela.support.TestClient
import org.junit.jupiter.api.Test
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Build plan Stage 8 exit gate (AC-02): finalising and the final PDFs are locked until a Stripe
 * payment succeeds; calculating stays free. Stripe is replaced by a local fake for the API calls and
 * by signed test events for the webhook, exactly as Stripe sends them (a run against Stripe's test
 * mode needs the staging keys, see docs/ops/billing.md).
 */
class BillingIT : ApiIntegrationTest() {
    private val http = HttpClient.newHttpClient()

    companion object {
        const val WEBHOOK_SECRET = "whsec_test_nela"
        val requests = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()

        private val stripe: HttpServer =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { exchange ->
                    val form =
                        exchange.requestBody
                            .readAllBytes()
                            .toString(Charsets.UTF_8)
                            .split('&')
                            .filter { it.contains('=') }
                            .associate {
                                URLDecoder.decode(it.substringBefore('='), Charsets.UTF_8) to
                                    URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
                            }
                    requests += exchange.requestURI.path to form
                    val body =
                        when (exchange.requestURI.path) {
                            "/v1/customers" -> """{"id":"cus_${UUID.randomUUID().toString().take(8)}"}"""
                            "/v1/checkout/sessions" -> """{"id":"cs_test_1","url":"https://checkout.stripe.test/c/pay/cs_test_1"}"""
                            "/v1/billing_portal/sessions" -> """{"id":"bps_1","url":"https://billing.stripe.test/p/session/1"}"""
                            else -> """{}"""
                        }.toByteArray()
                    exchange.responseHeaders.add("Content-Type", "application/json")
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                start()
            }

        @JvmStatic
        @DynamicPropertySource
        fun billing(registry: DynamicPropertyRegistry) {
            registry.add("nela.billing.enabled") { "true" }
            registry.add("nela.billing.price-model") { "PER_UNIT" }
            registry.add("nela.billing.price-per-unit") { "price_unit_19" }
            registry.add("nela.billing.stripe-secret-key") { "sk_test_nela" }
            registry.add("nela.billing.stripe-webhook-secret") { WEBHOOK_SECRET }
            registry.add("nela.billing.stripe-api-base") { "http://127.0.0.1:${stripe.address.port}" }
        }
    }

    private fun event(
        type: String,
        customer: String,
        accountId: UUID,
        status: String,
        periodEnd: Instant,
        created: Instant = Instant.now(),
    ): String {
        val id = "evt_${UUID.randomUUID().toString().replace("-", "").take(16)}"
        return """
            {"id":"$id","type":"$type","created":${created.epochSecond},"data":{"object":{
              "id":"sub_1","object":"subscription","customer":"$customer","status":"$status","cancel_at_period_end":false,
              "metadata":{"account_id":"$accountId"},
              "items":{"data":[{"id":"si_1","quantity":2,"current_period_end":${periodEnd.epochSecond},"price":{"id":"price_unit_19"}}]}
            }}}
            """.trimIndent()
    }

    private fun webhook(
        payload: String,
        signature: String = StripeSignature(WEBHOOK_SECRET).header(payload),
    ): HttpResponse<String> =
        http.send(
            HttpRequest
                .newBuilder(URI.create("$baseUrl/api/v1/webhooks/stripe"))
                .header("Content-Type", "application/json")
                .header("Stripe-Signature", signature)
                .header("X-Forwarded-For", TestClient.nextIp())
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )

    private fun TestClient.waitForLicence(licensed: Boolean) {
        repeat(150) {
            if (get("/api/v1/billing").tree.path("licensed").asBoolean() == licensed) return
            Thread.sleep(200)
        }
        error("licence did not become $licensed")
    }

    private fun accountId(client: TestClient): UUID =
        UUID.fromString(
            client
                .get("/api/v1/auth/session")
                .tree
                .path("account")
                .path("id")
                .asString(),
        )

    @Test
    fun `finalising is locked until the licence is paid, calculating stays free (AC-02)`() {
        val owner = accounts.owner("licence")
        val client = owner.client
        val house = Houses.create(client)
        Houses.sender(client)

        val state = client.get("/api/v1/billing").tree
        assertTrue(state.path("enabled").asBoolean())
        assertFalse(state.path("licensed").asBoolean())
        assertEquals("PER_UNIT", state.path("priceModel").asString())
        assertEquals(2, state.path("quantity").asInt())

        assertEquals(200, client.get("/api/v1/periods/${house.period}/calculation").status, "calculating is free")
        val locked = client.create("/api/v1/periods/${house.period}/finalise", emptyMap<String, Any>())
        assertEquals(402, locked.status, locked.toString())
        assertEquals("LICENCE_REQUIRED", locked.code)

        // Checkout: a customer for the account, then a subscription for 2 units, card and SEPA.
        val helper = accounts.helperOf(owner).client
        assertEquals(403, helper.create("/api/v1/billing/checkout", emptyMap<String, Any>()).status)
        requests.clear()
        val checkout = client.create("/api/v1/billing/checkout", emptyMap<String, Any>()).ok()
        assertEquals("https://checkout.stripe.test/c/pay/cs_test_1", checkout.path("url").asString())
        val session = requests.single { it.first == "/v1/checkout/sessions" }.second
        val customer = session.getValue("customer")
        assertEquals("subscription", session["mode"])
        assertEquals("price_unit_19", session["line_items[0][price]"])
        assertEquals("2", session["line_items[0][quantity]"])
        assertEquals(listOf("card", "sepa_debit"), listOf(session["payment_method_types[0]"], session["payment_method_types[1]"]))
        assertEquals(accountId(client).toString(), session["subscription_data[metadata][account_id]"])

        // An unsigned or wrongly signed event is refused.
        val nextYear = Instant.now().plus(365, ChronoUnit.DAYS)
        val paid = event("customer.subscription.created", customer, accountId(client), "active", nextYear)
        assertEquals(401, webhook(paid, "t=1,v1=00").statusCode())
        assertFalse(
            client
                .get("/api/v1/billing")
                .tree
                .path("licensed")
                .asBoolean(),
        )

        // The test payment succeeds: Stripe reports the active subscription.
        assertEquals(204, webhook(paid).statusCode())
        assertEquals(204, webhook(paid).statusCode(), "a repeated delivery is stored once")
        client.waitForLicence(true)
        val licensed = client.get("/api/v1/billing").tree
        assertEquals(nextYear.atZone(ZoneId.of("Europe/Berlin")).toLocalDate().toString(), licensed.path("licenceUntil").asString())
        assertEquals("active", licensed.path("status").asString())
        val version = Houses.finalised(client, house.period)
        assertTrue(version.path("documentsReady").asBoolean(), "the final PDFs exist once paid")

        // An older event arriving late doesn't undo the newer state; a cancellation ends the licence.
        val stale =
            event(
                "customer.subscription.updated",
                customer,
                accountId(client),
                "incomplete",
                nextYear,
                created = Instant.now().minus(1, ChronoUnit.HOURS),
            )
        assertEquals(204, webhook(stale).statusCode())
        Thread.sleep(1500)
        assertTrue(
            client
                .get("/api/v1/billing")
                .tree
                .path("licensed")
                .asBoolean(),
        )
        assertEquals(204, webhook(event("customer.subscription.deleted", customer, accountId(client), "canceled", nextYear)).statusCode())
        client.waitForLicence(false)

        // The portal is the customer's own.
        requests.clear()
        assertEquals(
            "https://billing.stripe.test/p/session/1",
            client
                .post("/api/v1/billing/portal")
                .ok()
                .path("url")
                .asString(),
        )
        assertEquals(customer, requests.single { it.first == "/v1/billing_portal/sessions" }.second["customer"])
    }

    @Test
    fun `a subscription whose payment failed doesn't count as a licence`() {
        val client = accounts.owner("pastdue").client
        requests.clear()
        client.create("/api/v1/billing/checkout", emptyMap<String, Any>()).ok()
        val customer = requests.single { it.first == "/v1/checkout/sessions" }.second.getValue("customer")
        val nextYear = Instant.now().plus(Duration.ofDays(365))
        val start = Instant.now().minusSeconds(60)
        assertEquals(
            204,
            webhook(event("customer.subscription.updated", customer, accountId(client), "active", nextYear, start)).statusCode(),
        )
        client.waitForLicence(true)
        listOf("past_due", "unpaid", "incomplete_expired").forEachIndexed { i, status ->
            val later = start.plusSeconds(i + 1L)
            assertEquals(
                204,
                webhook(event("customer.subscription.updated", customer, accountId(client), status, nextYear, later)).statusCode(),
            )
            client.waitForLicence(false)
            assertEquals(
                204,
                webhook(
                    event("customer.subscription.updated", customer, accountId(client), "active", nextYear, later.plusMillis(500)),
                ).statusCode(),
            )
            client.waitForLicence(true)
        }
    }

    @Test
    fun `an expired licence locks finalising again`() {
        val client = accounts.owner("expired").client
        val house = Houses.create(client)
        Houses.sender(client)
        requests.clear()
        client.create("/api/v1/billing/checkout", emptyMap<String, Any>()).ok()
        val customer = requests.single { it.first == "/v1/checkout/sessions" }.second.getValue("customer")
        val lastYear =
            LocalDate
                .now()
                .minusDays(2)
                .atStartOfDay(ZoneId.of("Europe/Berlin"))
                .toInstant()
        assertEquals(204, webhook(event("customer.subscription.updated", customer, accountId(client), "active", lastYear)).statusCode())
        var tries = 0
        while (client
                .get("/api/v1/billing")
                .tree
                .path("licenceUntil")
                .asString()
                .isEmpty() && tries++ < 100
        ) {
            Thread.sleep(200)
        }
        assertEquals(
            lastYear.atZone(ZoneId.of("Europe/Berlin")).toLocalDate().toString(),
            client
                .get("/api/v1/billing")
                .tree
                .path("licenceUntil")
                .asString(),
        )
        assertFalse(
            client
                .get("/api/v1/billing")
                .tree
                .path("licensed")
                .asBoolean(),
        )
        assertEquals("LICENCE_REQUIRED", client.create("/api/v1/periods/${house.period}/finalise", emptyMap<String, Any>()).code)
    }
}
