package de.nela.periods

import de.nela.statements.ReproducibilityCheck
import de.nela.support.ApiIntegrationTest
import de.nela.support.Houses
import de.nela.support.Houses.ok
import de.nela.support.TestClient
import de.nela.support.TestInfrastructure
import de.nela.support.items
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.JsonNode
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Build plan Stage 13 (Release 1.1) through the API: meters and readings with the meter key (PT-05),
 * the HeizkostenV split (CA-05), last year's recurring costs as drafts (CE-07), the receipt pack
 * (OD-06), and statements of engine 0.1.0 that still recalculate identically under 1.1.0.
 */
class ReleaseOneOneIT : ApiIntegrationTest() {
    @Autowired
    lateinit var reproducibility: ReproducibilityCheck

    private val http = HttpClient.newHttpClient()

    private fun TestClient.meter(
        property: String,
        unit: String?,
        type: String,
        label: String,
    ): String =
        create("/api/v1/properties/$property/meters", mapOf("unitId" to unit, "type" to type, "label" to label).filterValues { it != null })
            .ok()
            .path("id")
            .asString()

    private fun TestClient.reading(
        meter: String,
        day: String,
        value: String,
        version: String = "\"0\"",
    ) = send("PUT", "/api/v1/meters/$meter/readings/$day", mapOf("value" to value), "If-Match" to version)

    private fun JsonNode.statement(name: String) = path("statements").items().single { it.path("tenantNames")[0].asString() == name }

    @Test
    fun `meters and readings give the consumption for the meter key in a 2028 period (PT-05)`() {
        val client = accounts.owner("meters").client
        val house = Houses.create(client, from = "2028-01-01", to = "2028-12-31")
        val period = client.get("/api/v1/periods/${house.period}").ok()
        assertEquals("2028.1.0", period.path("ruleSetVersion").asString())
        assertEquals(listOf("METERS", "HEATING_COST_SPLIT", "CO2_HALF_SPLIT"), period.path("ruleSetFeatures").items().map { it.asString() })

        val anna = client.meter(house.property, house.units[0], "COLD_WATER", "Bad")
        val ben = client.meter(house.property, house.units[1], "COLD_WATER", "Bad")
        assertEquals(
            "METER_UNKNOWN_UNIT",
            client
                .create(
                    "/api/v1/properties/${house.property}/meters",
                    mapOf(
                        "unitId" to UUID.randomUUID(),
                        "type" to "GAS",
                        "label" to "x",
                    ),
                ).code,
        )

        val sheet = client.get("/api/v1/periods/${house.period}/meter-readings").ok().items()
        assertEquals(2, sheet.size)
        assertEquals(
            listOf("2027-12-31" to "PERIOD_START", "2028-12-31" to "PERIOD_END"),
            sheet[0].path("required").items().map { it.path("readOn").asString() to it.path("purpose").asString() },
        )

        assertEquals(200, client.reading(anna, "2027-12-31", "100").status)
        val annaEnd = client.reading(anna, "2028-12-31", "130")
        assertEquals(200, annaEnd.status, annaEnd.toString())
        assertEquals(412, client.reading(anna, "2028-12-31", "131").status, "a second new reading for the same day")
        assertEquals(
            "140",
            client
                .reading(anna, "2028-12-31", "140", annaEnd.header("ETag")!!)
                .ok()
                .path("value")
                .asString(),
        )
        assertEquals(200, client.reading(ben, "2028-01-01", "50").status, "a reading on the first day counts for the start")
        assertEquals(200, client.reading(ben, "2028-12-31", "70").status)
        assertEquals("VALIDATION_FAILED", client.reading(ben, "2028-06-30", "-1").code, "the contract refuses negative readings")

        val filled = client.get("/api/v1/periods/${house.period}/meter-readings").ok().items()
        assertEquals(
            "2028-01-01",
            filled[1]
                .path("required")[0]
                .path("reading")
                .path("readOn")
                .asString(),
        )

        val water =
            client
                .create(
                    "/api/v1/periods/${house.period}/costs",
                    mapOf(
                        "category" to "WASSERVERSORGUNG",
                        "description" to "Wasser 2028",
                        "amount" to "600.00",
                        "passableAmount" to "600.00",
                        "labourAmount" to "0.00",
                        "key" to mapOf("type" to "METER", "meterType" to "COLD_WATER"),
                    ),
                ).ok()
        assertEquals("COLD_WATER", water.path("key").path("meterType").asString())
        val calc = client.get("/api/v1/periods/${house.period}/calculation").ok()
        val line = { name: String ->
            calc.statement(name).path("lines").items().single {
                it.path("costId").asString() ==
                    water.path("id").asString()
            }
        }
        assertEquals("400.00", line("Anna Erdmann").path("share").path("amount").asString())
        assertEquals("200.00", line("Ben Ober").path("share").path("amount").asString())
        assertEquals(0, java.math.BigDecimal("40").compareTo(java.math.BigDecimal(line("Anna Erdmann").path("tenantKeyValue").asString())))
        assertFalse(calc.path("warnings").items().any { it.path("code").asString().startsWith("METER_") }, calc.path("warnings").toString())

        // The meter key is new in 2028: a 2027 period refuses it.
        val old = Houses.create(client)
        assertEquals(
            "KEY_NOT_ALLOWED",
            client
                .create(
                    "/api/v1/periods/${old.period}/costs",
                    mapOf(
                        "category" to "WASSERVERSORGUNG",
                        "description" to "Wasser",
                        "amount" to "1.00",
                        "passableAmount" to "1.00",
                        "labourAmount" to "0.00",
                        "key" to mapOf("type" to "METER", "meterType" to "COLD_WATER"),
                    ),
                ).code,
        )
    }

    @Test
    fun `the HeizkostenV split divides heating 70 percent by heat meters, the rest by area (CA-05)`() {
        val client = accounts.owner("heizkosten").client
        val house = Houses.create(client, from = "2028-01-01", to = "2028-12-31")
        listOf("3000" to "3600", "1000" to "2200").forEachIndexed { i, (from, to) ->
            val m = client.meter(house.property, house.units[i], "HEAT", "Wärmezähler")
            client.reading(m, "2027-12-31", from).ok()
            client.reading(m, "2028-12-31", to).ok()
        }
        Houses.cost(client, house.period, "HEIZUNG", "1300.00", "LIVING_AREA")
        val period = client.get("/api/v1/periods/${house.period}")
        val split = mapOf("heatingByConsumptionPercent" to "70", "hotWaterByConsumptionPercent" to "50", "heatingMeterType" to "HEAT")
        val saved =
            client.send(
                "PATCH",
                "/api/v1/periods/${house.period}",
                mapOf("surchargePercent" to "0", "heatingCostSplit" to split),
                "If-Match" to period.header("ETag")!!,
            )
        assertEquals(200, saved.status, saved.toString())
        assertEquals(
            "70.00",
            saved.tree
                .path("heatingCostSplit")
                .path("heatingByConsumptionPercent")
                .asString(),
        )

        val calc = client.get("/api/v1/periods/${house.period}/calculation").ok()
        // Anna: 1300 × (70 % × 600/1800 + 30 % × 72/130) = 303.33 + 216.00 = 519.33; Ben: 606.67 + 174.00 = 780.67.
        assertEquals(
            "519.33",
            calc
                .statement("Anna Erdmann")
                .path("heating")
                .path("total")
                .path("amount")
                .asString(),
        )
        assertEquals(
            "780.67",
            calc
                .statement("Ben Ober")
                .path("heating")
                .path("total")
                .path("amount")
                .asString(),
        )
        assertFalse(calc.path("warnings").items().any { it.path("code").asString() == "HEATING_NOT_BY_CONSUMPTION" })

        val etag = saved.header("ETag")!!
        assertEquals(
            "HEATING_SPLIT_PERCENT_INVALID",
            client
                .send(
                    "PATCH",
                    "/api/v1/periods/${house.period}",
                    mapOf(
                        "surchargePercent" to "0",
                        "heatingCostSplit" to split + ("heatingByConsumptionPercent" to "80"),
                    ),
                    "If-Match" to etag,
                ).code,
        )
        val old = Houses.create(client)
        val oldEtag = client.get("/api/v1/periods/${old.period}").header("ETag")!!
        assertEquals(
            "HEATING_SPLIT_NOT_AVAILABLE",
            client
                .send(
                    "PATCH",
                    "/api/v1/periods/${old.period}",
                    mapOf("surchargePercent" to "0", "heatingCostSplit" to split),
                    "If-Match" to oldEtag,
                ).code,
        )
    }

    @Test
    fun `last year's recurring costs arrive as drafts that count once confirmed (CE-07)`() {
        val client = accounts.owner("recurring").client
        val house = Houses.create(client)
        Houses.sender(client)
        val next = client.create("/api/v1/periods/${house.period}/next", emptyMap<String, Any>()).ok()
        val nextId = next.path("id").asString()
        assertEquals("2028.1.0", next.path("ruleSetVersion").asString())

        val costs = client.get("/api/v1/periods/$nextId/costs").ok().items()
        val draft = costs.single()
        assertEquals("GRUNDSTEUER", draft.path("category").asString(), "garden care isn't a fixed yearly cost")
        assertTrue(draft.path("draft").asBoolean())
        assertEquals("CARRIED_OVER", draft.path("source").asString())
        assertEquals("1300.00", draft.path("amount").asString())

        val before = client.get("/api/v1/periods/$nextId/calculation").ok()
        assertEquals("0.00", before.path("landlord").path("totalCosts").asString(), "a draft isn't calculated")
        assertEquals("COST_DRAFTS_OPEN", client.create("/api/v1/periods/$nextId/finalise", emptyMap<String, Any>()).code)

        val id = draft.path("id").asString()
        val confirmed = client.send("POST", "/api/v1/costs/$id/confirm", null, "If-Match" to "\"${draft.path("version").asInt()}\"")
        assertEquals(200, confirmed.status, confirmed.toString())
        assertFalse(confirmed.tree.path("draft").asBoolean())
        assertEquals(
            412,
            client.send("POST", "/api/v1/costs/$id/confirm", null, "If-Match" to "\"${draft.path("version").asInt()}\"").status,
        )
        assertEquals(
            "1300.00",
            client
                .get("/api/v1/periods/$nextId/calculation")
                .ok()
                .path("landlord")
                .path("totalCosts")
                .asString(),
        )
    }

    @Test
    fun `the receipt pack holds the receipts of the tenant's statement and an index (OD-06)`() {
        val owner = accounts.owner("receiptpack")
        val client = owner.client
        val house = Houses.create(client)
        Houses.sender(client)
        val pdf = "%PDF-1.4\n1 0 obj << /Type /Catalog >> endobj\ntrailer << /Root 1 0 R >>\n%%EOF\n".toByteArray()
        val water = client.upload("Wasser-2027.pdf", pdf)
        val repair = client.upload("Dachrinne.pdf", pdf)
        for ((category, receipt) in listOf("WASSERVERSORGUNG" to water, "INSTANDHALTUNG" to repair)) {
            client
                .create(
                    "/api/v1/periods/${house.period}/costs",
                    mapOf(
                        "category" to category,
                        "description" to category,
                        "amount" to "200.00",
                        "passableAmount" to "200.00",
                        "labourAmount" to "0.00",
                        "key" to mapOf("type" to "LIVING_AREA"),
                        "receiptId" to receipt,
                    ),
                ).ok()
        }
        val version = Houses.finalised(client, house.period)
        val anna =
            version
                .path("tenants")
                .items()
                .single { it.path("tenantNames")[0].asString() == "Anna Erdmann" }
                .path("id")
                .asString()

        val (status, zip) = client.getBytes("/api/v1/statements/${version.path("id").asString()}/tenants/$anna/receipts")
        assertEquals(200, status)
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(zip)).use { z ->
            generateSequence { z.nextEntry }.forEach { entries[it.name] = z.readAllBytes() }
        }
        assertEquals(
            setOf("01 Wasser-2027.pdf", "Belegverzeichnis.csv"),
            entries.keys,
            "repairs aren't passed on, so their receipt isn't shown",
        )
        assertTrue(entries.getValue("01 Wasser-2027.pdf").contentEquals(pdf))
        assertTrue(
            "WASSERVERSORGUNG;WASSERVERSORGUNG;200,00;01 Wasser-2027.pdf" in
                String(entries.getValue("Belegverzeichnis.csv"), Charsets.UTF_8),
        )
        assertEquals(404, client.getBytes("/api/v1/statements/${UUID.randomUUID()}/tenants/$anna/receipts").first)
    }

    @Test
    fun `a statement finalised by engine 0_1_0 recalculates identically under 1_1_0 (N5)`() {
        val client = accounts.owner("engine").client
        val house = Houses.create(client)
        Houses.sender(client)
        val version = Houses.finalised(client, house.period).path("id").asString()
        // Store what engine 0.1.0 stored: its version label and the hash of its result text.
        val (input, ruleSet, original) =
            superuser(
                "SELECT input_snapshot::text || chr(31) || rule_set_version || chr(31) || result_hash FROM nela.statement_version WHERE id = '$version'",
            )!!
                .split('\u001F')
        val oldHash = Recalculation.resultHash(input, ruleSet, "0.1.0")
        assertTrue(oldHash != original, "the engine version is part of the hashed result")
        superuser("UPDATE nela.statement_version SET engine_version = '0.1.0', result_hash = '$oldHash' WHERE id = '$version'")
        try {
            val run = reproducibility.run()
            assertFalse(UUID.fromString(version) in run.failed, run.toString())
        } finally {
            superuser("UPDATE nela.statement_version SET engine_version = '1.1.0', result_hash = '$original' WHERE id = '$version'")
        }
    }

    private fun superuser(sql: String): String? =
        DriverManager.getConnection(TestInfrastructure.jdbcUrl(), "postgres", "postgres_dev").use { c ->
            c.prepareStatement(sql).use { st ->
                if (st.execute()) st.resultSet.use { rs -> if (rs.next()) rs.getString(1) else null } else null
            }
        }

    /** Uploads like the browser and waits for the worker; returns the receipt id. */
    private fun TestClient.upload(
        fileName: String,
        bytes: ByteArray,
    ): String {
        val started =
            create(
                "/api/v1/receipts",
                mapOf("fileName" to fileName, "size" to bytes.size, "contentType" to "application/pdf"),
            ).ok()
        val put = HttpRequest.newBuilder(URI.create(started.path("uploadUrl").asString()))
        started.path("uploadHeaders").properties().forEach { (k, v) -> put.header(k, v.asString()) }
        assertEquals(
            200,
            http.send(put.PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.ofString()).statusCode(),
        )
        val id = started.path("receipt").path("id").asString()
        post("/api/v1/receipts/$id/complete").ok()
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline) {
            val state = get("/api/v1/receipts/$id").tree.path("state").asString()
            if (state == "READY") return id
            check(state != "REJECTED") { "receipt $fileName rejected" }
            Thread.sleep(200)
        }
        throw AssertionError("receipt $id was not processed in time")
    }
}
