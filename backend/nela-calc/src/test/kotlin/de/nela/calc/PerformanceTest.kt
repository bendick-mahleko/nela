package de.nela.calc

import de.nela.calc.model.AllocationKey
import de.nela.calc.model.CostCategory
import de.nela.calc.model.HeatingInput
import de.nela.calc.model.HeatingResult
import de.nela.calc.model.UnitId
import de.nela.calc.support.Fixtures.cost
import de.nela.calc.support.Fixtures.input
import de.nela.calc.support.Fixtures.m
import de.nela.calc.support.Fixtures.tenancy
import de.nela.calc.support.Fixtures.unit
import de.nela.calc.support.TestRules
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** NF-08 / build plan Stage 2: a statement for 10 units calculates well under 3 s. */
class PerformanceTest {
    @Test
    fun `ten units with tenant changes and forty costs calculate in well under three seconds`() {
        val units = (1..10).map { unit("W$it", (40 + it * 7).toString(), occupants = 1 + it % 4) }
        val tenancies =
            units.flatMap { u ->
                listOf(tenancy("${u.id}-A", u.id.value, end = "2027-05-31"), tenancy("${u.id}-B", u.id.value, start = "2027-07-01"))
            }
        val keys = listOf(AllocationKey.LivingArea, AllocationKey.Units, AllocationKey.Occupants)
        val categories = CostCategory.entries.filterNot { it.isHeating }
        val costs =
            (1..40).map {
                cost(
                    "C$it",
                    "${100 + it * 37}.45",
                    category = categories[it % categories.size],
                    key = keys[it % keys.size],
                )
            }
        val heating = HeatingInput(units.map { HeatingResult(UnitId(it.id.value), heating = m("900.00"), hotWater = m("150.00")) })
        val subject = input(units, tenancies, costs, heating = heating)
        val engine = StatementEngine.create()

        val started = System.nanoTime()
        val result = engine.calculate(subject, TestRules())
        val millis = (System.nanoTime() - started) / 1_000_000

        assertEquals(20, result.statements.size)
        assertTrue(millis < 3000, "took $millis ms")
        println("10 units, 20 tenancies, 40 costs: calculated in $millis ms (cold)")
    }
}
