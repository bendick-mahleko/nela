package de.nela.calc.rules

import de.nela.calc.model.CostCategory
import de.nela.calc.model.KeyType
import de.nela.calc.model.MeterType
import de.nela.calc.money.Fraction
import de.nela.calc.money.GermanFormat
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
                val steps =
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
                if (co2.has("halfSplit")) {
                    val half = co2.table("halfSplit")
                    Co2HalfSplitModel(
                        steps = steps,
                        landlordShare = half.decimal("landlordShare"),
                        appliesFrom = java.time.LocalDate.parse(half.string("appliesFrom")),
                        installedOnOrAfter = java.time.LocalDate.parse(half.string("installedOnOrAfter")),
                        energySources = half.stringList("energySources").toSet(),
                    )
                } else {
                    steps
                }
            }

            "NONE" -> {
                null
            }

            else -> {
                throw IllegalStateException("Unknown CO2 model ${co2.string("model")}")
            }
        }

    private val meterTypes: Map<MeterType, Table> =
        if (catalogue.has("meterTypes")) {
            val table = catalogue.table("meterTypes")
            MeterType.entries.associateWith {
                check(it.name in table.keys()) { "Meter type $it missing in $tableId/catalogue" }
                table.table(it.name)
            }
        } else {
            emptyMap()
        }

    override val heatingCostSplit: HeatingCostSplitRules? =
        if (heating.has("costSplit")) {
            val split = heating.table("costSplit")
            val values = split.table("netCalorificValues")
            HeatingCostSplitRules(
                minConsumptionPercent = split.decimal("minConsumptionPercent"),
                maxConsumptionPercent = split.decimal("maxConsumptionPercent"),
                hotWaterFactor = split.decimal("hotWaterFactorKwhPerM3K"),
                baseTemperature = split.decimal("baseTemperatureC"),
                areaKwhPerM2 = split.decimal("areaKwhPerM2"),
                netCalorificValues = values.keys().associateWith { values.table(it).decimal("kwhPerUnit") },
                grossToNetDivisor = split.decimal("grossToNetDivisor"),
            )
        } else {
            null
        }

    override val features: Set<RuleFeature> =
        buildSet {
            if (KeyType.METER in keys) add(RuleFeature.METERS)
            if (heatingCostSplit != null) add(RuleFeature.HEATING_COST_SPLIT)
            if (co2Model is Co2HalfSplitModel) add(RuleFeature.CO2_HALF_SPLIT)
        }

    init {
        check(KeyType.METER !in keys || meterTypes.isNotEmpty()) { "Rule set $tableId has the meter key but no meter types" }
        check(heatingCostSplit == null || RuleFeature.METERS in features) { "The HeizkostenV split needs meters ($tableId)" }
    }

    override fun meterTypeLabel(type: MeterType): String = meterTypes[type]?.string("label") ?: type.name

    override fun meterUnit(type: MeterType): String = meterTypes[type]?.string("unit") ?: ""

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

/**
 * BR-08 (CO2KostAufG as amended in July 2026): for heating with one of [energySources] installed on
 * or after [installedOnOrAfter], landlord and tenants share the CO2 costs half and half from
 * [appliesFrom]; other heating keeps the step model. A period that starts before [appliesFrom] is
 * split by days between both models (⚖ open questions 1, 3 and 4 to the lawyer, docs/legal).
 */
public class Co2HalfSplitModel(
    /** The model for all other heating. */
    public val steps: Co2StepModel,
    private val landlordShare: BigDecimal,
    private val appliesFrom: java.time.LocalDate,
    private val installedOnOrAfter: java.time.LocalDate,
    private val energySources: Set<String>,
) : Co2Model {
    override fun split(
        input: de.nela.calc.model.Co2Input,
        property: de.nela.calc.model.Property,
        period: DateRange,
    ): Co2Split {
        val stepSplit = steps.split(input, property, period)
        if (property.energySource !in energySources || period.endInclusive.isBefore(appliesFrom)) return stepSplit
        val installed = property.heatingInstalledOn ?: return stepSplit.copy(installationDateMissing = true)
        if (installed.isBefore(installedOnOrAfter)) return stepSplit
        val halfDays = DateRange(maxOf(period.start, appliesFrom), period.endInclusive).days
        val stepDays = period.days - halfDays
        val share = GermanFormat.number(landlordShare.multiply(BigDecimal(100)))
        val installedText = GermanFormat.date(installed)
        if (stepDays == 0L) {
            return Co2Split(
                landlordShare,
                "Hälftige Teilung für ab dem ${date(installedOnOrAfter)} eingebaute Anlagen ($share %, eingebaut am $installedText)",
            )
        }
        // (step share × step days + half share × half days) / period days, kept with 10 decimals.
        val fraction =
            (stepSplit.landlordFraction * BigDecimal(stepDays) + landlordShare * BigDecimal(halfDays))
                .divide(BigDecimal(period.days), 10, java.math.RoundingMode.HALF_UP)
        return Co2Split(
            fraction,
            "${stepSplit.model} für $stepDays Tage, hälftige Teilung ab ${date(
                appliesFrom,
            )} für $halfDays Tage (eingebaut am $installedText)",
            stepSplit.emissionsPerM2,
            stepSplit.step,
        )
    }

    private fun date(d: java.time.LocalDate) = GermanFormat.date(d)
}
