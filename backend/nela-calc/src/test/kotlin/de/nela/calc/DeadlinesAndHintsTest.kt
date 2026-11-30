package de.nela.calc

import de.nela.calc.deadlines.Deadlines
import de.nela.calc.model.Co2Input
import de.nela.calc.model.CostCategory
import de.nela.calc.model.HeatingInput
import de.nela.calc.model.HeatingResult
import de.nela.calc.model.Severity
import de.nela.calc.model.UnitId
import de.nela.calc.rules.RuleSet2027
import de.nela.calc.support.Fixtures.calculate
import de.nela.calc.support.Fixtures.cost
import de.nela.calc.support.Fixtures.d
import de.nela.calc.support.Fixtures.m
import de.nela.calc.support.Fixtures.range
import de.nela.calc.support.Fixtures.threeUnits
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Deadlines (BR-01, BR-02, AC-01) and the hints about tenants' cut rights (BR-06, BR-07). */
class DeadlinesAndHintsTest {
    @Test
    fun `the statement is due at the end of the twelfth month after the period`() {
        assertEquals(d("2028-12-31"), Deadlines.statementDue(range("2027-01-01", "2027-12-31")))
        assertEquals(d("2028-06-30"), Deadlines.statementDue(range("2026-07-01", "2027-06-30")))
        assertEquals(d("2028-02-29"), Deadlines.statementDue(range("2026-03-01", "2027-02-28")), "end of month stays end of month")
        assertEquals(d("2028-03-15"), Deadlines.statementDue(range("2026-03-16", "2027-03-15")))
    }

    @Test
    fun `objection period and reminder dates`() {
        assertEquals(d("2029-03-15"), Deadlines.objectionUntil(d("2028-03-15")))
        assertEquals(listOf(d("2028-09-30"), d("2028-11-30"), d("2028-12-17")), Deadlines.reminderDates(d("2028-12-31")))
    }

    private val heating = HeatingInput(listOf(HeatingResult(UnitId("W1"), heating = m("500.00"))))

    @Test
    fun `missing CO2 data for gas heating gives the 3 percent hint`() {
        val gas = threeUnits(cost("C1", "100.00")).let { it.copy(property = it.property.copy(energySource = "ERDGAS"), heating = heating) }
        val hint = calculate(gas, RuleSet2027).warnings.single { it.code == "CO2_SPLIT_MISSING" }
        assertEquals(Severity.HINT, hint.severity)
        assertEquals("BR-07", hint.rule)
        assertEquals(true, hint.message.contains("Erdgas"))

        val withData = gas.copy(co2 = Co2Input(m("100.00"), m("2000")))
        assertNull(calculate(withData, RuleSet2027).warnings.firstOrNull { it.code == "CO2_SPLIT_MISSING" })
        val heatPump = gas.copy(property = gas.property.copy(energySource = "WAERMEPUMPE"))
        assertNull(calculate(heatPump, RuleSet2027).warnings.firstOrNull { it.code == "CO2_SPLIT_MISSING" })
        val unknownSource = gas.copy(property = gas.property.copy(energySource = null))
        assertNull(calculate(unknownSource, RuleSet2027).warnings.firstOrNull { it.code == "CO2_SPLIT_MISSING" })
        val noHeating = gas.copy(heating = null)
        assertNull(calculate(noHeating, RuleSet2027).warnings.firstOrNull { it.code == "CO2_SPLIT_MISSING" })
    }

    @Test
    fun `heating costs in the cost list also count as heating for the CO2 hint`() {
        val oil =
            threeUnits(cost("C1", "900.00", category = CostCategory.HEIZUNG)).let {
                it.copy(property = it.property.copy(energySource = "HEIZOEL"))
            }
        val codes = calculate(oil, RuleSet2027).warnings.map { it.code }
        assertEquals(true, "CO2_SPLIT_MISSING" in codes && "HEATING_NOT_BY_CONSUMPTION" in codes, codes.toString())
    }

    @Test
    fun `a CO2 split is skipped when the building has no area`() {
        val input =
            threeUnits(cost("C1", "100.00")).let {
                it.copy(property = it.property.copy(totalLivingArea = m("0")), heating = heating, co2 = Co2Input(m("50"), m("100")))
            }
        val result = calculate(input, RuleSet2027)
        assertEquals(true, result.statements.all { it.co2 == null })
        assertEquals(Severity.BLOCKER, result.warnings.single { it.code == "AREA_MISMATCH" }.severity)
    }
}
