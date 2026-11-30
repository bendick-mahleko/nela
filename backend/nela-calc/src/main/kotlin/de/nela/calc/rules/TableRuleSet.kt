package de.nela.calc.rules

import de.nela.calc.model.CostCategory
import de.nela.calc.model.KeyType
import de.nela.calc.money.Fraction
import de.nela.calc.rules.tables.RuleTables
import de.nela.calc.rules.tables.Table
import de.nela.calc.time.DateRange
import java.math.BigDecimal
import java.math.BigInteger

/**
 * A rule set whose legal content comes from its versioned tables (design decision N4):
 * `catalogue.json` (BetrKV categories, keys, energy sources, parameters), `co2.json` (step model),
 * `heating.json` (§ 9b HeizkostenV) and `texts.json` (warning texts). A legal change means new
 * tables and a new rule-set version; published tables are never edited.
 */
public open class TableRuleSet(
    final override val version: String,
    final override val periodsEnding: DateRange,
    tableId: String,
) : RuleSet {
    private val catalogue = Table(RuleTables.load(tableId, "catalogue"), "$tableId/catalogue")
    private val co2 = Table(RuleTables.load(tableId, "co2"), "$tableId/co2")
    private val heating = Table(RuleTables.load(tableId, "heating"), "$tableId/heating")
    private val texts = Table(RuleTables.load(tableId, "texts"), "$tableId/texts").strings("warnings")

    /** "ENTWURF …" until the lawyer has signed the tables off. */
    public val reviewStatus: String = catalogue.string("reviewStatus")

    private val categories: Map<CostCategory, CategoryEntry>
    private val keys: Map<KeyType, Table>
    private val energySources: Map<String, Table>

    init {
        listOf(catalogue, co2, heating, Table(RuleTables.load(tableId, "texts"), "$tableId/texts")).forEach {
            check(it.string("ruleSet") == version) { "Table of rule set $tableId belongs to ${it.string("ruleSet")}, not $version" }
        }
        val table = catalogue.table("categories")
        categories =
            CostCategory.entries.associateWith { category ->
                check(category.name in table.keys()) { "Category $category missing in $tableId/catalogue" }
                val entry = table.table(category.name)
                CategoryEntry(
                    passable = entry.boolean("passable"),
                    reason = entry.stringOrNull("reason"),
                    rule = entry.stringOrNull("rule"),
                    label = entry.string("label"),
                    explanation = entry.string("explanation"),
                    hint = entry.stringOrNull("hint"),
                )
            }
        val keyTable = catalogue.table("keys")
        keys = keyTable.keys().associate { KeyType.valueOf(it) to keyTable.table(it) }
        val sources = catalogue.table("energySources")
        energySources = sources.keys().associateWith { sources.table(it) }
    }

    private val parameters = catalogue.table("parameters")

    override fun passability(
        category: CostCategory,
        costRange: DateRange,
    ): Passability {
        val entry = categories.getValue(category)
        return if (entry.passable) {
            Passability.Passable
        } else {
            Passability.NotPassable(
                entry.rule ?: "BR-04",
                entry.reason ?: "COST_NOT_PASSABLE",
            )
        }
    }

    override val allowedKeys: Set<KeyType> = keys.keys
    override val maxPeriodMonths: Long = parameters.decimal("maxPeriodMonths").toLong()
    override val areaHintTolerance: BigDecimal = parameters.decimal("areaHintTolerance")
    override val areaBlockerTolerance: BigDecimal = parameters.decimal("areaBlockerTolerance")
    override val vacantUnitOccupants: BigDecimal = parameters.decimal("vacantUnitOccupants")
    override val maxSurchargePercent: BigDecimal = parameters.decimal("maxSurchargePercent")

    override val co2Model: Co2Model? =
        when (co2.string("model")) {
            "STEPS" -> {
                Co2StepModel(
                    co2.list("steps").map {
                        Co2StepModel.Step(
                            it.decimal("step").toInt(),
                            it.decimal("fromKgPerM2"),
                            it.decimalOrNull("toKgPerM2"),
                            it.decimal("landlordShare"),
                        )
                    },
                )
            }

            "NONE" -> {
                null
            }

            else -> {
                throw IllegalStateException("Unknown CO2 model ${co2.string("model")}")
            }
        }

    override val heatingDegreeDays: List<Fraction>? =
        if (heating.table("tenantChangeWithoutReading").string("heating") == "DEGREE_DAYS") {
            val perMonth = heating.strings("degreeDaysPerMille")
            (1..12).map { month ->
                fraction(perMonth[month.toString()] ?: throw IllegalStateException("Degree days for month $month missing"))
            }
        } else {
            null
        }

    override fun categoryLabel(category: CostCategory): String = categories.getValue(category).label

    override fun categoryExplanation(category: CostCategory): String = categories.getValue(category).explanation

    override fun categoryHint(category: CostCategory): String? = categories.getValue(category).hint

    override fun keyLabel(type: KeyType): String = keys[type]?.string("label") ?: type.name

    override fun keyUnit(
        type: KeyType,
        customName: String?,
    ): String = if (type == KeyType.CUSTOM && customName != null) customName else keys[type]?.string("unit") ?: type.name

    override fun isCo2Priced(energySource: String?): Boolean = energySource?.let { energySources[it]?.booleanOrNull("co2Priced") } ?: false

    override fun energySourceLabel(energySource: String): String = energySources[energySource]?.string("label") ?: energySource

    override fun warningText(
        code: String,
        params: Map<String, String>,
    ): String {
        val template = texts[code] ?: return code
        return params.entries.fold(template) { text, (k, v) -> text.replace("{$k}", v) }
    }

    /** Warning codes this rule set has texts for. */
    public val warningCodes: Set<String> get() = texts.keys

    private data class CategoryEntry(
        val passable: Boolean,
        val reason: String?,
        val rule: String?,
        val label: String,
        val explanation: String,
        val hint: String?,
    )

    private companion object {
        fun fraction(text: String): Fraction {
            val parts = text.split('/')
            val numerator = BigDecimal(parts[0])
            val denominator = if (parts.size == 2) BigDecimal(parts[1]) else BigDecimal.ONE
            return Fraction.of(numerator, 1, 1) * Fraction.of(BigInteger.ONE, denominator.toBigIntegerExact())
        }
    }
}

/**
 * The 10-step model of the CO2KostAufG for residential buildings (BR-07): the building's kg CO2 per
 * m² living area and year picks the step, the step gives the landlord's share. The step limits are
 * compared with the exact, unrounded value (⚖ to be confirmed).
 */
public class Co2StepModel(
    private val steps: List<Step>,
) : Co2Model {
    public data class Step(
        val step: Int,
        val fromKgPerM2: BigDecimal,
        /** Exclusive upper limit; null = no limit. */
        val toKgPerM2: BigDecimal?,
        val landlordShare: BigDecimal,
    )

    init {
        require(steps.isNotEmpty()) { "CO2 step table is empty" }
        steps.zipWithNext().forEach { (a, b) ->
            require(a.toKgPerM2 == b.fromKgPerM2) { "CO2 steps ${a.step} and ${b.step} don't connect" }
        }
        require(steps.last().toKgPerM2 == null) { "The last CO2 step must be open-ended" }
    }

    override fun split(
        input: de.nela.calc.model.Co2Input,
        property: de.nela.calc.model.Property,
        period: DateRange,
    ): Co2Split {
        val area = property.totalLivingArea
        require(area.signum() > 0) { "Living area must be positive for the CO2 split" }
        // kg/m²/a = emissions × yearDays / (area × periodDays); exactly 12 months count as one year.
        val twelveMonths = period.start.plusYears(1).minusDays(1) == period.endInclusive
        val yearDays = if (twelveMonths) BigDecimal.ONE else BigDecimal(365)
        val periodDays = if (twelveMonths) BigDecimal.ONE else BigDecimal(period.days)
        val numerator = input.emissionsKg * yearDays
        val denominator = area * periodDays
        val step =
            steps.first { s ->
                numerator >= s.fromKgPerM2 * denominator &&
                    (s.toKgPerM2 == null || numerator < s.toKgPerM2 * denominator)
            }
        val perM2 = numerator.divide(denominator, 2, java.math.RoundingMode.HALF_UP)
        val range =
            if (step.toKgPerM2 ==
                null
            ) {
                "ab ${number(step.fromKgPerM2)}"
            } else {
                "${number(step.fromKgPerM2)} bis < ${number(step.toKgPerM2)}"
            }
        return Co2Split(step.landlordShare, "Stufenmodell, Stufe ${step.step} ($range kg CO2/m²/a)", perM2, step.step)
    }

    private fun number(value: BigDecimal) =
        de.nela.calc.money.GermanFormat
            .number(value)
}
