package de.nela.calc.rules

import de.nela.calc.model.Co2Input
import de.nela.calc.model.CostCategory
import de.nela.calc.model.KeyType
import de.nela.calc.model.MeterType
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

    /** Features beyond the 2026/2027 rules; their warning codes need texts only where they exist. */
    public val features: Set<RuleFeature> get() = emptySet()

    /** e.g. "Kaltwasser" (PT-05). */
    public fun meterTypeLabel(type: MeterType): String = type.name

    /** e.g. "m³". */
    public fun meterUnit(type: MeterType): String = ""

    /** Parameters of the HeizkostenV split (CA-05), or null if this rule set has none. */
    public val heatingCostSplit: HeatingCostSplitRules? get() = null
}

/**
 * Features added after the first released rule sets (build plan Stage 13). A released rule set is
 * never edited, so it keeps the features it had; the engine raises a feature's warnings only under
 * rule sets that have it.
 */
public enum class RuleFeature(
    public val warningCodes: Set<String>,
) {
    /** Meters and readings, the meter key (PT-05). */
    METERS(setOf("METER_MISSING", "METER_READING_MISSING", "METER_READING_DECREASING", "METER_SPLIT_BY_DAYS")),

    /** HeizkostenV split for buildings without a metering service (CA-05). */
    HEATING_COST_SPLIT(
        setOf(
            "HEATING_SPLIT_WITH_IMPORT",
            "HEATING_SPLIT_PERCENT_INVALID",
            "HEATING_HOT_WATER_METHOD_MISSING",
            "HEATING_FUEL_MISSING",
            "HEATING_HOT_WATER_SHARE_INVALID",
            "HEATING_CONSUMPTION_MISSING",
        ),
    ),

    /** Half-and-half CO2 split for newly installed gas, oil and LPG heating (BR-08). */
    CO2_HALF_SPLIT(setOf("CO2_INSTALLATION_DATE_MISSING")),
}

/** §§ 7–9 HeizkostenV (CA-05). */
public data class HeatingCostSplitRules(
    /** Lowest and highest share by consumption, in percent (§ 7 Abs. 1, § 8 Abs. 1). */
    val minConsumptionPercent: BigDecimal,
    val maxConsumptionPercent: BigDecimal,
    /** § 9 Abs. 2: Q = factor × V × (tw − base temperature), factor in kWh/(m³·K). */
    val hotWaterFactor: BigDecimal,
    val baseTemperature: BigDecimal,
    /** § 9 Abs. 2: Q = kWh per m² living area and year, when neither heat nor volume is measured. */
    val areaKwhPerM2: BigDecimal,
    /** Net calorific value per unit (l, kg, m³) of each energy source, § 9 Abs. 3. */
    val netCalorificValues: Map<String, BigDecimal>,
    /** kWh by gross calorific value (Brennwert) ÷ this = kWh by net calorific value (Heizwert). */
    val grossToNetDivisor: BigDecimal,
)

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
    /** The half-and-half split might apply, but the heating's installation date is missing (BR-08). */
    val installationDateMissing: Boolean = false,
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
