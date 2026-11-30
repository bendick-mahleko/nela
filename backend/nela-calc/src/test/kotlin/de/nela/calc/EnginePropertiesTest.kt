package de.nela.calc

import de.nela.calc.model.AllocationKey
import de.nela.calc.model.Consumer
import de.nela.calc.model.Cost
import de.nela.calc.model.CostCategory
import de.nela.calc.model.CostId
import de.nela.calc.model.HeatingInput
import de.nela.calc.model.HeatingResult
import de.nela.calc.model.LabourType
import de.nela.calc.model.PeriodInput
import de.nela.calc.model.PeriodResult
import de.nela.calc.model.Prepayment
import de.nela.calc.model.Property
import de.nela.calc.model.RentalUnit
import de.nela.calc.model.Tenancy
import de.nela.calc.model.TenancyId
import de.nela.calc.model.UnitId
import de.nela.calc.money.Amounts
import de.nela.calc.support.TestRules
import de.nela.calc.time.DateRange
import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.arbitrary
import io.kotest.property.checkAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Invariants on random inputs (Software Design §10, Kotest property testing): shares plus the
 * landlord part equal the total costs; no negative shares; the result doesn't depend on the order
 * of the input; the same input always gives the same output.
 */
class EnginePropertiesTest {
    private val engine = StatementEngine.create()
    private val rules = TestRules()
    private val config = PropTestConfig(iterations = 400)

    @Test
    fun `shares plus landlord part equal total costs, rounding stays within half a cent per line`() =
        forAll { input, result ->
            val l = result.landlordSummary
            assertEquals(l.totalCosts, l.recoveredFromTenants + l.landlordShare)
            assertEquals(Amounts.sumCents(result.statements.map { it.totalCosts }), l.recoveredFromTenants)
            val roundedTerms = input.costs.size * (input.units.size + input.tenancies.size + 2) + (input.heating?.results?.size ?: 0) * 8
            val bound = BigDecimal("0.005") * roundedTerms.toBigDecimal()
            assertTrue(l.roundingDifference.abs() <= bound, "rounding ${l.roundingDifference} > $bound")
        }

    @Test
    fun `no negative shares and no line above its item total`() =
        forAll { _, result ->
            result.statements.forEach { s ->
                s.lines.forEach { line ->
                    assertTrue(line.share.signum() >= 0, "negative share $line")
                    assertTrue(line.share <= line.itemTotal, "share above item total $line")
                }
                s.labour.forEach { assertTrue(it.amount.signum() >= 0) }
                assertTrue(s.prepayments.total.signum() >= 0)
                assertTrue((s.heating?.total ?: BigDecimal.ZERO).signum() >= 0)
                assertEquals(Amounts.sumCents(s.lines.map { it.share }) + s.heatingCosts, s.totalCosts)
                assertEquals(s.totalCosts - s.prepayments.total, s.balance)
            }
            val l = result.landlordSummary
            listOf(l.vacancy, l.nonPassable, l.notAgreed, l.unallocated, l.co2).forEach { assertTrue(it.signum() >= 0) }
        }

    @Test
    fun `the result does not depend on the order of the input`() =
        forAll { input, result ->
            val shuffled =
                input.copy(
                    units = input.units.shuffled(Random(1)),
                    tenancies = input.tenancies.shuffled(Random(2)),
                    costs = input.costs.shuffled(Random(3)),
                    heating = input.heating?.let { it.copy(results = it.results.shuffled(Random(4))) },
                )
            assertEquals(result, engine.calculate(shuffled, rules))
        }

    @Test
    fun `the same input always gives the same output`() =
        forAll { input, result ->
            assertEquals(result, engine.calculate(input, rules))
        }

    // Returns Unit on purpose: JUnit silently skips test methods that return a value.
    private fun forAll(check: (PeriodInput, PeriodResult) -> Unit) {
        runBlocking {
            checkAll(config, inputs) { input -> check(input, engine.calculate(input, rules)) }
        }
    }

    companion object {
        private val inputs = arbitrary { rs -> RandomInputs(rs.random).input() }
    }
}

/** Random but plausible buildings: 1–10 units, tenant changes, vacancy, every key, mixed receipts. */
internal class RandomInputs(
    private val r: Random,
) {
    private val periods =
        listOf(
            DateRange(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 12, 31)),
            DateRange(LocalDate.of(2028, 1, 1), LocalDate.of(2028, 12, 31)),
            DateRange(LocalDate.of(2027, 7, 1), LocalDate.of(2028, 6, 30)),
        )

    fun input(): PeriodInput {
        val period = periods.random(r)
        val units = (1..r.nextInt(1, 11)).map { unit(it) }
        val tenancies = units.flatMap { tenancies(it, period) }
        val costs = (1..r.nextInt(1, 13)).map { cost(it, period, tenancies, units) }
        val heating =
            if (r.nextInt(3) == 0) {
                HeatingInput(units.map { HeatingResult(it.id, heating = money(3000), hotWater = money(800)) })
            } else {
                null
            }
        return PeriodInput(
            property = Property(units.fold(BigDecimal.ZERO) { acc, u -> acc + u.livingArea }),
            units = units,
            tenancies = tenancies,
            costs = if (heating != null) costs.filterNot { it.category.isHeating } else costs,
            heating = heating,
            period = period,
        )
    }

    private fun unit(i: Int) =
        RentalUnit(
            id = UnitId("W$i"),
            name = "Wohnung $i",
            livingArea = BigDecimal(r.nextInt(2000, 15001)).movePointLeft(2),
            occupants = r.nextInt(1, 6),
            ownershipShare = BigDecimal(r.nextInt(1, 1000)),
            customKeys = mapOf("Garten" to BigDecimal(r.nextInt(0, 2))),
        )

    private fun tenancies(
        unit: RentalUnit,
        period: DateRange,
    ): List<Tenancy> {
        val result = mutableListOf<Tenancy>()
        var start = period.start.minusDays(r.nextLong(0, 800))
        repeat(r.nextInt(0, 4)) { i ->
            val last = i == 2 || r.nextInt(3) == 0
            val end = if (last && r.nextBoolean()) null else start.plusDays(r.nextLong(20, 300))
            result +=
                Tenancy(
                    id = TenancyId("${unit.id}-T$i"),
                    unitId = unit.id,
                    tenantNames = listOf("Mieter $i"),
                    start = start,
                    end = end,
                    occupants = if (r.nextBoolean()) r.nextInt(1, 6) else null,
                    prepayments = prepayments(start),
                    agreedCategories = if (r.nextInt(4) == 0) CostCategory.entries.filter { r.nextBoolean() }.toSet() else null,
                )
            if (end == null || last) return result
            start = end.plusDays(r.nextLong(1, 60))
        }
        return result
    }

    private fun prepayments(start: LocalDate): List<Prepayment> =
        (0 until r.nextInt(0, 3)).map { i -> Prepayment(start.plusDays(i * r.nextLong(0, 200)), money(300), money(150)) }

    private fun cost(
        i: Int,
        period: DateRange,
        tenancies: List<Tenancy>,
        units: List<RentalUnit>,
    ): Cost {
        val amount = money(6000)
        val passable = if (r.nextInt(4) == 0) amount * BigDecimal(r.nextInt(0, 101)).movePointLeft(2) else amount
        val passableCents = Amounts.cents(passable)
        val labour =
            if (r.nextInt(3) ==
                0
            ) {
                Amounts.cents(passableCents * BigDecimal(r.nextInt(0, 101)).movePointLeft(2))
            } else {
                BigDecimal.ZERO
            }
        val billed = if (r.nextInt(3) == 0) period.start.plusDays(r.nextLong(-200, 200)) else null
        return Cost(
            id = CostId("C$i"),
            category = CostCategory.entries.random(r),
            description = "Kosten $i",
            amount = amount,
            passableAmount = passableCents,
            labourAmount = labour,
            labourType = if (labour.signum() > 0) LabourType.entries.random(r) else null,
            billedFrom = billed,
            billedTo = billed?.plusDays(r.nextLong(30, 400)),
            key = key(tenancies, units),
        )
    }

    private fun key(
        tenancies: List<Tenancy>,
        units: List<RentalUnit>,
    ): AllocationKey? =
        when (r.nextInt(8)) {
            0 -> {
                AllocationKey.Units
            }

            1 -> {
                AllocationKey.Occupants
            }

            2 -> {
                AllocationKey.OwnershipShare
            }

            3 -> {
                AllocationKey.Custom("Garten")
            }

            4 -> {
                AllocationKey.Consumption(
                    (tenancies.map { Consumer.OfTenancy(it.id) } + units.map { Consumer.OfVacancy(it.id) })
                        .filter { r.nextBoolean() }
                        .associateWith { BigDecimal(r.nextInt(0, 500)) },
                )
            }

            5 -> {
                if (r.nextInt(4) == 0) null else AllocationKey.LivingArea
            }

            else -> {
                AllocationKey.LivingArea
            }
        }

    private fun money(max: Int): BigDecimal = BigDecimal(r.nextLong(0, max * 100L + 1)).movePointLeft(2)
}
