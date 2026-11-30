package de.nela.calc.pipeline

import de.nela.calc.model.AllocationKey
import de.nela.calc.model.Consumer
import de.nela.calc.model.KeyType
import de.nela.calc.model.Severity
import de.nela.calc.model.TenancyId
import de.nela.calc.model.UnitId
import de.nela.calc.model.ValueId
import de.nela.calc.support.Fixtures.calculate
import de.nela.calc.support.Fixtures.cost
import de.nela.calc.support.Fixtures.input
import de.nela.calc.support.Fixtures.m
import de.nela.calc.support.Fixtures.tenancy
import de.nela.calc.support.Fixtures.threeUnits
import de.nela.calc.support.Fixtures.unit
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pipeline steps 4 and 5: passable filter and allocation by key (CR-01, CR-02, CA-01). */
class AllocationTest {
    @Test
    fun `a statement line carries everything BR-09 asks for`() {
        val result = calculate(threeUnits(cost("C1", "1240.00", description = "Wasser")))
        val line = result.statement(TenancyId("T1"))!!.lines.single()
        assertEquals(m("1240.00"), line.itemTotal)
        assertEquals(KeyType.LIVING_AREA, line.key)
        assertEquals("Wohnfläche", line.keyLabel)
        assertEquals("m²", line.keyUnit)
        assertEquals(m("72"), line.tenantKeyValue)
        assertEquals(365L, line.tenantDays)
        assertEquals(m("26280"), line.tenantKeyUnits)
        assertEquals(m("76650"), line.totalKeyUnits)
        assertEquals(m("210"), line.totalKeyValue)
        assertEquals(365L, line.periodDays)
        assertEquals(m("425.14"), line.share)
    }

    @Test
    fun `every share has a trace in German`() {
        val units = listOf(unit("W1", "72"), unit("W2", "138"))
        val result =
            calculate(
                input(
                    units,
                    listOf(tenancy("T1", "W1", end = "2027-04-30"), tenancy("T2", "W2")),
                    listOf(cost("C1", "1240.00", description = "Wasser")),
                ),
            )
        assertEquals(
            "Wasser: 1.240,00 € × (72 m² × 120 Tage) / (210 m² × 365 Tage) = 139,77 €",
            result.trace[ValueId("tenancy/T1/cost/C1/share")]?.formula,
        )
        assertNotNull(result.trace[ValueId("unit/W1/vacancy/cost/C1/share")])
        assertNotNull(result.trace[ValueId("tenancy/T1/balance")])
        assertNotNull(result.trace[ValueId("tenancy/T1/prepayments")])
        assertNotNull(result.trace[ValueId("landlord/roundingDifference")])
    }

    @Test
    fun `occupants key counts person-days, a vacant unit with the rule set's persons`() {
        val units = listOf(unit("W1", occupants = 2), unit("W2", occupants = 3))
        val tenancies = listOf(tenancy("T1", "W1"), tenancy("T2", "W2", end = "2027-06-30", occupants = 1))
        val result = calculate(input(units, tenancies, listOf(cost("C1", "365.00", key = AllocationKey.Occupants, description = "Müll"))))
        // T1: 2 × 365 = 730; T2: 1 × 181 = 181; vacancy W2: 1 × 184 = 184; total 1095.
        assertEquals(
            m("243.33"),
            result
                .statement(TenancyId("T1"))!!
                .lines
                .single()
                .share,
        )
        assertEquals(
            m("60.33"),
            result
                .statement(TenancyId("T2"))!!
                .lines
                .single()
                .share,
        )
        assertEquals(m("61.33"), result.landlordSummary.vacancy)
        val line = result.statement(TenancyId("T2"))!!.lines.single()
        assertNull(line.totalKeyValue)
        assertEquals(
            "Müll: 365,00 € × (1 Personen × 181 Tage) / (1.095 Personentage) = 60,33 €",
            result.trace[ValueId("tenancy/T2/cost/C1/share")]?.formula,
        )
    }

    @Test
    fun `consumption key splits by recorded values without days`() {
        val key =
            AllocationKey.Consumption(
                mapOf(
                    Consumer.OfTenancy(TenancyId("T1")) to m("30"),
                    Consumer.OfTenancy(TenancyId("T2")) to m("10"),
                ),
                "m³",
            )
        val result = calculate(threeUnits(cost("C1", "400.00", key = key, description = "Wasser")))
        assertEquals(
            m("300.00"),
            result
                .statement(TenancyId("T1"))!!
                .lines
                .single()
                .share,
        )
        val t3 = result.statement(TenancyId("T3"))!!.lines.single()
        assertEquals(m("0.00"), t3.share, "consumed nothing: the line stays, with 0")
        assertNull(t3.tenantDays)
        assertEquals("Wasser: 400,00 € × 30 m³ / 40 m³ = 300,00 €", result.trace[ValueId("tenancy/T1/cost/C1/share")]?.formula)
    }

    @Test
    fun `consumption for a consumer that doesn't exist is a blocker`() {
        val key =
            AllocationKey.Consumption(
                mapOf(
                    Consumer.OfTenancy(TenancyId("T1")) to m("30"),
                    Consumer.OfTenancy(TenancyId("T9")) to m("5"),
                    Consumer.OfVacancy(UnitId("W1")) to m("1"),
                ),
            )
        val result = calculate(threeUnits(cost("C1", "300.00", key = key)))
        assertEquals(2, result.warnings.count { it.code == "CONSUMPTION_UNKNOWN_CONSUMER" && it.severity == Severity.BLOCKER })
        assertEquals(
            m("300.00"),
            result
                .statement(TenancyId("T1"))!!
                .lines
                .single()
                .share,
        )
    }

    @Test
    fun `vacancy consumption is the landlord's`() {
        val key =
            AllocationKey.Consumption(
                mapOf(Consumer.OfTenancy(TenancyId("T1")) to m("3"), Consumer.OfVacancy(UnitId("W2")) to m("1")),
            )
        val units = listOf(unit("W1"), unit("W2"))
        val result = calculate(input(units, listOf(tenancy("T1", "W1")), listOf(cost("C1", "100.00", key = key))))
        assertEquals(m("25.00"), result.landlordSummary.vacancy)
    }

    @Test
    fun `a key without units is a blocker and the amount stays unallocated`() {
        val result = calculate(threeUnits(cost("C1", "100.00", key = AllocationKey.OwnershipShare)))
        assertEquals(Severity.BLOCKER, result.warnings.single { it.code == "KEY_WITHOUT_UNITS" }.severity)
        assertEquals(m("100.00"), result.landlordSummary.unallocated)
        assertTrue(result.statements.all { it.lines.isEmpty() })
    }

    @Test
    fun `custom and ownership keys use the unit values, units without a value take no part`() {
        val units =
            listOf(
                unit("W1", ownershipShare = "600", customKeys = mapOf("Garten" to "1")),
                unit("W2", ownershipShare = "400"),
            )
        val tenancies = listOf(tenancy("T1", "W1"), tenancy("T2", "W2"))
        val result =
            calculate(
                input(
                    units,
                    tenancies,
                    listOf(
                        cost("C1", "100.00", key = AllocationKey.OwnershipShare),
                        cost("C2", "50.00", key = AllocationKey.Custom("Garten")),
                    ),
                ),
            )
        assertEquals(
            mapOf("C1" to m("60.00"), "C2" to m("50.00")),
            result.statement(TenancyId("T1"))!!.lines.associate {
                it.costId.value to
                    it.share
            },
        )
        assertEquals(mapOf("C1" to m("40.00")), result.statement(TenancyId("T2"))!!.lines.associate { it.costId.value to it.share })
        val garden = result.statement(TenancyId("T1"))!!.lines.single { it.costId.value == "C2" }
        assertEquals("Garten", garden.keyUnit)
        assertEquals(m("1"), garden.totalKeyValue)
    }

    @Test
    fun `items the lease doesn't allow go to the landlord, also their labour share`() {
        val units = listOf(unit("W1", "50"), unit("W2", "50"))
        val tenancies = listOf(tenancy("T1", "W1"), tenancy("T2", "W2", agreed = setOf(de.nela.calc.model.CostCategory.GRUNDSTEUER)))
        val gardening =
            cost(
                "C1",
                "200.00",
                category = de.nela.calc.model.CostCategory.GARTENPFLEGE,
                labour = "100.00",
                labourType = de.nela.calc.model.LabourType.HOUSEHOLD_SERVICES,
            )
        val result = calculate(input(units, tenancies, listOf(gardening)))
        assertEquals(m("100.00"), result.landlordSummary.notAgreed)
        assertTrue(result.statement(TenancyId("T2"))!!.labour.isEmpty())
        assertEquals(
            m("50.00"),
            result
                .statement(TenancyId("T1"))!!
                .labour
                .single()
                .amount,
        )
        assertNotNull(result.trace[ValueId("tenancy/T2/cost/C1/notAgreed")])
        assertNotNull(result.trace[ValueId("tenancy/T1/cost/C1/labour")])
    }
}
