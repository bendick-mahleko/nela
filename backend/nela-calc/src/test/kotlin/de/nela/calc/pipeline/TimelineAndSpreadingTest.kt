package de.nela.calc.pipeline

import de.nela.calc.model.CostCategory
import de.nela.calc.model.TenancyId
import de.nela.calc.model.UnitId
import de.nela.calc.support.Fixtures
import de.nela.calc.support.Fixtures.cost
import de.nela.calc.support.Fixtures.input
import de.nela.calc.support.Fixtures.m
import de.nela.calc.support.Fixtures.range
import de.nela.calc.support.Fixtures.tenancy
import de.nela.calc.support.Fixtures.unit
import de.nela.calc.support.TestRules
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pipeline steps 2 (occupancy timeline) and 3 (spreading costs into the period). */
class TimelineAndSpreadingTest {
    private val year = Fixtures.Y2027

    @Test
    fun `timeline splits a unit into tenancies and vacancy, covering every day`() {
        val timeline =
            Timeline.build(
                input(
                    listOf(unit("W2"), unit("W1")),
                    listOf(
                        tenancy("T2", "W1", start = "2027-06-01"),
                        tenancy("T1", "W1", end = "2027-04-30"),
                        tenancy("T9", "W1", start = "2015-01-01", end = "2016-12-31"),
                    ),
                    emptyList(),
                ),
            )
        assertEquals(listOf("T1", "T2"), timeline.tenancies.map { it.tenancy.id.value })
        assertEquals(listOf(120L, 214L), timeline.tenancies.map { it.days })
        val vacancyW1 = timeline.vacancy(UnitId("W1"))!!
        assertEquals(listOf(range("2027-05-01", "2027-05-31")), vacancyW1.ranges)
        assertEquals(365L, timeline.vacancy(UnitId("W2"))!!.days, "a unit without tenancies is vacant all year")
        assertEquals(listOf("W1", "W1", "W1"), timeline.ofUnit(UnitId("W1")).map { it.unit.id.value })
        assertNull(timeline.tenancy(TenancyId("T9")))
        assertEquals(4, timeline.parties.size)
    }

    @Test
    fun `overlapping tenancies are clipped so no day counts twice`() {
        val timeline =
            Timeline.build(
                input(
                    listOf(unit("W1")),
                    listOf(tenancy("T1", "W1", end = "2027-06-30"), tenancy("T2", "W1", start = "2027-06-01")),
                    emptyList(),
                ),
            )
        assertEquals(listOf(range("2027-01-01", "2027-06-30"), range("2027-07-01", "2027-12-31")), timeline.tenancies.map { it.range })
        assertNull(timeline.vacancy(UnitId("W1")))
    }

    @Test
    fun `gaps of a period`() {
        assertEquals(listOf(year), Timeline.gaps(year, emptyList()))
        assertEquals(emptyList(), Timeline.gaps(year, listOf(year)))
        assertEquals(
            listOf(range("2027-01-01", "2027-01-31"), range("2027-12-01", "2027-12-31")),
            Timeline.gaps(year, listOf(range("2027-02-01", "2027-11-30"))),
        )
    }

    @Test
    fun `costs are spread by days into the period`() {
        val warnings = Warnings(TestRules())
        val trace = Trace()
        val inside = CostSpreading.spread(cost("C1", "100.00"), year, warnings, trace)
        assertEquals(m("100.0000"), inside.amount)
        assertEquals(year, inside.range)

        val insurance =
            CostSpreading.spread(
                cost("C2", "1200.00", passable = "1000.00", labour = "365.00", billedFrom = "2027-07-01", billedTo = "2028-06-30"),
                year,
                warnings,
                trace,
            )
        assertEquals(m("603.2787"), insurance.amount)
        assertEquals(m("502.7322"), insurance.passable)
        assertEquals(m("183.4973"), insurance.labour)
        assertEquals(m("100.5465"), insurance.nonPassable)
        assertTrue(trace.entries().keys.any { it.value == "cost/C2/periodAmount" })

        val outside = CostSpreading.spread(cost("C3", "50.00", billedFrom = "2026-01-01", billedTo = "2026-12-31"), year, warnings, trace)
        assertNull(outside.range)
        assertEquals(m("0.0000"), outside.amount)
        assertEquals(listOf("COST_OUTSIDE_PERIOD"), warnings.sorted().map { it.code })
    }

    @Test
    fun `invalid amounts are clamped for calculating`() {
        val spread =
            CostSpreading.spread(
                cost("C1", "100.00", passable = "150.00", labour = "200.00"),
                year,
                Warnings(TestRules()),
                Trace(),
            )
        assertEquals(m("100.0000"), spread.passable)
        assertEquals(m("100.0000"), spread.labour)
        val negative = CostSpreading.spread(cost("C2", "-10.00", category = CostCategory.HAUSWART), year, Warnings(TestRules()), Trace())
        assertEquals(m("0.0000"), negative.amount)
    }

    @Test
    fun `an incomplete billing period counts as the statement period`() {
        val c = cost("C1", "100.00", billedFrom = "2027-07-01")
        assertNull(c.billingPeriod)
        assertNull(cost("C2", "1.00", billedFrom = "2027-07-01", billedTo = "2027-06-30").billingPeriod)
    }
}
