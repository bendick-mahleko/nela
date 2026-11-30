package de.nela.periods

import de.nela.support.ApiIntegrationTest
import de.nela.support.Response
import de.nela.support.TestClient
import de.nela.support.items
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Build plan Stage 6: the draft calculation of a 3-unit house with a tenant change, heating results
 * from the CSV template (CA-04), CO2 figures (CA-06), the surcharge (CA-08), hints that can be
 * acknowledged and blockers that can't, and a cost without a key that blocks finalising but not
 * calculating.
 */
class CalculationIT : ApiIntegrationTest() {
    private data class House(
        val period: String,
        val units: Map<String, String>,
        val tenancies: Map<String, String>,
    )

    /** Erdgeschoss 72 m², 1. OG 58 m², Dachgeschoss 80 m²; the Dachgeschoss is empty until 1 April. */
    private fun TestClient.house(): House {
        val property =
            create(
                "/api/v1/properties",
                mapOf(
                    "street" to "Lindenstraße 5",
                    "postalCode" to "04109",
                    "city" to "Leipzig",
                    "totalLivingArea" to "210.00",
                    "energySource" to "ERDGAS",
                ),
            ).also { assertEquals(201, it.status, it.toString()) }.tree.path("id").asString()
        val units =
            listOf("Erdgeschoss" to "72.00", "1. Obergeschoss" to "58.00", "Dachgeschoss" to "80.00").associate { (name, area) ->
                name to
                    create("/api/v1/properties/$property/units", mapOf("name" to name, "livingArea" to area, "occupants" to 2))
                        .also { assertEquals(201, it.status, it.toString()) }
                        .tree
                        .path("id")
                        .asString()
            }

        fun tenancy(
            unit: String,
            name: String,
            start: String,
        ) = create(
            "/api/v1/units/${units.getValue(unit)}/tenancies",
            mapOf(
                "tenantNames" to listOf(name),
                "startDate" to start,
                "prepayments" to listOf(mapOf("validFrom" to start, "operatingCosts" to "50.00", "heating" to "80.00")),
            ),
        ).also { assertEquals(201, it.status, it.toString()) }.tree.path("id").asString()
        val tenancies =
            mapOf(
                "Anna Erdmann" to tenancy("Erdgeschoss", "Anna Erdmann", "2024-01-01"),
                "Ben Ober" to tenancy("1. Obergeschoss", "Ben Ober", "2024-01-01"),
                "Clara Dach" to tenancy("Dachgeschoss", "Clara Dach", "2027-04-01"),
            )
        val period =
            create("/api/v1/properties/$property/periods", mapOf("dateFrom" to "2027-01-01", "dateTo" to "2027-12-31"))
                .also { assertEquals(201, it.status, it.toString()) }
                .tree
                .path("id")
                .asString()
        return House(period, units, tenancies)
    }

    private fun TestClient.cost(
        period: String,
        category: String,
        amount: String,
        key: Map<String, Any>? = mapOf("type" to "LIVING_AREA"),
    ): String {
        val body =
            buildMap {
                put("category", category)
                put("description", "$category 2027")
                put("amount", amount)
                put("passableAmount", amount)
                put("labourAmount", "0.00")
                key?.let { put("key", it) }
            }
        return create("/api/v1/periods/$period/costs", body)
            .also { assertEquals(201, it.status, it.toString()) }
            .tree
            .path("id")
            .asString()
    }

    private fun TestClient.calculation(period: String): JsonNode =
        get("/api/v1/periods/$period/calculation").also { assertEquals(200, it.status, it.toString()) }.tree

    private fun Response.etag(): String = assertNotNull(header("ETag"), toString())

    @Test
    fun `the draft shows every tenant with traced numbers, vacancy and a landlord summary that adds up`() {
        val owner = accounts.owner("draft").client
        val house = owner.house()
        val tax = owner.cost(house.period, "GRUNDSTEUER", "2100.00")

        val calc = owner.calculation(house.period)
        assertEquals("2027.1.0", calc.path("ruleSetVersion").asString())
        val statements = calc.path("statements").items()
        assertEquals(listOf("Erdgeschoss", "1. Obergeschoss", "Dachgeschoss"), statements.map { it.path("unitName").asString() })

        // 2,100 € by living area: 72/210 → 720.00; Clara from 1 April: 80 m² × 275 days of 210 m² × 365 days
        // (the empty days count in the total, CA-03).
        val anna = statements[0]
        val annaLine = anna.path("lines")[0]
        assertEquals(tax, annaLine.path("costId").asString())
        assertEquals("720.00", annaLine.path("share").path("amount").asString())
        assertTrue(
            annaLine
                .path("share")
                .path("formula")
                .asString()
                .contains("72"),
            annaLine.toString(),
        )
        assertTrue(
            anna
                .path("balance")
                .path("formula")
                .asString()
                .isNotBlank(),
        )
        val clara = statements[2]
        assertEquals(275, clara.path("days").asInt())
        val claraShare = (BigDecimal("2100") * BigDecimal(80 * 275)).divide(BigDecimal(210 * 365), 2, java.math.RoundingMode.HALF_UP)
        assertEquals(BigDecimal("602.74"), claraShare)
        assertEquals(
            claraShare,
            BigDecimal(
                clara
                    .path("lines")[0]
                    .path("share")
                    .path("amount")
                    .asString(),
            ),
        )

        // CA-03: the empty Dachgeschoss from January to March is the landlord's.
        val split = calc.path("costs").items().single()
        val vacancy = BigDecimal(split.path("vacancy").asString())
        assertTrue(vacancy > BigDecimal.ZERO, split.toString())
        val landlord = calc.path("landlord")
        assertEquals(vacancy, BigDecimal(landlord.path("vacancy").asString()))
        assertEquals(
            BigDecimal(landlord.path("totalCosts").asString()),
            BigDecimal(landlord.path("recoveredFromTenants").asString()) + BigDecimal(landlord.path("landlordShare").asString()),
        )
        val tenantsSum =
            split
                .path("tenants")
                .properties()
                .map { BigDecimal(it.value.asString()) }
                .reduce(BigDecimal::add)
        assertEquals(BigDecimal(split.path("total").asString()), tenantsSum + vacancy + BigDecimal(split.path("landlord").asString()))

        // The same input gives the same hash; a change gives a new one.
        assertEquals(calc.path("inputHash").asString(), owner.calculation(house.period).path("inputHash").asString())
        owner.cost(house.period, "VERSICHERUNG", "630.00")
        assertNotEquals(calc.path("inputHash").asString(), owner.calculation(house.period).path("inputHash").asString())
    }

    @Test
    fun `a cost without a key blocks finalising but not calculating`() {
        val owner = accounts.owner("nokey").client
        val house = owner.house()
        owner.cost(house.period, "GRUNDSTEUER", "2100.00")
        val open = owner.cost(house.period, "GARTENPFLEGE", "420.00", key = null)
        assertTrue(
            owner
                .get("/api/v1/costs/$open")
                .tree
                .path("key")
                .isMissingNode,
        )

        val calc = owner.calculation(house.period)
        assertTrue(calc.path("hasBlockers").asBoolean())
        val blocker = calc.path("warnings").items().single { it.path("code").asString() == "COST_WITHOUT_KEY" }
        assertEquals("BLOCKER", blocker.path("severity").asString())
        assertEquals("COST", blocker.path("targetKind").asString())
        assertEquals(open, blocker.path("targetId").asString())
        assertEquals("420.00", calc.path("landlord").path("unallocated").asString())
        assertEquals(3, calc.path("statements").size(), "the other costs are still calculated")

        // Blockers can't be acknowledged.
        val refused =
            owner.post(
                "/api/v1/periods/${house.period}/acknowledgements",
                mapOf(
                    "code" to "COST_WITHOUT_KEY",
                    "subject" to blocker.path("subject").asString(),
                ),
            )
        assertEquals(409, refused.status, refused.toString())
        assertEquals("NOT_A_HINT", refused.code)

        // The key review step chooses a key: the blocker is gone.
        val current = owner.get("/api/v1/costs/$open")
        val body =
            mapOf(
                "category" to "GARTENPFLEGE",
                "description" to "GARTENPFLEGE 2027",
                "amount" to "420.00",
                "passableAmount" to "420.00",
                "labourAmount" to "0.00",
                "key" to mapOf("type" to "UNITS"),
            )
        assertEquals(200, owner.patch("/api/v1/costs/$open", body, current.etag()).status)
        val fixed = owner.calculation(house.period)
        assertFalse(fixed.path("hasBlockers").asBoolean(), fixed.path("warnings").toString())
        assertEquals("0.00", fixed.path("landlord").path("unallocated").asString())
    }

    @Test
    fun `consumption values per tenancy and vacancy drive a consumption key (CA-01)`() {
        val owner = accounts.owner("consumption").client
        val house = owner.house()
        val consumers = owner.get("/api/v1/periods/${house.period}/consumers").tree.items()
        // Three tenancies plus the empty Dachgeschoss from January to March.
        assertEquals(4, consumers.size, consumers.toString())
        val vacancy = consumers.single { it.path("consumer").asString().startsWith("vacancy:") }
        assertEquals(house.units.getValue("Dachgeschoss"), vacancy.path("unitId").asString())
        assertEquals("2027-01-01", vacancy.path("from").asString())
        assertEquals("2027-03-31", vacancy.path("to").asString())

        val values = consumers.associate { it.path("consumer").asString() to "10" }
        owner.cost(house.period, "WASSERVERSORGUNG", "400.00", key = mapOf("type" to "CONSUMPTION", "values" to values))
        val calc = owner.calculation(house.period)
        calc.path("statements").items().forEach {
            assertEquals(
                "100.00",
                it
                    .path("lines")[0]
                    .path("share")
                    .path("amount")
                    .asString(),
            )
        }
        assertEquals("100.00", calc.path("landlord").path("vacancy").asString())
    }

    @Test
    fun `heating results come from the CSV template and appear as a separate block (CA-04)`() {
        val owner = accounts.owner("heating").client
        val house = owner.house()

        val template = owner.get("/api/v1/periods/${house.period}/heating/template")
        assertEquals(200, template.status)
        assertTrue(template.header("Content-Type")!!.startsWith("text/csv"))
        assertTrue(template.body.contains("Erdgeschoss;;;"), template.body)
        assertTrue(template.body.contains("Dachgeschoss;;;"))

        val csv =
            """
            Messdienst;ista
            Einheit;Mieter (nur bei Ablesung zum Mieterwechsel);Heizkosten;Warmwasserkosten
            Erdgeschoss;;1.200,00;300,50
            1. Obergeschoss;;900,00;
            Dachgeschoss;Clara Dach;800,00;200,00
            Keller;;10,00;0
            Erdgeschoss;;abc;1
            """.trimIndent()
        val imported = owner.sendText("POST", "/api/v1/periods/${house.period}/heating/import", csv, "text/csv")
        assertEquals(200, imported.status, imported.toString())
        assertEquals("ista", imported.tree.path("provider").asString())
        val results = imported.tree.path("results").items()
        assertEquals(3, results.size, imported.toString())
        assertEquals("1200.00", results[0].path("heating").asString())
        assertEquals("300.50", results[0].path("hotWater").asString())
        assertEquals("0.00", results[1].path("hotWater").asString())
        assertEquals(house.tenancies.getValue("Clara Dach"), results[2].path("tenancyId").asString())
        assertEquals(
            listOf(6 to "UNKNOWN_UNIT", 7 to "INVALID_AMOUNT"),
            imported.tree
                .path("errors")
                .items()
                .map { it.path("line").asInt() to it.path("code").asString() },
        )
        // Reading the file saved nothing.
        assertEquals(
            0,
            owner
                .get("/api/v1/periods/${house.period}/heating")
                .tree
                .path("results")
                .size(),
        )

        val etag = owner.get("/api/v1/periods/${house.period}/heating").etag()
        val body = mapOf("provider" to "ista", "results" to results.map { json(it) })
        val saved = owner.put("/api/v1/periods/${house.period}/heating", body, etag)
        assertEquals(200, saved.status, saved.toString())
        assertNotEquals(etag, saved.etag())
        // A second save with the old ETag is refused.
        assertEquals(412, owner.put("/api/v1/periods/${house.period}/heating", body, etag).status)

        val statements = owner.calculation(house.period).path("statements").items()
        val anna = statements.single { it.path("tenantNames")[0].asString() == "Anna Erdmann" }
        assertEquals(
            "1500.50",
            anna
                .path("heating")
                .path("total")
                .path("amount")
                .asString(),
        )
        assertEquals("ista", anna.path("heating").path("provider").asString())
        val formula =
            anna
                .path("heating")
                .path("total")
                .path("formula")
                .asString()
        assertTrue(formula.contains("Erdgeschoss") && !formula.contains(house.units.getValue("Erdgeschoss")), formula)
        val clara = statements.single { it.path("tenantNames")[0].asString() == "Clara Dach" }
        assertTrue(
            clara
                .path("heating")
                .path("total")
                .path("formula")
                .asString()
                .contains("Messdienst"),
            "a tenancy's own reading",
        )
        assertEquals("1500.50", anna.path("heatingCosts").asString(), "no CO2 figures yet: heating costs are the imported amounts")

        // A unit of another property is refused.
        val stranger = owner.house()
        val wrong =
            mapOf("results" to listOf(mapOf("unitId" to stranger.units.getValue("Erdgeschoss"), "heating" to "1.00", "hotWater" to "0.00")))
        val refused = owner.put("/api/v1/periods/${house.period}/heating", wrong, saved.etag())
        assertEquals(400, refused.status)
        assertEquals("HEATING_UNKNOWN_UNIT", refused.code)
    }

    @Test
    fun `CO2 figures and the surcharge are settings of the period (CA-06, CA-08)`() {
        val owner = accounts.owner("co2").client
        val house = owner.house()
        owner.cost(house.period, "GRUNDSTEUER", "2100.00")
        val heatingEtag = owner.get("/api/v1/periods/${house.period}/heating").etag()
        val results = house.units.values.map { mapOf("unitId" to it, "heating" to "1000.00", "hotWater" to "200.00") }
        assertEquals(200, owner.put("/api/v1/periods/${house.period}/heating", mapOf("results" to results), heatingEtag).status)

        val calcBefore = owner.calculation(house.period)
        assertTrue(calcBefore.path("warnings").items().any { it.path("code").asString() == "CO2_SPLIT_MISSING" })

        val period = owner.get("/api/v1/periods/${house.period}")
        val incomplete =
            owner.patch(
                "/api/v1/periods/${house.period}",
                mapOf("surchargePercent" to "0", "co2Cost" to "420.00"),
                period.etag(),
            )
        assertEquals("CO2_FIGURES_INCOMPLETE", incomplete.code)
        val tooHigh = owner.patch("/api/v1/periods/${house.period}", mapOf("surchargePercent" to "15.00"), period.etag())
        assertEquals("SURCHARGE_OUT_OF_RANGE", tooHigh.code)

        // 3,570 kg on 210 m² = 17 kg/m²/a: step 3, the landlord carries 20 % (CO2KostAufG) of the CO2
        // costs in the tenants' heating; the empty Dachgeschoss's heating is the landlord's anyway.
        val updated =
            owner.patch(
                "/api/v1/periods/${house.period}",
                mapOf("surchargePercent" to "10.00", "co2Cost" to "420.00", "co2EmissionsKg" to "3570.00"),
                period.etag(),
            )
        assertEquals(200, updated.status, updated.toString())
        assertEquals("10.00", updated.tree.path("surchargePercent").asString())
        assertEquals(412, owner.patch("/api/v1/periods/${house.period}", mapOf("surchargePercent" to "0.00"), period.etag()).status)

        val calc = owner.calculation(house.period)
        assertFalse(calc.path("warnings").items().any { it.path("code").asString() == "CO2_SPLIT_MISSING" })
        val reliefs =
            calc.path("statements").items().map {
                BigDecimal(
                    it
                        .path("co2")
                        .path("relief")
                        .path("amount")
                        .asString(),
                )
            }
        assertEquals(reliefs.reduce(BigDecimal::add), BigDecimal(calc.path("landlord").path("co2").asString()))
        assertTrue(reliefs.all { it > BigDecimal.ZERO } && reliefs.reduce(BigDecimal::add) < BigDecimal("84.00"), reliefs.toString())
        val anna = calc.path("statements")[0]
        assertEquals(3, anna.path("co2").path("step").asInt())
        assertTrue(
            anna
                .path("co2")
                .path("relief")
                .path("formula")
                .asString()
                .contains("CO2"),
        )
        assertEquals("10", anna.path("suggestion").path("surchargePercent").asString())
    }

    @Test
    fun `hints can be acknowledged and shown again, and messages name units instead of ids`() {
        val owner = accounts.owner("hints").client
        val house = owner.house()
        // Emil lived in the Dachgeschoss until February, Clara from April; one unit result for both
        // is split by degree days without a reading at the change (hint, § 9b HeizkostenV).
        val emil =
            owner.create(
                "/api/v1/units/${house.units.getValue("Dachgeschoss")}/tenancies",
                mapOf(
                    "tenantNames" to listOf("Emil Früh"),
                    "startDate" to "2025-01-01",
                    "endDate" to "2027-02-28",
                    "prepayments" to emptyList<Any>(),
                ),
            )
        assertEquals(201, emil.status, emil.toString())
        val etag = owner.get("/api/v1/periods/${house.period}/heating").etag()
        val results = house.units.values.map { mapOf("unitId" to it, "heating" to "1000.00", "hotWater" to "0.00") }
        owner.put("/api/v1/periods/${house.period}/heating", mapOf("results" to results), etag)

        val hint =
            owner.calculation(house.period).path("warnings").items().single {
                it.path("code").asString() ==
                    "HEATING_SPLIT_WITHOUT_READING"
            }
        assertEquals("HINT", hint.path("severity").asString())
        assertEquals("HEATING", hint.path("targetKind").asString())
        assertTrue(hint.path("message").asString().contains("Dachgeschoss"), hint.toString())
        assertFalse(hint.path("message").asString().contains(house.units.getValue("Dachgeschoss")))
        assertFalse(hint.path("acknowledged").asBoolean())

        val ack = mapOf("code" to hint.path("code").asString(), "subject" to hint.path("subject").asString())
        assertEquals(204, owner.post("/api/v1/periods/${house.period}/acknowledgements", ack).status)
        assertEquals(204, owner.post("/api/v1/periods/${house.period}/acknowledgements", ack).status, "repeating changes nothing")
        val acknowledged =
            owner.calculation(house.period).path("warnings").items().single {
                it.path("code").asString() ==
                    "HEATING_SPLIT_WITHOUT_READING"
            }
        assertTrue(acknowledged.path("acknowledged").asBoolean())

        val subject = java.net.URLEncoder.encode(hint.path("subject").asString(), Charsets.UTF_8)
        assertEquals(
            204,
            owner.delete("/api/v1/periods/${house.period}/acknowledgements?code=HEATING_SPLIT_WITHOUT_READING&subject=$subject").status,
        )
        val again =
            owner.calculation(house.period).path("warnings").items().single {
                it.path("code").asString() ==
                    "HEATING_SPLIT_WITHOUT_READING"
            }
        assertFalse(again.path("acknowledged").asBoolean())

        val unknown = owner.post("/api/v1/periods/${house.period}/acknowledgements", mapOf("code" to "NOTHING_LIKE_THIS"))
        assertEquals(404, unknown.status)
    }

    @Test
    fun `another account can't see or change a period's calculation, heating or settings`() {
        val owner = accounts.owner("calc-a").client
        val house = owner.house()
        val other = accounts.owner("calc-b").client
        val p = house.period
        assertEquals(404, other.get("/api/v1/periods/$p/calculation").status)
        assertEquals(404, other.get("/api/v1/periods/$p/consumers").status)
        assertEquals(404, other.get("/api/v1/periods/$p/heating").status)
        assertEquals(404, other.get("/api/v1/periods/$p/heating/template").status)
        assertEquals(404, other.put("/api/v1/periods/$p/heating", mapOf("results" to emptyList<Any>()), "\"1\"").status)
        assertEquals(404, other.patch("/api/v1/periods/$p", mapOf("surchargePercent" to "1.00"), "\"0\"").status)
        assertEquals(404, other.post("/api/v1/periods/$p/acknowledgements", mapOf("code" to "X")).status)
    }

    private fun json(node: JsonNode): Map<String, Any?> = node.properties().associate { (k, v) -> k to v.asString() }
}
