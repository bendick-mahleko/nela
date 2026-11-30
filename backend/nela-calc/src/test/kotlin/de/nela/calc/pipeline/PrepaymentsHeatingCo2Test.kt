package de.nela.calc.pipeline

import de.nela.calc.model.Co2Input
import de.nela.calc.model.HeatingInput
import de.nela.calc.model.HeatingResult
import de.nela.calc.model.Severity
import de.nela.calc.model.TenancyId
import de.nela.calc.model.UnitId
import de.nela.calc.model.ValueId
import de.nela.calc.support.FixedCo2Model
import de.nela.calc.support.Fixtures.calculate
import de.nela.calc.support.Fixtures.cost
import de.nela.calc.support.Fixtures.d
import de.nela.calc.support.Fixtures.input
import de.nela.calc.support.Fixtures.m
import de.nela.calc.support.Fixtures.prepayment
import de.nela.calc.support.Fixtures.range
import de.nela.calc.support.Fixtures.tenancy
import de.nela.calc.support.Fixtures.threeUnits
import de.nela.calc.support.Fixtures.unit
import de.nela.calc.support.TestRules
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pipeline steps 6 to 9: heating block, CO2 split, prepayments, balance and suggestions. */
class PrepaymentsHeatingCo2Test {
    @Test
    fun `prepayments count by month, partial months pro rata, changes within a month by days`() {
        val t =
            tenancy(
                "T1",
                "W1",
                prepayments = listOf(prepayment("2027-01-01", "60.00", "40.00"), prepayment("2027-03-16", "90.00", "40.00")),
            )
        val sums = Prepayments.sum(t, range("2027-01-01", "2027-03-31"), Trace())
        // Jan, Feb 60; March 15/31 × 60 + 16/31 × 90 = 29.0323 + 46.4516; heating 3 × 40.
        assertEquals(m("195.48"), sums.operatingCosts)
        assertEquals(m("120.00"), sums.heating)
    }

    @Test
    fun `no prepayment before its first entry`() {
        val t = tenancy("T1", "W1", prepayments = listOf(prepayment("2027-07-01", "100.00")))
        assertEquals(m("600.00"), Prepayments.sum(t, range("2027-01-01", "2027-12-31"), Trace()).operatingCosts)
        assertNull(Prepayments.current(t, d("2027-06-30")))
        assertEquals(m("100.00"), Prepayments.current(t, d("2027-07-01"))?.operatingCosts)
    }

    @Test
    fun `suggested prepayments are rounded to the chosen step`() {
        assertEquals(m("55.00"), Suggestion.monthly(m("641.14"), 365, 365, m("0"), m("5")))
        assertEquals(m("53.43"), Suggestion.monthly(m("641.14"), 365, 365, m("0"), m("0.01")))
        assertEquals(m("59.00"), Suggestion.monthly(m("641.14"), 365, 365, m("10"), m("1")))
        assertEquals(m("107.00"), Suggestion.monthly(m("641.14"), 183, 365, m("0"), m("1")), "half a year counts double")
    }

    @Test
    fun `no suggestion for a tenancy that ends in the period`() {
        val units = listOf(unit("W1"))
        val result = calculate(input(units, listOf(tenancy("T1", "W1", end = "2027-12-31")), listOf(cost("C1", "100.00"))))
        assertNull(result.statement(TenancyId("T1"))!!.suggestion)
        val running = calculate(input(units, listOf(tenancy("T1", "W1", end = "2028-03-31")), listOf(cost("C1", "100.00"))))
        assertEquals(m("8.00"), running.statement(TenancyId("T1"))!!.suggestion?.suggestedOperatingCosts)
    }

    @Test
    fun `balance is the share minus prepayments`() {
        val s = calculate(threeUnits(cost("C1", "1240.00"))).statement(TenancyId("T1"))!!
        assertEquals(m("600.00"), s.prepayments.total)
        assertEquals(m("-174.86"), s.balance)
        assertEquals(s.totalCosts - s.prepayments.total, s.balance)
    }

    @Test
    fun `heating results for a named tenancy, split by days, and for vacancy`() {
        val units = listOf(unit("W1"), unit("W2"))
        val tenancies =
            listOf(
                tenancy("T1", "W1", end = "2027-06-30"),
                tenancy("T2", "W1", start = "2027-07-01"),
                tenancy("T3", "W2", end = "2027-09-30"),
            )
        val heating =
            HeatingInput(
                listOf(
                    HeatingResult(UnitId("W1"), TenancyId("T1"), m("300.00"), m("100.00")),
                    HeatingResult(UnitId("W1"), TenancyId("T2"), m("200.00")),
                    HeatingResult(UnitId("W2"), heating = m("365.00")),
                ),
                provider = "Messdienst",
            )
        val result = calculate(input(units, tenancies, emptyList(), heating = heating))
        val t1 = result.statement(TenancyId("T1"))!!.heating!!
        assertEquals(m("400.00"), t1.total)
        assertEquals("Messdienst", t1.provider)
        assertFalse(t1.splitByDays)
        val t3 = result.statement(TenancyId("T3"))!!.heating!!
        assertEquals(m("273.00"), t3.heating)
        assertTrue(t3.splitByDays)
        assertEquals(m("92.00"), result.landlordSummary.vacancy)
        assertTrue(result.warnings.none { it.code == "HEATING_SPLIT_BY_DAYS" }, "one tenancy plus vacancy is no tenant change")
        assertEquals(m("965.00"), result.landlordSummary.totalCosts)
        assertEquals(result.landlordSummary.totalCosts, result.landlordSummary.recoveredFromTenants + result.landlordSummary.landlordShare)
    }

    @Test
    fun `a heating result for a tenancy outside the period stays unallocated`() {
        val units = listOf(unit("W1"))
        val tenancies = listOf(tenancy("T0", "W1", start = "2015-01-01", end = "2016-12-31"), tenancy("T1", "W1"))
        val heating = HeatingInput(listOf(HeatingResult(UnitId("W1"), TenancyId("T0"), m("80.00"))))
        val result = calculate(input(units, tenancies, emptyList(), heating = heating))
        assertEquals(m("80.00"), result.landlordSummary.unallocated)
        assertNull(result.statement(TenancyId("T1"))!!.heating)
    }

    @Test
    fun `the CO2 model's landlord share relieves tenants in proportion to their heating costs`() {
        val units = listOf(unit("W1"), unit("W2"))
        val tenancies = listOf(tenancy("T1", "W1"), tenancy("T2", "W2"))
        val heating =
            HeatingInput(listOf(HeatingResult(UnitId("W1"), heating = m("600.00")), HeatingResult(UnitId("W2"), heating = m("400.00"))))
        val co2 = Co2Input(co2Cost = m("200.00"), emissionsKg = m("4000"))
        val result = calculate(input(units, tenancies, emptyList(), heating = heating, co2 = co2), TestRules(FixedCo2Model(m("0.4"))))
        val t1 = result.statement(TenancyId("T1"))!!
        assertEquals(m("48.00"), t1.co2?.relief)
        assertEquals(m("552.00"), t1.heatingCosts)
        assertEquals(m("0.4"), t1.co2?.landlordFraction)
        assertEquals("Test: fester Anteil", t1.co2?.model)
        assertEquals(m("80.00"), result.landlordSummary.co2)
        assertEquals(m("0.00"), result.landlordSummary.roundingDifference)
        assertTrue(result.trace.containsKey(ValueId("co2/landlordPart")))
    }

    @Test
    fun `no CO2 split without a model, without data, or without heating costs`() {
        val co2 = Co2Input(m("100.00"), m("1000"))
        val base = threeUnits(cost("C1", "100.00"))
        assertNull(calculate(base.copy(co2 = co2)).statements.first().co2)
        assertNull(calculate(base, TestRules(FixedCo2Model(m("0.5")))).statements.first().co2)
        val noHeating = calculate(base.copy(co2 = co2), TestRules(FixedCo2Model(m("0.5"))))
        assertEquals(Severity.BLOCKER, noHeating.warnings.single { it.code == "CO2_WITHOUT_HEATING" }.severity)
    }
}
