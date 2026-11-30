package de.nela.periods

import de.nela.support.ApiIntegrationTest
import de.nela.support.TestClient
import de.nela.support.items
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Build plan Stage 6 exit gate: a property entered through the API shows the same numbers as its
 * reference case. Every reference case with a released rule set is typed in through HTTP, as the
 * wizard does it (property, units, tenancies, period, costs, heating results, CO2 figures, surcharge),
 * and the draft calculation is compared with the expected values of tools/reference-calc, which are
 * computed independently of the engine.
 */
class ReferenceCasesThroughApiIT : ApiIntegrationTest() {
    private val json = JsonMapper.builder().build()
    private val directory = Path.of("../nela-calc/src/test/resources/reference-cases")

    @TestFactory
    fun `every reference case gives the same numbers through the API`(): List<DynamicTest> {
        val cases =
            Files
                .list(directory)
                .use { files -> files.filter { it.toString().endsWith(".json") }.sorted().toList() }
                .map { json.readTree(it.toFile()) }
                .filter { it.path("rules").asString() in setOf("2026", "2027") }
        assertTrue(cases.size >= 30, "expected the released-rule-set cases, found ${cases.size}")
        val owner by lazy { accounts.owner("refcases").client }
        return cases.map { case ->
            DynamicTest.dynamicTest("${case.path("id").asString()}: ${case.path("title").asString()}") { replay(owner, case) }
        }
    }

    private fun replay(
        client: TestClient,
        case: JsonNode,
    ) {
        val label = case.path("id").asString()
        val input = case.path("input")
        val ids = mutableMapOf<String, String>()

        val property = input.path("property")
        val createdProperty =
            client.create(
                "/api/v1/properties",
                buildMap {
                    put("street", "Referenzweg ${label.removePrefix("rc")}")
                    put("postalCode", "04109")
                    put("city", "Leipzig")
                    put("totalLivingArea", property.path("totalLivingArea").asString())
                    property.text("energySource")?.let { put("energySource", it) }
                    property.text("heatingInstalledOn")?.let { put("heatingInstalledOn", it) }
                },
            )
        assertEquals(201, createdProperty.status, "$label: property $createdProperty")
        val propertyId = createdProperty.tree.path("id").asString()

        input.path("units").items().forEach { u ->
            val unit =
                client.create(
                    "/api/v1/properties/$propertyId/units",
                    buildMap {
                        put("name", u.path("name").asString())
                        put("livingArea", u.path("livingArea").asString())
                        put("occupants", u.path("occupants").asInt(1))
                        u.text("ownershipShare")?.let { put("ownershipShare", it) }
                        if (u.has("customKeys")) {
                            put(
                                "customKeys",
                                u.path("customKeys").properties().associate { (k, v) ->
                                    k to v.asString()
                                },
                            )
                        }
                    },
                )
            assertEquals(201, unit.status, "$label: unit $unit")
            ids[u.path("id").asString()] = unit.tree.path("id").asString()
        }

        input.path("tenancies").items().forEach { t ->
            val notAgreed =
                t
                    .path("notAgreed")
                    .items()
                    .map { it.asString() }
                    .toSet()
            val tenancy =
                client.create(
                    "/api/v1/units/${ids.getValue(t.path("unit").asString())}/tenancies",
                    buildMap {
                        put("tenantNames", t.path("tenants").items().map { it.asString() })
                        put("startDate", t.path("start").asString())
                        t.text("end")?.let { put("endDate", it) }
                        if (t.path("occupants").isNumber) put("occupants", t.path("occupants").asInt())
                        put(
                            "prepayments",
                            t.path("prepayments").items().map {
                                mapOf(
                                    "validFrom" to it.path("from").asString(),
                                    "operatingCosts" to it.path("operating").asString(),
                                    "heating" to (it.text("heating") ?: "0.00"),
                                )
                            },
                        )
                        if (notAgreed.isNotEmpty()) put("agreedItems", ALL_CATEGORIES - notAgreed)
                    },
                )
            assertEquals(201, tenancy.status, "$label: tenancy $tenancy")
            ids[t.path("id").asString()] = tenancy.tree.path("id").asString()
        }

        val range = input.path("period")
        val period =
            client.create(
                "/api/v1/properties/$propertyId/periods",
                mapOf("dateFrom" to range[0].asString(), "dateTo" to range[1].asString()),
            )
        assertEquals(201, period.status, "$label: period $period")
        assertEquals(
            case.path("rules").asString(),
            period.tree
                .path("ruleSetVersion")
                .asString()
                .substringBefore('.'),
            "$label: rule set",
        )
        val periodId = period.tree.path("id").asString()

        input.path("costs").items().forEach { c ->
            val cost =
                client.create(
                    "/api/v1/periods/$periodId/costs",
                    buildMap {
                        put("category", c.path("category").asString())
                        put("description", c.path("description").asString())
                        put("amount", c.path("amount").asString())
                        put("passableAmount", c.text("passable") ?: c.path("amount").asString())
                        put("labourAmount", c.text("labour") ?: "0.00")
                        c.text("labourType")?.let { put("labourType", it) }
                        c.text("billedFrom")?.let { put("billedFrom", it) }
                        c.text("billedTo")?.let { put("billedTo", it) }
                        c.path("key").takeIf { it.isObject }?.let { put("key", key(it, ids)) }
                    },
                )
            assertEquals(201, cost.status, "$label: cost ${c.path("id").asString()} $cost")
            ids[c.path("id").asString()] = cost.tree.path("id").asString()
        }

        val heating = input.path("heating")
        if (heating.isObject) {
            val etag = client.get("/api/v1/periods/$periodId/heating").header("ETag")!!
            val saved =
                client.put(
                    "/api/v1/periods/$periodId/heating",
                    mapOf(
                        "provider" to heating.text("provider"),
                        "results" to
                            heating.path("results").items().map { r ->
                                buildMap {
                                    put("unitId", ids.getValue(r.path("unit").asString()))
                                    r.text("tenancy")?.let { put("tenancyId", ids.getValue(it)) }
                                    put("heating", r.path("heating").asString())
                                    put("hotWater", r.text("hotWater") ?: "0.00")
                                }
                            },
                    ),
                    etag,
                )
            assertEquals(200, saved.status, "$label: heating $saved")
        }

        val co2 = input.path("co2")
        val suggestion = input.path("suggestion")
        if (co2.isObject || suggestion.isObject) {
            val etag = client.get("/api/v1/periods/$periodId").header("ETag")!!
            val settings =
                client.patch(
                    "/api/v1/periods/$periodId",
                    buildMap {
                        put("surchargePercent", suggestion.text("surchargePercent")?.let(::decimal2) ?: "0.00")
                        if (co2.isObject) {
                            put("co2Cost", decimal2(co2.path("co2Cost").asString()))
                            put("co2EmissionsKg", decimal2(co2.path("emissionsKg").asString()))
                        }
                    },
                    etag,
                )
            assertEquals(200, settings.status, "$label: settings $settings")
        }

        val calc = client.get("/api/v1/periods/$periodId/calculation")
        assertEquals(200, calc.status, "$label: calculation $calc")
        compare(
            label,
            case.path("expected"),
            calc.tree,
            ids,
            roundToOne =
                suggestion.text("roundTo")?.let { BigDecimal(it).compareTo(BigDecimal.ONE) == 0 } ?: true,
        )
    }

    private fun compare(
        label: String,
        expected: JsonNode,
        actual: JsonNode,
        ids: Map<String, String>,
        roundToOne: Boolean,
    ) {
        val warnings = actual.path("warnings").items()
        if (expected.path("noBlockers").asBoolean(false)) {
            val blockers = warnings.filter { it.path("severity").asString() == "BLOCKER" }
            assertTrue(blockers.isEmpty(), "$label: unexpected blockers $blockers")
        }
        expected.path("warnings").items().forEach { code ->
            assertTrue(warnings.any { it.path("code").asString() == code.asString() }, "$label: warning ${code.asString()} missing")
        }

        val statements = actual.path("statements").items().associateBy { it.path("tenancyId").asString() }
        expected.path("statements").properties().forEach { (ref, e) ->
            val s = statements[ids.getValue(ref)] ?: error("$label: no statement for $ref")
            val at = "$label/$ref"
            e.path("days").takeIf { it.isNumber }?.let { assertEquals(it.asLong(), s.path("days").asLong(), "$at: days") }
            if (e.has("lines")) {
                val wanted = e.path("lines").properties().associate { (k, v) -> ids.getValue(k) to BigDecimal(v.asString()) }
                val got =
                    s.path("lines").items().associate {
                        it.path("costId").asString() to
                            BigDecimal(it.path("share").path("amount").asString())
                    }
                assertEquals(wanted, got, "$at: lines")
            }
            if (e.has("labour")) {
                val wanted = e.path("labour").properties().associate { (k, v) -> ids.getValue(k) to BigDecimal(v.asString()) }
                val got = s.path("labour").items().associate { it.path("costId").asString() to BigDecimal(it.path("amount").asString()) }
                assertEquals(wanted, got, "$at: § 35a labour")
            }
            e.money("heating")?.let {
                assertEquals(
                    it,
                    s
                        .path("heating")
                        .path("total")
                        .path("amount")
                        .money(),
                    "$at: heating",
                )
            }
            e.money("co2Relief")?.let {
                assertEquals(
                    it,
                    s
                        .path("co2")
                        .path("relief")
                        .path("amount")
                        .money(),
                    "$at: CO2 relief",
                )
            }
            e.path("co2Step").takeIf { it.isNumber }?.let { assertEquals(it.asInt(), s.path("co2").path("step").asInt(), "$at: CO2 step") }
            e.money("total")?.let { assertEquals(it, s.path("totalCosts").money(), "$at: total") }
            e.money("prepayments")?.let { assertEquals(it, s.path("prepayments").path("amount").money(), "$at: prepayments") }
            e.money("balance")?.let { assertEquals(it, s.path("balance").path("amount").money(), "$at: balance") }
            // NELA rounds suggestions to whole euros; a case with another rounding step only checks the rest.
            val sug = e.path("suggestion")
            if (sug.isNull) assertTrue(s.path("suggestion").isMissingNode || s.path("suggestion").isNull, "$at: no suggestion expected")
            if (sug.isObject && roundToOne) {
                val got = s.path("suggestion")
                sug.money("operating")?.let { assertEquals(it, got.path("suggestedOperatingCosts").money(), "$at: suggested operating") }
                sug.money("heating")?.let { assertEquals(it, got.path("suggestedHeating").money(), "$at: suggested heating") }
                sug.money("currentOperating")?.let { assertEquals(it, got.path("currentOperatingCosts").money(), "$at: current operating") }
            }
        }

        val landlord = actual.path("landlord")
        expected.path("landlord").properties().forEach { (field, value) ->
            assertEquals(BigDecimal(value.asString()), landlord.path(field).money(), "$label: landlord $field")
        }
        // OD-05: the landlord summary adds up.
        assertEquals(
            landlord.path("totalCosts").money(),
            landlord.path("recoveredFromTenants").money()!! + landlord.path("landlordShare").money()!!,
            "$label: landlord summary adds up",
        )
    }

    private fun key(
        k: JsonNode,
        ids: Map<String, String>,
    ): Map<String, Any> =
        buildMap {
            put("type", k.path("type").asString())
            k.text("name")?.let { put("name", it) }
            if (k.has("values")) {
                put(
                    "values",
                    k.path("values").properties().associate { (consumer, v) ->
                        val id =
                            if (consumer.startsWith(
                                    "vacancy:",
                                )
                            ) {
                                "vacancy:" + ids.getValue(consumer.removePrefix("vacancy:"))
                            } else {
                                ids.getValue(consumer)
                            }
                        id to v.asString()
                    },
                )
            }
        }

    private fun decimal2(text: String): String = BigDecimal(text).setScale(2).toPlainString()

    private fun JsonNode.text(field: String): String? = path(field).takeIf { !it.isMissingNode && !it.isNull }?.asString()

    private fun JsonNode.money(field: String): BigDecimal? = path(field).takeIf { it.isString }?.let { BigDecimal(it.asString()) }

    private fun JsonNode.money(): BigDecimal? = takeIf { it.isString }?.let { BigDecimal(it.asString()) }

    companion object {
        private val ALL_CATEGORIES =
            de.nela.calc.model.CostCategory.entries
                .map { it.name }
                .toSet()
    }
}
