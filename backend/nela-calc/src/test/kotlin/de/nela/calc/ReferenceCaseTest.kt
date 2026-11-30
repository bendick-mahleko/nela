package de.nela.calc

import de.nela.calc.model.PeriodResult
import de.nela.calc.model.Severity
import de.nela.calc.model.TenancyId
import de.nela.calc.model.ValueId
import de.nela.calc.rules.NelaRuleSets
import de.nela.calc.support.ReferenceCase
import de.nela.calc.support.ReferenceCases
import de.nela.calc.support.TestRules
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.JsonNode
import java.math.BigDecimal
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The release gate (Software Design §10): every reference case matches to the cent. Build plan
 * Stage 2 needs the first 10 cases; Stage 3 grows the suite to 30+ and adds the lawyer's check.
 */
class ReferenceCaseTest {
    private val engine = StatementEngine.create()

    @TestFactory
    fun `every reference case matches to the cent`(): List<DynamicTest> {
        val cases = ReferenceCases.all()
        assertTrue(cases.size >= 30, "Stage 3 needs at least 30 reference cases, found ${cases.size}")
        return cases.map { case -> DynamicTest.dynamicTest("${case.id}: ${case.title}") { verify(case) } }
    }

    private fun verify(case: ReferenceCase) {
        val rules =
            when (case.rules) {
                "test" -> {
                    TestRules()
                }

                else -> {
                    NelaRuleSets.all.forPeriod(case.input.period).also {
                        assertEquals(case.rules, it.version.substringBefore('.'), "${case.id}: rule set")
                    }
                }
            }
        val result = engine.calculate(case.input, rules)
        val expected = case.expected
        val label = case.id

        if (expected.path("noBlockers").asBoolean(false)) {
            val blockers = result.warnings.filter { it.severity == Severity.BLOCKER }
            assertTrue(blockers.isEmpty(), "$label: unexpected blockers $blockers")
        }
        expected.path("warnings").forEach { code ->
            assertTrue(
                result.warnings.any { it.code == code.asString() },
                "$label: warning ${code.asString()} missing in ${result.warnings}",
            )
        }
        expected.path("trace").properties().forEach { (id, value) ->
            val entry = assertNotNull(result.trace[ValueId(id)], "$label: trace $id missing")
            assertEquals(BigDecimal(value.asString()), entry.value, "$label: trace $id")
        }
        expected.path("statements").properties().forEach { (tenancy, e) -> verifyStatement(label, result, tenancy, e) }
        verifyLandlord(label, result, expected.path("landlord"))
    }

    private fun verifyStatement(
        label: String,
        result: PeriodResult,
        tenancy: String,
        e: JsonNode,
    ) {
        val s = assertNotNull(result.statement(TenancyId(tenancy)), "$label: no statement for $tenancy")
        val at = "$label/$tenancy"
        e.path("days").takeIf { it.isNumber }?.let { assertEquals(it.asLong(), s.billedRange.days, "$at: days") }
        if (e.has("lines")) {
            val expectedLines = e.path("lines").properties().associate { (k, v) -> k to BigDecimal(v.asString()) }
            assertEquals(expectedLines, s.lines.associate { it.costId.value to it.share }, "$at: lines")
        }
        if (e.has("labour")) {
            val expectedLabour = e.path("labour").properties().associate { (k, v) -> k to BigDecimal(v.asString()) }
            assertEquals(expectedLabour, s.labour.associate { it.costId.value to it.amount }, "$at: § 35a labour")
        }
        money(e, "heating")?.let { assertEquals(it, s.heating?.total, "$at: heating") }
        money(e, "co2Relief")?.let { assertEquals(it, s.co2?.relief, "$at: CO2 relief") }
        e.path("co2Step").takeIf { it.isNumber }?.let { assertEquals(it.asInt(), s.co2?.step, "$at: CO2 step") }
        money(e, "total")?.let { assertEquals(it, s.totalCosts, "$at: total") }
        money(e, "prepayments")?.let { assertEquals(it, s.prepayments.total, "$at: prepayments") }
        money(e, "balance")?.let { assertEquals(it, s.balance, "$at: balance") }
        if (e.has("suggestion")) {
            val sug = e.path("suggestion")
            if (sug.isNull) {
                assertNull(s.suggestion, "$at: no suggestion expected")
            } else {
                val actual = assertNotNull(s.suggestion, "$at: suggestion missing")
                money(sug, "operating")?.let { assertEquals(it, actual.suggestedOperatingCosts, "$at: suggested operating") }
                money(sug, "heating")?.let { assertEquals(it, actual.suggestedHeating, "$at: suggested heating") }
                money(sug, "currentOperating")?.let { assertEquals(it, actual.currentOperatingCosts, "$at: current operating") }
            }
        }
    }

    private fun verifyLandlord(
        label: String,
        result: PeriodResult,
        e: JsonNode,
    ) {
        if (e.isMissingNode) return
        val l = result.landlordSummary
        val actual =
            mapOf(
                "totalCosts" to l.totalCosts,
                "recoveredFromTenants" to l.recoveredFromTenants,
                "vacancy" to l.vacancy,
                "nonPassable" to l.nonPassable,
                "notAgreed" to l.notAgreed,
                "unallocated" to l.unallocated,
                "co2" to l.co2,
                "roundingDifference" to l.roundingDifference,
            )
        e.properties().forEach { (field, value) -> assertEquals(BigDecimal(value.asString()), actual[field], "$label: landlord $field") }
    }

    private fun money(
        node: JsonNode,
        field: String,
    ): BigDecimal? = node.path(field).takeIf { it.isString }?.let { BigDecimal(it.asString()) }
}
