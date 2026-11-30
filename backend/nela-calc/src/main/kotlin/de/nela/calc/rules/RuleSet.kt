package de.nela.calc.rules

import de.nela.calc.model.Co2Input
import de.nela.calc.model.CostCategory
import de.nela.calc.model.KeyType
import de.nela.calc.model.Property
import de.nela.calc.money.Fraction
import de.nela.calc.time.DateRange
import java.math.BigDecimal

/**
 * The legal rules for one statement period (design decision N4, Software Design §4). One
 * implementation per period, chosen by the period's end date ([RuleSets]). Old rule sets are never
 * edited: a legal change or a bug fix is a new version, so finalised statements recalculate
 * identically (NF-12).
 *
 * Stage 2 defines the interface; the lawyer-reviewed rule sets with their tables (BetrKV
 * catalogue, CO2 steps) follow in Stage 3.
 */
public interface RuleSet {
    /** Stored with every finalised statement and printed on the PDF, e.g. "2027.1.0". */
    public val version: String

    /** Statement periods whose last day lies in this range use this rule set. */
    public val periodsEnding: DateRange

    /** Whether a cost category may be passed on for costs incurred in [costRange] (BR-03, BR-04). */
    public fun passability(
        category: CostCategory,
        costRange: DateRange,
    ): Passability

    /** Allocation keys this rule set permits (CA-01, BR-05). */
    public val allowedKeys: Set<KeyType>

    /** Longest statement period in months (BR-01). */
    public val maxPeriodMonths: Long

    /** Relative difference between unit areas and the property's total area that is only a hint. */
    public val areaHintTolerance: BigDecimal

    /** Relative difference above which the area check blocks finalising (PT-02). */
    public val areaBlockerTolerance: BigDecimal

    /** Persons counted for a vacant unit under the occupants key (⚖ to be confirmed by the lawyer). */
    public val vacantUnitOccupants: BigDecimal

    /** Highest surcharge on suggested prepayments, in percent (CA-08). */
    public val maxSurchargePercent: BigDecimal

    /** The CO2 split model (CA-06, BR-07, BR-08), or null if this rule set has none. */
    public val co2Model: Co2Model?

    public fun categoryLabel(category: CostCategory): String

    /** Plain-language explanation for the category picker (CE-01, NF-02). */
    public fun categoryExplanation(category: CostCategory): String

    /** Warning code of a hint every cost of this category gets (e.g. "other costs must be named"), or null. */
    public fun categoryHint(category: CostCategory): String?

    /**
     * Monthly weights (January first) for splitting a unit's heating result at a tenant change
     * without a meter reading (§ 9b HeizkostenV: degree days), or null to split by days.
     */
    public val heatingDegreeDays: List<Fraction>?

    /** Whether heating with this energy source carries CO2 costs under the BEHG (BR-07). */
    public fun isCo2Priced(energySource: String?): Boolean

    public fun energySourceLabel(energySource: String): String

    public fun keyLabel(type: KeyType): String

    /** Unit of a key value, e.g. "m²"; [customName] for custom keys. */
    public fun keyUnit(
        type: KeyType,
        customName: String? = null,
    ): String

    /** German warning text for a warning code. */
    public fun warningText(
        code: String,
        params: Map<String, String>,
    ): String
}

public sealed interface Passability {
    public data object Passable : Passability

    public data class NotPassable(
        /** The legal rule, e.g. "BR-04". */
        val rule: String,
        /** Warning code explaining why, e.g. "COST_NOT_PASSABLE". */
        val reason: String,
    ) : Passability
}

/** Splits the building's CO2 costs between landlord and tenants (CA-06). */
public interface Co2Model {
    public fun split(
        input: Co2Input,
        property: Property,
        period: DateRange,
    ): Co2Split
}

public data class Co2Split(
    /** The landlord's share, 0 to 1. */
    val landlordFraction: BigDecimal,
    /** e.g. "Stufenmodell, Stufe 4 (22 bis < 27 kg CO2/m²/a)". */
    val model: String,
    /** The building's emissions in kg CO2 per m² living area and year, rounded to 2 decimals for display. */
    val emissionsPerM2: BigDecimal? = null,
    /** Step of the 10-step model, or null for other models. */
    val step: Int? = null,
)

/** Picks the rule set for a period by its end date. */
public class RuleSets(
    private val sets: List<RuleSet>,
) {
    init {
        sets.forEachIndexed { i, a ->
            sets.drop(i + 1).forEach { b ->
                require(!a.periodsEnding.overlaps(b.periodsEnding)) { "Rule sets ${a.version} and ${b.version} overlap" }
            }
        }
    }

    public fun forPeriod(period: DateRange): RuleSet =
        sets.firstOrNull { period.endInclusive in it.periodsEnding }
            ?: throw NoRuleSetException("No rule set for statement periods ending on ${period.endInclusive}")

    public fun byVersion(version: String): RuleSet =
        sets.firstOrNull { it.version == version } ?: throw NoRuleSetException("Unknown rule set version $version")
}

public class NoRuleSetException(
    message: String,
) : RuntimeException(message)
