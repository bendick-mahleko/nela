package de.nela.statements

import de.nela.periods.PeriodFinalisation
import de.nela.platform.tenancy.TenantContext
import de.nela.support.ApiIntegrationTest
import de.nela.support.Mailbox
import de.nela.support.Response
import de.nela.support.TestClient
import de.nela.support.TestInfrastructure
import de.nela.support.items
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.LocalDate
import java.time.ZoneId
import java.util.HexFormat
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Build plan Stage 7 exit gate: a finalised statement can't be changed (the app role can't even
 * update the rows), recalculates to the same result (N5), renders as PDFs, the landlord summary adds
 * up (OD-05), a correction is version 2 with version 1 kept (NF-06), and the delivery date and
 * channel are stored per tenant (OD-04), including the mail provider's delivery report.
 */
class StatementsIT : ApiIntegrationTest() {
    @Autowired
    lateinit var tenant: TenantContext

    @Autowired
    lateinit var finalisation: PeriodFinalisation

    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    private data class House(
        val period: String,
        val tenancies: Map<String, String>,
        val water: String,
    )

    /** Two flats, one tenant each (Anna with an email address), a 2027 period with two costs. */
    private fun TestClient.house(): House {
        val property =
            create(
                "/api/v1/properties",
                mapOf(
                    "street" to "Lindenstraße 5",
                    "postalCode" to "04109",
                    "city" to "Leipzig",
                    "totalLivingArea" to "130.00",
                ),
            ).ok()
                .path("id")
                .asString()
        val tenancies = mutableMapOf<String, String>()
        for ((name, area, tenantName, email) in listOf(
            listOf("Erdgeschoss", "72.00", "Anna Erdmann", "anna-${UUID.randomUUID().toString().take(6)}@example.org"),
            listOf("Obergeschoss", "58.00", "Ben Ober", null),
        )) {
            val unit =
                create(
                    "/api/v1/properties/$property/units",
                    mapOf("name" to name, "livingArea" to area, "occupants" to 2),
                ).ok().path("id").asString()
            tenancies[tenantName!!] =
                create(
                    "/api/v1/units/$unit/tenancies",
                    buildMap {
                        put("tenantNames", listOf(tenantName))
                        put("startDate", "2025-01-01")
                        email?.let { put("email", it) }
                        put("prepayments", listOf(mapOf("validFrom" to "2025-01-01", "operatingCosts" to "100.00", "heating" to "0.00")))
                    },
                ).ok()
                    .path("id")
                    .asString()
        }
        val period =
            create(
                "/api/v1/properties/$property/periods",
                mapOf("dateFrom" to "2027-01-01", "dateTo" to "2027-12-31"),
            ).ok().path("id").asString()
        cost(period, "GRUNDSTEUER", "1300.00")
        val water = cost(period, "WASSERVERSORGUNG", "650.00")
        return House(period, tenancies, water)
    }

    private fun TestClient.cost(
        period: String,
        category: String,
        amount: String,
    ): String =
        create(
            "/api/v1/periods/$period/costs",
            mapOf(
                "category" to category,
                "description" to "$category 2027",
                "amount" to amount,
                "passableAmount" to amount,
                "labourAmount" to "0.00",
                "key" to mapOf("type" to "LIVING_AREA"),
            ),
        ).ok()
            .path("id")
            .asString()

    private fun TestClient.sender() {
        val etag = get("/api/v1/statement-settings").header("ETag")!!
        val saved =
            send(
                "PUT",
                "/api/v1/statement-settings",
                mapOf(
                    "senderName" to "Erika Vermieterin",
                    "street" to "Lindenstraße 1",
                    "postalCode" to "04109",
                    "city" to "Leipzig",
                    "email" to "erika@example.org",
                    "iban" to "DE89 3704 0044 0532 0130 00",
                    "traceAppendix" to false,
                ),
                "If-Match" to etag,
            )
        assertEquals(200, saved.status, saved.toString())
    }

    private fun TestClient.finalise(period: String): Response = create("/api/v1/periods/$period/finalise", emptyMap<String, Any>())

    /** The worker renders the PDFs; wait until they are there. */
    private fun TestClient.ready(version: String): JsonNode {
        repeat(150) {
            val v = get("/api/v1/statements/$version").tree
            if (v.path("documentsReady").asBoolean()) return v
            Thread.sleep(200)
        }
        error("documents of $version not rendered")
    }

    private fun TestClient.download(
        version: String,
        document: String,
    ): ByteArray {
        val redirect = get("/api/v1/statements/$version/documents/$document")
        assertEquals(303, redirect.status, redirect.toString())
        return http
            .send(
                HttpRequest.newBuilder(URI.create(redirect.header("Location")!!)).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray(),
            ).body()
    }

    private fun Response.ok(): JsonNode {
        assertTrue(status in 200..299, toString())
        return tree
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

    private fun <T> inAccount(
        accountId: UUID,
        block: () -> T,
    ): T =
        tx.execute {
            tenant.enterAccount(accountId)
            block()
        }!!

    @Test
    fun `finalising needs the sender and no blockers, then freezes the period`() {
        val owner = accounts.owner("finalise").client
        val house = owner.house()

        assertEquals("SENDER_MISSING", owner.finalise(house.period).code)
        owner.sender()
        val keyless =
            owner.create(
                "/api/v1/periods/${house.period}/costs",
                mapOf(
                    "category" to "GARTENPFLEGE",
                    "description" to "Garten",
                    "amount" to "100.00",
                    "passableAmount" to "100.00",
                    "labourAmount" to "0.00",
                ),
            )
        val refused = owner.finalise(house.period)
        assertEquals(409, refused.status)
        assertEquals("PERIOD_HAS_BLOCKERS", refused.code)
        assertEquals(204, owner.delete("/api/v1/costs/${keyless.tree.path("id").asString()}").status)

        val created = owner.finalise(house.period)
        assertEquals(201, created.status, created.toString())
        val version = created.tree
        assertEquals(1, version.path("number").asInt())
        assertEquals("ORIGINAL", version.path("kind").asString())
        assertEquals("2027.1.0", version.path("ruleSetVersion").asString())
        assertEquals(64, version.path("contentHash").asString().length)
        assertEquals(2, version.path("tenants").size())
        assertEquals(
            "FINAL",
            owner
                .get("/api/v1/periods/${house.period}")
                .tree
                .path("state")
                .asString(),
        )

        // Nothing of the period can change now.
        val cost = owner.get("/api/v1/costs/${house.water}")
        val body =
            mapOf(
                "category" to "WASSERVERSORGUNG",
                "description" to "Wasser",
                "amount" to "1.00",
                "passableAmount" to "1.00",
                "labourAmount" to "0.00",
            )
        assertEquals("PERIOD_NOT_DRAFT", owner.patch("/api/v1/costs/${house.water}", body, cost.header("ETag")).code)
        val period = owner.get("/api/v1/periods/${house.period}")
        assertEquals(
            "PERIOD_NOT_DRAFT",
            owner.patch("/api/v1/periods/${house.period}", mapOf("surchargePercent" to "1.00"), period.header("ETag")).code,
        )
        assertEquals("PERIOD_NOT_DRAFT", owner.finalise(house.period).code)
    }

    @Test
    fun `a finalised version is frozen, recalculates identically and renders PDFs that add up`() {
        val owner = accounts.owner("frozen").client
        val house = owner.house()
        owner.sender()
        val versionId =
            owner
                .finalise(house.period)
                .ok()
                .path("id")
                .asString()
        val version = owner.ready(versionId)

        // Documents: one PDF per tenant, landlord summary, CSV, print bundle.
        val kinds =
            version
                .path("documents")
                .items()
                .map { it.path("kind").asString() }
                .sorted()
        assertEquals(listOf("LANDLORD_CSV", "LANDLORD_SUMMARY", "PRINT_BUNDLE", "TENANT", "TENANT"), kinds)
        val annaStatement = version.path("tenants").items().single { it.path("tenantNames")[0].asString() == "Anna Erdmann" }
        val annaPdf =
            version.path("documents").items().single {
                it.path("tenantStatementId").asString() ==
                    annaStatement.path("id").asString()
            }
        val pdf = owner.download(versionId, annaPdf.path("id").asString())
        assertTrue(StatementPdfTest.pdfa(pdf).isEmpty(), StatementPdfTest.pdfa(pdf).toString())
        val text = StatementPdfTest.text(pdf)
        assertTrue("Anna Erdmann" in text && version.path("contentHash").asString() in text, text)
        assertTrue("Lindenstraße 5, 04109 Leipzig" in text)

        // OD-05: the landlord summary = the tenants' statements + the landlord's share.
        val calc = version.path("calculation")
        val tenantsTotal =
            calc
                .path("statements")
                .items()
                .map { BigDecimal(it.path("totalCosts").asString()) }
                .reduce(BigDecimal::add)
        val landlord = calc.path("landlord")
        assertEquals(
            BigDecimal(landlord.path("totalCosts").asString()),
            tenantsTotal + BigDecimal(landlord.path("landlordShare").asString()),
        )
        val csvDoc = version.path("documents").items().single { it.path("kind").asString() == "LANDLORD_CSV" }
        val csv = String(owner.download(versionId, csvDoc.path("id").asString()))
        assertTrue("Gesamtkosten;${landlord.path("totalCosts").asString().replace('.', ',')}" in csv, csv)

        // Frozen: later changes to master data don't touch the version.
        val tenancy = owner.get("/api/v1/tenancies/${house.tenancies.getValue("Anna Erdmann")}")
        val renamed =
            mapOf(
                "tenantNames" to listOf("Anna Umbenannt"),
                "startDate" to "2025-01-01",
                "prepayments" to listOf(mapOf("validFrom" to "2025-01-01", "operatingCosts" to "100.00", "heating" to "0.00")),
            )
        assertEquals(
            200,
            owner.patch("/api/v1/tenancies/${house.tenancies.getValue("Anna Erdmann")}", renamed, tenancy.header("ETag")).status,
        )
        val again = owner.get("/api/v1/statements/$versionId").tree
        assertTrue(again.path("tenants").items().any { it.path("tenantNames")[0].asString() == "Anna Erdmann" })
        assertEquals(version.path("contentHash").asString(), again.path("contentHash").asString())

        // The app role can't change or delete a finalised statement, not even with SQL.
        val account = accountId(owner)
        assertFailsWith<DataAccessException> { inAccount(account) { jdbc.sql("UPDATE statement_version SET number = 9").update() } }
        assertFailsWith<DataAccessException> { inAccount(account) { jdbc.sql("DELETE FROM tenant_statement").update() } }
        assertFailsWith<DataAccessException> { inAccount(account) { jdbc.sql("UPDATE delivery_event SET status = 'DELIVERED'").update() } }

        // N5: the stored input recalculates to the same result with the recorded rule set.
        val stored =
            inAccount(account) {
                jdbc
                    .sql("SELECT input_snapshot, result_hash, rule_set_version FROM statement_version WHERE id = :id")
                    .param("id", UUID.fromString(versionId))
                    .query { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getString(3)) }
                    .single()
            }
        assertEquals(stored.second, finalisation.recalculatedResultHash(stored.first, stored.third))
    }

    @Test
    fun `a correction becomes version 2 and version 1 stays as it was (NF-06)`() {
        val owner = accounts.owner("correction").client
        val house = owner.house()
        owner.sender()
        val v1 = owner.finalise(house.period).ok()
        val v1Id = v1.path("id").asString()
        owner.ready(v1Id)

        val reopened = owner.post("/api/v1/periods/${house.period}/reopen")
        assertEquals(200, reopened.status, reopened.toString())
        assertEquals("DRAFT", reopened.tree.path("state").asString())
        assertEquals("PERIOD_NOT_FINAL", owner.post("/api/v1/periods/${house.period}/reopen").code)

        val cost = owner.get("/api/v1/costs/${house.water}")
        val body =
            mapOf(
                "category" to "WASSERVERSORGUNG",
                "description" to "Wasser korrigiert",
                "amount" to "520.00",
                "passableAmount" to "520.00",
                "labourAmount" to "0.00",
                "key" to mapOf("type" to "LIVING_AREA"),
            )
        assertEquals(200, owner.patch("/api/v1/costs/${house.water}", body, cost.header("ETag")).status)

        val v2 = owner.finalise(house.period).ok()
        assertEquals(2, v2.path("number").asInt())
        assertEquals("CORRECTION", v2.path("kind").asString())
        val versions = owner.get("/api/v1/periods/${house.period}/statements").tree.items()
        assertEquals(listOf(2, 1), versions.map { it.path("number").asInt() })

        val first = owner.get("/api/v1/statements/$v1Id").tree
        assertEquals(v1.path("contentHash").asString(), first.path("contentHash").asString())
        assertTrue(
            first
                .path("calculation")
                .path("costs")
                .items()
                .any { it.path("total").asString() == "650.00" },
        )

        val ready = owner.ready(v2.path("id").asString())
        val doc = ready.path("documents").items().first { it.path("kind").asString() == "TENANT" }
        val text = StatementPdfTest.text(owner.download(v2.path("id").asString(), doc.path("id").asString()))
        assertTrue("Korrigierte Betriebskostenabrechnung" in text, text)
        assertTrue("ersetzt die Abrechnung vom" in text)

        // The old version can't be sent any more.
        val anna = first.path("tenants")[0].path("id").asString()
        val stale =
            owner.create(
                "/api/v1/statements/$v1Id/deliveries",
                mapOf(
                    "tenantStatementId" to anna,
                    "channel" to "HAND",
                    "deliveredOn" to LocalDate.now(ZoneId.of("Europe/Berlin")).toString(),
                ),
            )
        assertEquals("STATEMENT_SUPERSEDED", stale.code)
    }

    @Test
    fun `delivery by email with the PDF, by post with a date, and the provider's delivery report (OD-04)`() {
        val owner = accounts.owner("delivery").client
        val house = owner.house()
        owner.sender()
        val versionId =
            owner
                .finalise(house.period)
                .ok()
                .path("id")
                .asString()
        val version = owner.ready(versionId)
        val anna = version.path("tenants").items().single { it.path("tenantNames")[0].asString() == "Anna Erdmann" }
        val ben = version.path("tenants").items().single { it.path("tenantNames")[0].asString() == "Ben Ober" }
        val today = LocalDate.now(ZoneId.of("Europe/Berlin"))

        // Ben has no email address: email is refused, delivery by post is recorded with its day.
        val noEmail =
            owner.create(
                "/api/v1/statements/$versionId/deliveries",
                mapOf(
                    "tenantStatementId" to ben.path("id").asString(),
                    "channel" to "EMAIL",
                ),
            )
        assertEquals("TENANT_EMAIL_MISSING", noEmail.code)
        assertEquals(
            "DELIVERY_DATE_REQUIRED",
            owner
                .create(
                    "/api/v1/statements/$versionId/deliveries",
                    mapOf("tenantStatementId" to ben.path("id").asString(), "channel" to "POST"),
                ).code,
        )
        val future =
            owner.create(
                "/api/v1/statements/$versionId/deliveries",
                mapOf(
                    "tenantStatementId" to ben.path("id").asString(),
                    "channel" to "POST",
                    "deliveredOn" to today.plusDays(3).toString(),
                ),
            )
        assertEquals("DELIVERY_DATE_INVALID", future.code)
        val posted =
            owner.create(
                "/api/v1/statements/$versionId/deliveries",
                mapOf(
                    "tenantStatementId" to ben.path("id").asString(),
                    "channel" to "POST",
                    "deliveredOn" to today.toString(),
                ),
            )
        assertEquals(201, posted.status, posted.toString())
        assertEquals("HANDED_OVER", posted.tree.path("status").asString())
        assertEquals(today.toString(), posted.tree.path("date").asString())
        assertEquals(
            "SENT",
            owner
                .get("/api/v1/periods/${house.period}")
                .tree
                .path("state")
                .asString(),
        )

        // Anna gets an email with her PDF attached.
        val queued =
            owner.create(
                "/api/v1/statements/$versionId/deliveries",
                mapOf(
                    "tenantStatementId" to anna.path("id").asString(),
                    "channel" to "EMAIL",
                ),
            )
        assertEquals("QUEUED", queued.tree.path("status").asString())
        val mail = Mailbox.message(anna.path("email").asString(), "Betriebskostenabrechnung")
        val attachments = mail.path("Attachments").items()
        assertEquals(1, attachments.size, mail.toString())
        assertEquals("application/pdf", attachments[0].path("ContentType").asString())
        assertTrue(attachments[0].path("FileName").asString().startsWith("Abrechnung-Erdgeschoss"))
        assertFalse(Regex("[0-9]+,[0-9]{2} €").containsMatchIn(mail.path("Text").asString()), "no amounts in the mail body")
        val messageId = mail.path("MessageID").asString()

        val sent =
            waitFor {
                owner
                    .get("/api/v1/statements/$versionId")
                    .tree
                    .path("tenants")
                    .items()
                    .single {
                        it.path("id") ==
                            anna.path("id")
                    }.path("delivery")
                    .takeIf { it.path("status").asString() == "SENT" }
            }
        assertEquals("EMAIL", sent.path("channel").asString())

        // The provider reports delivery; a wrong signature is refused.
        val event = """{"messageId":"$messageId","event":"DELIVERED","occurredAt":"${today}T10:00:00+01:00"}"""
        assertEquals(401, webhook(event, "t=${java.time.Instant.now().epochSecond},sha256=" + "0".repeat(64)).statusCode())
        val stale =
            java.time.Instant
                .now()
                .epochSecond - 600
        assertEquals(401, webhook(event, sign(event, stale)).statusCode(), "a captured report can't be replayed later")
        assertEquals(204, webhook(event, sign(event)).statusCode())
        assertEquals(204, webhook(event, sign(event)).statusCode(), "a repeated report changes nothing")
        val delivered =
            owner
                .get("/api/v1/statements/$versionId")
                .tree
                .path("tenants")
                .items()
                .single {
                    it.path("id") == anna.path("id")
                }.path("delivery")
        assertEquals("DELIVERED", delivered.path("status").asString())
        val events =
            inAccount(accountId(owner)) {
                jdbc
                    .sql(
                        "SELECT status FROM delivery_event WHERE tenant_statement_id = :t ORDER BY created_at",
                    ).param("t", UUID.fromString(anna.path("id").asString()))
                    .query(String::class.java)
                    .list()
            }
        assertEquals(listOf("QUEUED", "SENT", "DELIVERED"), events)

        // A daily cap on emails per account (3 in the tests): two more go out, the next is refused.
        val again = mapOf("tenantStatementId" to anna.path("id").asString(), "channel" to "EMAIL")
        assertEquals(201, owner.create("/api/v1/statements/$versionId/deliveries", again).status)
        assertEquals(201, owner.create("/api/v1/statements/$versionId/deliveries", again).status)
        val capped = owner.create("/api/v1/statements/$versionId/deliveries", again)
        assertEquals(429, capped.status, capped.toString())
        assertEquals("MAIL_LIMIT_REACHED", capped.code)
    }

    @Test
    fun `helpers can't finalise or send, and other accounts see nothing`() {
        val owner = accounts.owner("stmt-roles")
        val house = owner.client.house()
        owner.client.sender()
        val helper = accounts.helperOf(owner).client
        assertEquals(403, helper.finalise(house.period).status)
        assertEquals(
            403,
            helper
                .send(
                    "PUT",
                    "/api/v1/statement-settings",
                    mapOf(
                        "senderName" to "x",
                        "street" to "x",
                        "postalCode" to "1",
                        "city" to "x",
                        "traceAppendix" to false,
                    ),
                    "If-Match" to "\"1\"",
                ).status,
        )
        val versionId =
            owner.client
                .finalise(house.period)
                .ok()
                .path("id")
                .asString()
        val version = owner.client.ready(versionId)
        assertEquals(200, helper.get("/api/v1/statements/$versionId").status, "helpers may look")
        val tenantId = version.path("tenants")[0].path("id").asString()
        assertEquals(
            403,
            helper
                .create(
                    "/api/v1/statements/$versionId/deliveries",
                    mapOf(
                        "tenantStatementId" to tenantId,
                        "channel" to "HAND",
                        "deliveredOn" to LocalDate.now().toString(),
                    ),
                ).status,
        )
        assertEquals(403, helper.post("/api/v1/periods/${house.period}/reopen").status)

        val other = accounts.owner("stmt-other").client
        assertEquals(404, other.get("/api/v1/statements/$versionId").status)
        assertEquals(0, other.get("/api/v1/periods/${house.period}/statements").tree.size())
        val doc = version.path("documents")[0].path("id").asString()
        assertEquals(404, other.get("/api/v1/statements/$versionId/documents/$doc").status)
        assertEquals(
            404,
            other
                .create(
                    "/api/v1/statements/$versionId/deliveries",
                    mapOf(
                        "tenantStatementId" to tenantId,
                        "channel" to "HAND",
                        "deliveredOn" to LocalDate.now().toString(),
                    ),
                ).status,
        )
    }

    @Test
    fun `the IBAN is checked`() {
        val owner = accounts.owner("iban").client
        val etag = owner.get("/api/v1/statement-settings").header("ETag")!!
        val bad =
            owner.send(
                "PUT",
                "/api/v1/statement-settings",
                mapOf(
                    "senderName" to "E",
                    "street" to "S",
                    "postalCode" to "04109",
                    "city" to "L",
                    "iban" to "DE89370400440532013001",
                    "traceAppendix" to false,
                ),
                "If-Match" to etag,
            )
        assertEquals("IBAN_INVALID", bad.code)
        assertTrue(Iban.valid("DE89370400440532013000"))
        assertFalse(Iban.valid("DE8937040044053201300"))
    }

    private fun <T : Any> waitFor(probe: () -> T?): T {
        repeat(150) {
            probe()?.let { return it }
            Thread.sleep(200)
        }
        error("condition not reached")
    }

    private fun sign(
        body: String,
        time: Long =
            java.time.Instant
                .now()
                .epochSecond,
    ): String {
        val mac =
            Mac
                .getInstance(
                    "HmacSHA256",
                ).apply { init(SecretKeySpec(TestInfrastructure.MAIL_WEBHOOK_SECRET.toByteArray(), "HmacSHA256")) }
        return "t=$time,sha256=" + HexFormat.of().formatHex(mac.doFinal("$time.$body".toByteArray()))
    }

    private fun webhook(
        body: String,
        signature: String,
    ): HttpResponse<String> =
        http.send(
            HttpRequest
                .newBuilder(URI.create("$baseUrl/api/v1/webhooks/mail"))
                .header("Content-Type", "application/json")
                .header("X-Nela-Signature", signature)
                .header("X-Forwarded-For", TestClient.nextIp())
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(),
            HttpResponse.BodyHandlers.ofString(),
        )
}
