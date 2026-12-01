package de.nela.calc.rules

import de.nela.calc.model.Co2Input
import de.nela.calc.model.CostCategory
import de.nela.calc.model.KeyType
import de.nela.calc.model.Property
import de.nela.calc.money.Fraction
import de.nela.calc.pipeline.Heating
import de.nela.calc.rules.tables.Json
import de.nela.calc.support.Fixtures.m
import de.nela.calc.support.Fixtures.range
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The released rule sets and their tables (Stage 3): complete, consistent and as the law says. */
class RuleTablesTest {
    @Test
    fun `the registry picks the rule set by the period's end, nothing for 2029 yet`() {
        assertEquals("2026.1.0", NelaRuleSets.all.forPeriod(range("2026-01-01", "2026-12-31")).version)
        assertEquals("2027.1.0", NelaRuleSets.all.forPeriod(range("2026-07-01", "2027-06-30")).version)
        assertEquals("2028.1.0", NelaRuleSets.all.forPeriod(range("2027-07-01", "2028-06-30")).version)
        assertFailsWith<NoRuleSetException> { NelaRuleSets.all.forPeriod(range("2029-01-01", "2029-12-31")) }
    }

    @Test
    fun `features arrive with the 2028 rule set, the released ones keep theirs`() {
        assertEquals(emptySet(), RuleSet2026.features)
        assertEquals(emptySet(), RuleSet2027.features)
        assertEquals(RuleFeature.entries.toSet(), RuleSet2028.features)
        assertTrue(KeyType.METER !in RuleSet2027.allowedKeys)
        assertEquals("Kaltwasser", RuleSet2028.meterTypeLabel(de.nela.calc.model.MeterType.COLD_WATER))
        assertEquals("m³", RuleSet2028.meterUnit(de.nela.calc.model.MeterType.COLD_WATER))
        val split = RuleSet2028.heatingCostSplit ?: error("2028 has the HeizkostenV split")
        assertEquals(BigDecimal("50"), split.minConsumptionPercent)
        assertEquals(BigDecimal("70"), split.maxConsumptionPercent)
        assertEquals(BigDecimal("2.5"), split.hotWaterFactor)
        assertEquals(BigDecimal("10"), split.baseTemperature)
        assertEquals(BigDecimal("32"), split.areaKwhPerM2)
        assertEquals(BigDecimal("10"), split.netCalorificValues["HEIZOEL"])
        assertNull(RuleSet2027.heatingCostSplit)
    }

    @Test
    fun `the half-and-half CO2 split applies to new gas, oil and LPG heating, by days across 1 January 2028`() {
        val model = RuleSet2028.co2Model as Co2HalfSplitModel
        val co2 = Co2Input(m("1000"), m("6300")) // 30 kg/m²/a on 210 m²: step 5, landlord 40 %
        val year = range("2028-01-01", "2028-12-31")
        val gas = { installed: String? ->
            Property(m("210"), energySource = "ERDGAS", heatingInstalledOn = installed?.let(java.time.LocalDate::parse))
        }
        assertEquals(BigDecimal("0.5"), model.split(co2, gas("2027-03-01"), year).landlordFraction)
        assertEquals(BigDecimal("0.40"), model.split(co2, gas("2020-03-01"), year).landlordFraction)
        assertTrue(model.split(co2, gas(null), year).installationDateMissing)
        assertEquals(
            BigDecimal("0.40"),
            model
                .split(
                    co2,
                    Property(m("210"), energySource = "FERNWAERME", heatingInstalledOn = java.time.LocalDate.of(2027, 3, 1)),
                    year,
                ).landlordFraction,
        )
        // 1 Jul 2027 – 30 Jun 2028: 184 days step model (40 %), 182 days half (50 %).
        val across = model.split(co2, gas("2027-03-01"), range("2027-07-01", "2028-06-30"))
        assertEquals(BigDecimal("0.4497267760"), across.landlordFraction)
        assertEquals(5, across.step)
    }

    @ParameterizedTest
    @MethodSource("released")
    fun `every category has a label, an explanation and the right passability`(rules: TableRuleSet) {
        val y = range("2027-01-01", "2027-12-31")
        CostCategory.entries.forEach {
            assertTrue(rules.categoryLabel(it).isNotBlank())
            assertTrue(rules.categoryExplanation(it).length > 30, "explanation for $it")
        }
        val notPassable = CostCategory.entries.filter { rules.passability(it, y) is Passability.NotPassable }.toSet()
        assertEquals(
            setOf(
                CostCategory.INSTANDHALTUNG,
                CostCategory.VERWALTUNG,
                CostCategory.BANKGEBUEHREN,
                CostCategory.RUECKLAGE,
                CostCategory.ABSCHREIBUNG,
                CostCategory.KABELFERNSEHEN,
            ),
            notPassable,
        )
        assertEquals(Passability.NotPassable("BR-04", "COST_NOT_PASSABLE_CABLE_TV"), rules.passability(CostCategory.KABELFERNSEHEN, y))
        assertEquals("COST_OTHER_MUST_BE_NAMED", rules.categoryHint(CostCategory.SONSTIGE))
        assertNull(rules.categoryHint(CostCategory.WASSERVERSORGUNG))
        assertTrue(rules.reviewStatus.startsWith("ENTWURF"), "tables stay drafts until the lawyer signs off")
    }

    @ParameterizedTest
    @MethodSource("released")
    fun `keys, parameters and energy sources`(rules: TableRuleSet) {
        val meterKey = if (RuleFeature.METERS in rules.features) setOf(KeyType.METER) else emptySet()
        assertEquals(KeyType.entries.toSet() - KeyType.METER + meterKey, rules.allowedKeys)
        assertEquals("Wohnfläche", rules.keyLabel(KeyType.LIVING_AREA))
        assertEquals("m²", rules.keyUnit(KeyType.LIVING_AREA))
        assertEquals("Lift", rules.keyUnit(KeyType.CUSTOM, "Lift"))
        assertEquals("Anteile", rules.keyUnit(KeyType.CUSTOM))
        assertEquals(12, rules.maxPeriodMonths)
        assertEquals(m("1"), rules.vacantUnitOccupants)
        assertEquals(m("10"), rules.maxSurchargePercent)
        assertTrue(rules.isCo2Priced("ERDGAS"))
        assertTrue(rules.isCo2Priced("FERNWAERME"))
        assertFalse(rules.isCo2Priced("WAERMEPUMPE"))
        assertFalse(rules.isCo2Priced("UNBEKANNT"))
        assertFalse(rules.isCo2Priced(null))
        assertEquals("Heizöl", rules.energySourceLabel("HEIZOEL"))
        assertEquals("XY", rules.energySourceLabel("XY"))
    }

    @ParameterizedTest
    @MethodSource("released")
    fun `CO2 steps follow the annex of the CO2KostAufG`(rules: TableRuleSet) {
        val model = rules.co2Model as? Co2StepModel ?: (rules.co2Model as Co2HalfSplitModel).steps
        val property = Property(m("100"))
        val year = range("2027-01-01", "2027-12-31")
        val expected =
            listOf(
                "0" to "0",
                "11.99" to "0",
                "12" to "0.10",
                "17" to "0.20",
                "22" to "0.30",
                "27" to "0.40",
                "32" to "0.50",
                "37" to "0.60",
                "42" to "0.70",
                "47" to "0.80",
                "51.99" to "0.80",
                "52" to "0.95",
                "300" to "0.95",
            )
        expected.forEach { (kg, share) ->
            val split = model.split(Co2Input(m("100"), m(kg) * m("100")), property, year)
            assertEquals(m(share), split.landlordFraction, "$kg kg/m²/a")
        }
        val split = model.split(Co2Input(m("1"), m("2450")), property, year)
        assertEquals(4, split.step)
        assertEquals(m("24.50"), split.emissionsPerM2)
        assertEquals("Stufenmodell, Stufe 4 (22 bis < 27 kg CO2/m²/a)", split.model)
        assertEquals("Stufenmodell, Stufe 10 (ab 52 kg CO2/m²/a)", model.split(Co2Input(m("1"), m("9999")), property, year).model)
    }

    @ParameterizedTest
    @MethodSource("released")
    fun `degree days add up to 1000 per mille over a year`(rules: TableRuleSet) {
        val perMonth = assertNotNullList(rules.heatingDegreeDays)
        assertEquals(12, perMonth.size)
        assertEquals(Fraction.of(1000, 1), perMonth.fold(Fraction.ZERO) { acc, f -> acc + f })
        assertEquals(Fraction.of(1000, 1), Heating.weight(listOf(range("2027-01-01", "2027-12-31")), perMonth))
        assertEquals(Fraction.of(1000, 1), Heating.weight(listOf(range("2028-01-01", "2028-12-31")), perMonth), "leap years too")
        assertEquals(Fraction.of(450, 1), Heating.weight(listOf(range("2027-01-01", "2027-03-31")), perMonth))
    }

    @ParameterizedTest
    @MethodSource("released")
    fun `every warning the engine can raise has a German text`(rules: TableRuleSet) {
        // A feature's codes are raised only under rule sets that have the feature (released tables are never edited).
        val withoutFeatures =
            RuleFeature.entries
                .filter { it !in rules.features }
                .flatMap { it.warningCodes }
                .toSet()
        val codes = engineWarningCodes() + catalogueCodes(rules) - withoutFeatures
        assertTrue(codes.size >= 20, "found only $codes")
        assertEquals(emptySet(), codes - rules.warningCodes, "codes without text in rule set ${rules.version}")
        assertEquals(emptySet(), codes - AbstractRuleSet.WARNING_TEXTS.keys, "codes without default text")
        assertEquals(
            "Für das Mietverhältnis T9 sind keine Vorauszahlungen erfasst.",
            rules.warningText(
                "PREPAYMENTS_MISSING",
                mapOf("tenancy" to "T9"),
            ),
        )
        assertEquals("NO_SUCH_CODE", rules.warningText("NO_SUCH_CODE", emptyMap()))
    }

    @Test
    fun `the CO2 step model refuses broken tables and a building without area`() {
        val step = { n: Int, from: String, to: String? -> Co2StepModel.Step(n, m(from), to?.let(::m), BigDecimal.ZERO) }
        assertFailsWith<IllegalArgumentException> { Co2StepModel(emptyList()) }
        assertFailsWith<IllegalArgumentException> { Co2StepModel(listOf(step(1, "0", "12"), step(2, "13", null))) }
        assertFailsWith<IllegalArgumentException> { Co2StepModel(listOf(step(1, "0", "12"))) }
        val model = Co2StepModel(listOf(step(1, "0", null)))
        assertFailsWith<IllegalArgumentException> {
            model.split(
                Co2Input(m("1"), m("1")),
                Property(m("0")),
                range("2027-01-01", "2027-12-31"),
            )
        }
    }

    @Test
    fun `the JSON reader reads the table subset of JSON exactly and strictly`() {
        assertEquals(
            mapOf("a" to listOf(BigDecimal("1.50"), BigDecimal("-2E+3"), true, false, null), "b" to "x\"\\/\b\u000C\n\r\tä€"),
            Json.parse(""" { "a": [1.50, -2E+3, true, false, null], "b": "x\"\\\/\b\f\n\r\tä€" } """),
        )
        assertEquals(emptyMap<String, Any?>(), Json.parse("{}"))
        assertEquals(emptyList<Any?>(), Json.parse("[ ]"))
        listOf(
            "",
            "{",
            """{"a":1,"a":2}""",
            """{"a":1} x""",
            "[01]",
            "[1.]",
            """["a""",
            "[\"\u0001\"]",
            """["\x"]""",
            """["\u12"]""",
            """["\uzzzz"]""",
            "[tru]",
            "{1:2}",
            """{"a" 1}""",
            "[1 2]",
            """{"a":1 "b":2}""",
            "@",
        ).forEach { bad -> assertFailsWith<IllegalArgumentException>("should reject: $bad") { Json.parse(bad) } }
    }

    private fun assertNotNullList(list: List<Fraction>?): List<Fraction> = list ?: error("rule set has no degree days")

    companion object {
        @JvmStatic
        fun released(): List<TableRuleSet> = listOf(RuleSet2026, RuleSet2027, RuleSet2028)

        /** Codes passed to warnings.blocker/hint in the engine's source. */
        fun engineWarningCodes(): Set<String> {
            val pattern = Regex("""warnings\.(?:blocker|hint)\(\s*"([A-Z0-9_]+)"""")
            return Files.walk(Path.of("src/main/kotlin")).use { paths ->
                paths
                    .filter { it.toString().endsWith(".kt") }
                    .toList()
                    .flatMap { file -> pattern.findAll(Files.readString(file)).map { it.groupValues[1] }.toList() }
                    .toSet()
            }
        }

        fun catalogueCodes(rules: RuleSet): Set<String> {
            val y = range("2027-01-01", "2027-12-31")
            return CostCategory.entries
                .flatMap { listOfNotNull((rules.passability(it, y) as? Passability.NotPassable)?.reason, rules.categoryHint(it)) }
                .toSet()
        }
    }
}
