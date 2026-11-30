package de.nela.calc.support

import de.nela.calc.model.Co2Input
import de.nela.calc.model.CostCategory
import de.nela.calc.model.Property
import de.nela.calc.rules.AbstractRuleSet
import de.nela.calc.rules.Co2Model
import de.nela.calc.rules.Co2Split
import de.nela.calc.rules.Passability
import de.nela.calc.time.DateRange
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Rule set for engine tests (Stage 2). It encodes the BetrKV basics the reference cases need:
 * the categories of § 1 Abs. 2 BetrKV are not passable, cable TV under a bulk contract not after
 * 30 Jun 2024 (BR-03, BR-04). The lawyer-reviewed rule sets with their data tables replace it in
 * Stage 3; the reference cases then run against RuleSet2026 and RuleSet2027.
 */
class TestRules(
    override val co2Model: Co2Model? = null,
    override val version: String = "test-1",
    override val periodsEnding: DateRange = DateRange(LocalDate.of(2000, 1, 1), LocalDate.of(2099, 12, 31)),
) : AbstractRuleSet() {
    override fun passability(
        category: CostCategory,
        costRange: DateRange,
    ): Passability =
        when {
            category.betrKvNumber == null -> {
                Passability.NotPassable("BR-04", "COST_NOT_PASSABLE")
            }

            category == CostCategory.KABELFERNSEHEN && costRange.endInclusive.isAfter(CABLE_TV_LAST_DAY) -> {
                Passability.NotPassable("BR-04", "COST_NOT_PASSABLE_CABLE_TV")
            }

            else -> {
                Passability.Passable
            }
        }

    companion object {
        val CABLE_TV_LAST_DAY: LocalDate = LocalDate.of(2024, 6, 30)
    }
}

/** A CO2 model with a fixed landlord share, to test how the engine applies a split. */
class FixedCo2Model(
    private val landlordFraction: BigDecimal,
) : Co2Model {
    override fun split(
        input: Co2Input,
        property: Property,
        period: DateRange,
    ): Co2Split = Co2Split(landlordFraction, "Test: fester Anteil")
}
