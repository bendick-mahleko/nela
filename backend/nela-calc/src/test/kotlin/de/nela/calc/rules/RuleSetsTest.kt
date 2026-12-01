package de.nela.calc.rules

import de.nela.calc.model.CostCategory
import de.nela.calc.model.KeyType
import de.nela.calc.support.Fixtures.range
import de.nela.calc.support.TestRules
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

/** Rule-set selection by the period's end date (N4) and the shared defaults. */
class RuleSetsTest {
    private val r2026 = TestRules(version = "2026.1.0", periodsEnding = range("2026-01-01", "2026-12-31"))
    private val r2027 = TestRules(version = "2027.1.0", periodsEnding = range("2027-01-01", "2027-12-31"))

    @Test
    fun `the period's end date picks the rule set`() {
        val sets = RuleSets(listOf(r2026, r2027))
        assertSame(r2027, sets.forPeriod(range("2027-01-01", "2027-12-31")))
        assertSame(r2027, sets.forPeriod(range("2026-07-01", "2027-06-30")), "a July-June period belongs to the year it ends in")
        assertSame(r2026, sets.byVersion("2026.1.0"))
        assertFailsWith<NoRuleSetException> { sets.forPeriod(range("2028-01-01", "2028-12-31")) }
        assertFailsWith<NoRuleSetException> { sets.byVersion("1999.0.0") }
    }

    @Test
    fun `rule sets may not overlap`() {
        val overlapping = TestRules(version = "x", periodsEnding = range("2026-06-01", "2027-05-31"))
        assertFailsWith<IllegalArgumentException> { RuleSets(listOf(r2026, overlapping)) }
    }

    @Test
    fun `labels, units and warning texts`() {
        val rules = TestRules()
        assertEquals("Grundsteuer", rules.categoryLabel(CostCategory.GRUNDSTEUER))
        assertEquals(CostCategory.entries.toSet(), AbstractRuleSet.CATEGORY_LABELS.keys, "every category has a label")
        KeyType.entries.forEach { assertEquals(true, rules.keyLabel(it).isNotBlank()) }
        assertEquals(
            listOf("m²", "Personen", "Einheiten", "MEA", "Garten", "Verbrauchseinheiten", "Verbrauchseinheiten"),
            KeyType.entries.map {
                rules.keyUnit(it, "Garten")
            },
        )
        assertEquals("Anteile", rules.keyUnit(KeyType.CUSTOM))
        assertEquals(
            "Für das Mietverhältnis T1 sind keine Vorauszahlungen erfasst.",
            rules.warningText(
                "PREPAYMENTS_MISSING",
                mapOf("tenancy" to "T1"),
            ),
        )
        assertEquals("UNKNOWN_CODE", rules.warningText("UNKNOWN_CODE", emptyMap()))
        assertEquals(12, rules.maxPeriodMonths)
    }

    @Test
    fun `test rules follow BR-03 and BR-04`() {
        val rules = TestRules()
        val y2027 = range("2027-01-01", "2027-12-31")
        assertEquals(Passability.Passable, rules.passability(CostCategory.SONSTIGE, y2027))
        assertEquals(Passability.NotPassable("BR-04", "COST_NOT_PASSABLE"), rules.passability(CostCategory.VERWALTUNG, y2027))
        assertEquals(Passability.NotPassable("BR-04", "COST_NOT_PASSABLE_CABLE_TV"), rules.passability(CostCategory.KABELFERNSEHEN, y2027))
        assertEquals(Passability.Passable, rules.passability(CostCategory.KABELFERNSEHEN, range("2024-01-01", "2024-06-30")))
        assertEquals(true, CostCategory.HEIZUNG_UND_WARMWASSER.isHeating)
        assertEquals(false, CostCategory.AUFZUG.isHeating)
    }
}
