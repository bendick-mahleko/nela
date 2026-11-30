package de.nela.calc

import de.nela.calc.model.PeriodResult
import de.nela.calc.rules.NelaRuleSets
import de.nela.calc.rules.RuleSet
import de.nela.calc.support.ReferenceCase
import de.nela.calc.support.ReferenceCases
import de.nela.calc.support.TestRules
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.fail

/**
 * NF-12, design decision N5: a finalised statement recalculates identically years later. Every
 * reference case's complete result (numbers, warning texts, trace formulas) is stored as a text
 * snapshot; any change to an existing output fails the build. A deliberate change (a new rule-set
 * version, never an edit of an old one) updates the snapshots with
 * `./gradlew :nela-calc:test -Pnela.updateSnapshots=true` and is reviewed in the diff.
 */
class ReproducibilityTest {
    private val engine = StatementEngine.create()
    private val snapshots: Path = Path.of("src/test/resources/result-snapshots")
    private val update = System.getProperty("nela.updateSnapshots") == "true"

    @TestFactory
    fun `every reference case reproduces its stored result`(): List<DynamicTest> =
        ReferenceCases.all().map { case -> DynamicTest.dynamicTest(case.id) { verify(case) } }

    private fun verify(case: ReferenceCase) {
        val rules = rulesFor(case)
        val result = engine.calculate(case.input, rules)

        // The recorded rule-set version alone finds the same rules again (what a stored snapshot keeps).
        if (case.rules != "test") {
            val again = engine.calculate(case.input, NelaRuleSets.all.byVersion(result.ruleSetVersion))
            assertEquals(result, again, "${case.id}: recalculation by recorded version differs")
        }

        val rendered = render(result)
        val file = snapshots.resolve("${case.id}.txt")
        if (update || !Files.exists(file)) {
            Files.createDirectories(snapshots)
            Files.writeString(file, rendered)
            if (!update) fail("${case.id}: snapshot was missing and has been written; review and commit it")
            return
        }
        assertEquals(Files.readString(file).replace("\r\n", "\n"), rendered, "${case.id}: result differs from its stored snapshot")
    }

    private fun rulesFor(case: ReferenceCase): RuleSet =
        if (case.rules ==
            "test"
        ) {
            TestRules()
        } else {
            NelaRuleSets.all.forPeriod(case.input.period)
        }

    companion object {
        /** A stable, readable text form of a result: one fact per line, in the engine's own order. */
        fun render(result: PeriodResult): String =
            buildString {
                appendLine("ruleSet ${result.ruleSetVersion}, engine ${result.engineVersion}")
                result.statements.forEach { s ->
                    appendLine("statement ${s.tenancyId} unit ${s.unitId} ${s.billedRange} (${s.billedRange.days} days) ${s.tenantNames}")
                    s.lines.forEach {
                        appendLine(
                            "  line ${it.costId} ${it.category} '${it.description}' item ${it.itemTotal} key ${it.key} " +
                                "${it.tenantKeyValue}×${it.tenantDays} = ${it.tenantKeyUnits} of ${it.totalKeyUnits} (${it.totalKeyValue}) -> ${it.share}",
                        )
                    }
                    s.heating?.let {
                        appendLine(
                            "  heating ${it.heating} + ${it.hotWater} = ${it.total} split=${it.splitByDays} provider=${it.provider}",
                        )
                    }
                    s.co2?.let {
                        appendLine(
                            "  co2 step ${it.step} ${it.emissionsPerM2} kg/m² landlord ${it.landlordFraction} relief ${it.relief} '${it.model}'",
                        )
                    }
                    appendLine("  operating ${s.operatingCosts} heating ${s.heatingCosts} total ${s.totalCosts}")
                    appendLine(
                        "  prepayments ${s.prepayments.operatingCosts} + ${s.prepayments.heating} = ${s.prepayments.total} balance ${s.balance}",
                    )
                    s.labour.forEach { appendLine("  labour ${it.costId} ${it.type} ${it.amount}") }
                    s.suggestion?.let {
                        appendLine(
                            "  suggestion ${it.currentOperatingCosts}/${it.currentHeating} -> ${it.suggestedOperatingCosts}/${it.suggestedHeating} (+${it.surchargePercent} %)",
                        )
                    }
                }
                with(result.landlordSummary) {
                    appendLine(
                        "landlord total $totalCosts recovered $recoveredFromTenants vacancy $vacancy nonPassable $nonPassable " +
                            "notAgreed $notAgreed unallocated $unallocated co2 $co2 rounding $roundingDifference",
                    )
                }
                result.warnings.forEach { appendLine("warning ${it.severity} ${it.code} ${it.rule} ${it.subject}: ${it.message}") }
                result.trace.forEach { (id, entry) -> appendLine("trace $id = ${entry.value} | ${entry.formula}") }
            }
    }
}
