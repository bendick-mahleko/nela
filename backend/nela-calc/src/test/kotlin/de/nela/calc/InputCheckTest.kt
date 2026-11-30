package de.nela.calc

import de.nela.calc.model.AllocationKey
import de.nela.calc.model.CostCategory
import de.nela.calc.model.HeatingInput
import de.nela.calc.model.HeatingResult
import de.nela.calc.model.KeyType
import de.nela.calc.model.LabourType
import de.nela.calc.model.PeriodResult
import de.nela.calc.model.Severity
import de.nela.calc.model.SuggestionOptions
import de.nela.calc.model.TenancyId
import de.nela.calc.model.UnitId
import de.nela.calc.support.Fixtures
import de.nela.calc.support.Fixtures.calculate
import de.nela.calc.support.Fixtures.cost
import de.nela.calc.support.Fixtures.input
import de.nela.calc.support.Fixtures.m
import de.nela.calc.support.Fixtures.range
import de.nela.calc.support.Fixtures.tenancy
import de.nela.calc.support.Fixtures.threeUnits
import de.nela.calc.support.Fixtures.unit
import de.nela.calc.support.TestRules
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pipeline step 1: problems become warnings with their rule; blockers stop finalising, never
 * calculating, so every case here still produces a reconciled result.
 */
class InputCheckTest {
    private fun PeriodResult.severity(code: String): Severity? = warnings.firstOrNull { it.code == code }?.severity

    private fun PeriodResult.reconciles() {
        val l = landlordSummary
        assertEquals(l.totalCosts, l.recoveredFromTenants + l.landlordShare)
        assertTrue(l.roundingDifference.abs() <= m("0.05"), "rounding ${l.roundingDifference}")
    }

    @Test
    fun `a valid input has no warnings`() {
        val result = calculate(threeUnits(cost("C1", "100.00")))
        assertEquals(emptyList(), result.warnings)
        assertTrue(!result.hasBlockers)
    }

    @Test
    fun `period longer than 12 months is a blocker, exactly 12 months is fine`() {
        val long = threeUnits(cost("C1", "100.00")).copy(period = range("2027-01-01", "2028-01-01"))
        assertEquals(Severity.BLOCKER, calculate(long).severity("PERIOD_TOO_LONG"))
        calculate(long).reconciles()
        val shifted = threeUnits(cost("C1", "100.00")).copy(period = range("2027-07-01", "2028-06-30"))
        assertNull(calculate(shifted).severity("PERIOD_TOO_LONG"))
    }

    @Test
    fun `unit areas that don't add up give a hint or a blocker`() {
        val units = listOf(unit("W1", "100"), unit("W2", "100"))
        val tenancies = listOf(tenancy("T1", "W1"), tenancy("T2", "W2"))
        val c = listOf(cost("C1", "100.00"))
        assertNull(calculate(input(units, tenancies, c, totalArea = m("200"))).severity("AREA_MISMATCH"))
        assertEquals(Severity.HINT, calculate(input(units, tenancies, c, totalArea = m("201"))).severity("AREA_MISMATCH"))
        val blocked = calculate(input(units, tenancies, c, totalArea = m("250")))
        assertEquals(Severity.BLOCKER, blocked.severity("AREA_MISMATCH"))
        assertTrue(
            blocked.warnings
                .first()
                .message
                .contains("200 m²"),
            blocked.warnings.first().message,
        )
        assertEquals(Severity.BLOCKER, calculate(input(units, tenancies, c, totalArea = m("0"))).severity("AREA_MISMATCH"))
    }

    @Test
    fun `tenancy problems are blockers`() {
        val units = listOf(unit("W1"), unit("W2"))
        val result =
            calculate(
                input(
                    units,
                    listOf(
                        tenancy("T1", "W1"),
                        tenancy("T2", "W1", start = "2027-06-01"),
                        tenancy("T3", "W9"),
                        tenancy("T4", "W2", start = "2027-05-01", end = "2027-04-01"),
                    ),
                    listOf(cost("C1", "100.00")),
                ),
            )
        assertEquals(Severity.BLOCKER, result.severity("TENANCY_OVERLAP"))
        assertEquals(Severity.BLOCKER, result.severity("TENANCY_UNKNOWN_UNIT"))
        assertEquals(Severity.BLOCKER, result.severity("TENANCY_ENDS_BEFORE_START"))
        assertNull(result.statement(TenancyId("T3")), "no statement for a tenancy without a unit")
        assertNull(result.statement(TenancyId("T4")))
        // The overlapping days count once: T2 gets no day, because T1 runs on.
        assertNull(result.statement(TenancyId("T2")))
        result.reconciles()
    }

    @Test
    fun `cost problems are blockers and the amount is not allocated`() {
        val result =
            calculate(
                threeUnits(
                    cost("C1", "100.00", key = null),
                    cost("C2", "100.00", passable = "150.00"),
                    cost("C3", "100.00", labour = "10.00"),
                    cost("C4", "-5.00"),
                ),
            )
        assertEquals(Severity.BLOCKER, result.severity("COST_WITHOUT_KEY"))
        assertEquals(Severity.BLOCKER, result.severity("COST_INVALID_AMOUNTS"))
        assertEquals(Severity.BLOCKER, result.severity("COST_LABOUR_WITHOUT_TYPE"))
        assertEquals(m("100.00"), result.landlordSummary.unallocated)
        assertTrue(result.statements.all { s -> s.lines.none { it.costId.value == "C1" } })
        assertTrue(result.statements.all { it.labour.isEmpty() }, "labour without type is not listed")
        result.reconciles()
    }

    @Test
    fun `a key the rule set doesn't allow is a blocker`() {
        val rules =
            object : de.nela.calc.rules.RuleSet by TestRules() {
                override val allowedKeys = setOf(KeyType.LIVING_AREA)
            }
        val result = calculate(threeUnits(cost("C1", "100.00", key = AllocationKey.Units)), rules)
        assertEquals(Severity.BLOCKER, result.severity("KEY_NOT_ALLOWED"))
        assertEquals(m("100.00"), result.landlordSummary.unallocated)
    }

    @Test
    fun `heating costs next to imported results are double counted, without them not billed by consumption`() {
        val heatingCost = cost("C1", "900.00", category = CostCategory.HEIZUNG)
        val imported = HeatingInput(listOf(HeatingResult(UnitId("W1"), heating = m("100"))))
        val withImport = calculate(threeUnits(heatingCost).copy(heating = imported))
        assertEquals(Severity.BLOCKER, withImport.severity("HEATING_DOUBLE_COUNTED"))
        assertEquals(m("900.00"), withImport.landlordSummary.unallocated)
        withImport.reconciles()

        val withoutImport = calculate(threeUnits(heatingCost))
        assertEquals(Severity.HINT, withoutImport.severity("HEATING_NOT_BY_CONSUMPTION"))
        val byConsumption =
            cost("C2", "900.00", category = CostCategory.WARMWASSER, key = AllocationKey.Consumption(mapOf()))
        assertNull(calculate(threeUnits(byConsumption)).severity("HEATING_NOT_BY_CONSUMPTION"))
    }

    @Test
    fun `heating results for unknown units or foreign tenancies are blockers`() {
        val heating =
            HeatingInput(
                listOf(
                    HeatingResult(UnitId("W9"), heating = m("100")),
                    HeatingResult(UnitId("W1"), TenancyId("T2"), heating = m("50")),
                ),
            )
        val result = calculate(threeUnits(cost("C1", "100.00")).copy(heating = heating))
        assertEquals(Severity.BLOCKER, result.severity("HEATING_UNKNOWN_UNIT"))
        assertEquals(m("150.00"), result.landlordSummary.unallocated)
        result.reconciles()
    }

    @Test
    fun `surcharge outside 0 to 10 percent is a blocker and is clamped`() {
        val base = threeUnits(cost("C1", "1200.00"))
        val high = calculate(base.copy(suggestion = SuggestionOptions(m("12"))))
        assertEquals(Severity.BLOCKER, high.severity("SURCHARGE_OUT_OF_RANGE"))
        assertEquals(
            m("10"),
            high.statements
                .first()
                .suggestion
                ?.surchargePercent,
        )
        assertEquals(Severity.BLOCKER, calculate(base.copy(suggestion = SuggestionOptions(m("-1")))).severity("SURCHARGE_OUT_OF_RANGE"))
        val zeroStep = calculate(base.copy(suggestion = SuggestionOptions(roundTo = m("0"))))
        assertEquals(Severity.BLOCKER, zeroStep.severity("SURCHARGE_OUT_OF_RANGE"))
        assertTrue(zeroStep.statements.all { it.suggestion != null })
    }

    @Test
    fun `tenancies without prepayments get a hint`() {
        val result =
            calculate(
                input(
                    listOf(unit("W1")),
                    listOf(
                        tenancy("T1", "W1", prepayments = emptyList()),
                        tenancy("T0", "W1", start = "2010-01-01", end = "2019-12-31", prepayments = emptyList()),
                    ),
                    listOf(cost("C1", "100.00")),
                ),
            )
        assertEquals(1, result.warnings.count { it.code == "PREPAYMENTS_MISSING" }, "only tenancies inside the period")
        assertEquals(Severity.HINT, result.severity("PREPAYMENTS_MISSING"))
    }

    @Test
    fun `labour type without labour and labour within passable are valid`() {
        val ok = cost("C1", "100.00", passable = "80.00", labour = "80.00", labourType = LabourType.TRADES)
        assertEquals(emptyList(), calculate(threeUnits(ok)).warnings)
    }

    @Test
    fun `warnings are sorted blockers first and reported once per subject`() {
        val result =
            calculate(
                threeUnits(
                    cost("C2", "1.00", key = null),
                    cost("C1", "1.00", key = null),
                    cost("C3", "1.00", category = CostCategory.VERWALTUNG),
                ),
            )
        assertEquals(listOf("COST_WITHOUT_KEY", "COST_WITHOUT_KEY", "COST_NOT_PASSABLE"), result.warnings.map { it.code })
        assertEquals(listOf("cost/C1", "cost/C2"), result.warnings.take(2).map { it.subject })
        assertEquals("BR-09", result.warnings.first().rule)
        assertTrue(
            result.warnings
                .first()
                .message
                .contains("Kosten C1"),
        )
        assertTrue(Fixtures.Y2027.days == 365L)
    }
}
