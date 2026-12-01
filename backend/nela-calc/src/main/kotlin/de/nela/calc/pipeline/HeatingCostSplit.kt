package de.nela.calc.pipeline

import de.nela.calc.model.CostCategory
import de.nela.calc.model.FuelUnit
import de.nela.calc.model.HeatingCostSplit
import de.nela.calc.model.HotWaterMethod
import de.nela.calc.model.LabourShare
import de.nela.calc.model.MeterType
import de.nela.calc.model.PeriodInput
import de.nela.calc.money.Amounts
import de.nela.calc.money.Fraction
import de.nela.calc.money.GermanFormat
import de.nela.calc.rules.HeatingCostSplitRules
import de.nela.calc.rules.RuleFeature
import de.nela.calc.rules.RuleSet
import java.math.BigDecimal

/** Heating and hot-water costs collected for the HeizkostenV split instead of being allocated one by one. */
internal class HeatingPool {
    val costs = mutableListOf<Pair<SpreadCost, BigDecimal>>()

    fun add(
        spread: SpreadCost,
        amount: BigDecimal,
    ) {
        costs += spread to amount
    }

    fun sum(category: CostCategory): BigDecimal =
        costs.filter { it.first.cost.category == category }.fold(BigDecimal.ZERO) { acc, (_, amount) -> acc + amount }
}

/**
 * Pipeline step 6b (CA-05, §§ 7–9 HeizkostenV), for buildings without a metering service: the costs
 * of a combined system are divided into heating and hot water (§ 9: the heat for hot water, measured
 * or from the hot-water volume or the living area, as a share of the fuel's energy); then heating is
 * split [HeatingCostSplit.heatingByConsumptionPercent] by the heating meters and the rest by living
 * area × days, hot water [HeatingCostSplit.hotWaterByConsumptionPercent] by the hot-water meters and
 * the rest by living area × days. Each party's heating and hot-water amount is rounded once from the
 * exact value; vacant days are the landlord's.
 */
internal object HeatingCostSplitStep {
    /** Whether heating costs go through the split: the input asks for it, the rule set has it, and no metering service results exist. */
    fun active(
        input: PeriodInput,
        rules: RuleSet,
    ): Boolean =
        input.heatingCostSplit != null &&
            input.heating == null &&
            RuleFeature.HEATING_COST_SPLIT in rules.features &&
            rules.heatingCostSplit != null

    fun apply(
        input: PeriodInput,
        timeline: Timeline,
        rules: RuleSet,
        pool: HeatingPool,
        meters: MeterConsumption,
        ledger: Ledger,
        warnings: Warnings,
        trace: Trace,
    ) {
        val split = input.heatingCostSplit ?: return
        val r = rules.heatingCostSplit ?: return
        if (pool.costs.isEmpty()) return
        val heatingPercent = percent(split.heatingByConsumptionPercent, r, warnings)
        val hotWaterPercent = percent(split.hotWaterByConsumptionPercent, r, warnings)

        val combined = pool.sum(CostCategory.HEIZUNG_UND_WARMWASSER)
        val hotFromCombined =
            if (combined.signum() > 0) {
                // A stored intermediate: 4 decimals, rounded once from the exact product (ADR 0005).
                (Fraction.of(combined) * hotWaterShare(input, split, r, meters, warnings, trace)).toInternal()
            } else {
                BigDecimal.ZERO
            }
        val heatingTotal = pool.sum(CostCategory.HEIZUNG) + combined - hotFromCombined
        val hotWaterTotal = pool.sum(CostCategory.WARMWASSER) + hotFromCombined
        trace.record(
            "heating/costSplit/heating",
            "Heizkosten: Heizung ${GermanFormat.euroExact(pool.sum(CostCategory.HEIZUNG))} + Heizung und Warmwasser " +
                "${GermanFormat.euroExact(combined)} − Warmwasseranteil ${GermanFormat.euroExact(hotFromCombined)} = " +
                GermanFormat.euroExact(heatingTotal),
            Amounts.internal(heatingTotal),
        )
        trace.record(
            "heating/costSplit/hotWater",
            "Warmwasserkosten: Warmwasser ${GermanFormat.euroExact(pool.sum(CostCategory.WARMWASSER))} + Warmwasseranteil " +
                "${GermanFormat.euroExact(hotFromCombined)} = ${GermanFormat.euroExact(hotWaterTotal)}",
            Amounts.internal(hotWaterTotal),
        )

        val heating =
            shares(heatingTotal, heatingPercent, split.heatingMeterType, "Heizung", "die Heizung", timeline, rules, meters, warnings)
        val hotWater =
            shares(hotWaterTotal, hotWaterPercent, MeterType.HOT_WATER, "Warmwasser", "das Warmwasser", timeline, rules, meters, warnings)
        if (heating == null || hotWater == null) {
            ledger.unallocated += Amounts.cents(heatingTotal + hotWaterTotal)
            return
        }
        val poolTotal = heatingTotal + hotWaterTotal
        timeline.parties.forEach { party ->
            val (hExact, hText) = heating.getValue(party)
            val (wExact, wText) = hotWater.getValue(party)
            val h = hExact.toCents()
            val w = wExact.toCents()
            val formula = "$hText = ${GermanFormat.euro(h)}; $wText = ${GermanFormat.euro(w)}"
            when (party) {
                is TenancyParty -> {
                    ledger.addHeating(party.tenancy.id, h, w, splitByDays = false)
                    trace.record("${Ids.tenancy(party.tenancy.id)}/heating/costSplit", formula, h + w)
                    if (poolTotal.signum() > 0) labour(party, (hExact + wExact) / Fraction.of(poolTotal), pool, ledger, trace)
                }

                is VacancyParty -> {
                    ledger.vacancy += h + w
                    trace.record("${Ids.unit(party.unit.id)}/vacancy/heating", formula, h + w)
                }
            }
        }
    }

    /** § 7 Abs. 1, § 8 Abs. 1: between 50 and 70 percent by consumption; outside, the nearest limit is used. */
    private fun percent(
        value: BigDecimal,
        r: HeatingCostSplitRules,
        warnings: Warnings,
    ): BigDecimal {
        if (value >= r.minConsumptionPercent && value <= r.maxConsumptionPercent) return value
        warnings.blocker(
            "HEATING_SPLIT_PERCENT_INVALID",
            "CA-05",
            "heating/costSplit",
            "min" to GermanFormat.number(r.minConsumptionPercent),
            "max" to GermanFormat.number(r.maxConsumptionPercent),
        )
        return value.max(r.minConsumptionPercent).min(r.maxConsumptionPercent)
    }

    /**
     * § 9 Abs. 2 HeizkostenV: the heat for hot water Q (measured, 2.5 × V × (tw − 10), or 32 × living
     * area) as a share of the fuel's energy by net calorific value. 0 when it can't be determined.
     */
    private fun hotWaterShare(
        input: PeriodInput,
        split: HeatingCostSplit,
        r: HeatingCostSplitRules,
        meters: MeterConsumption,
        warnings: Warnings,
        trace: Trace,
    ): Fraction {
        val method = split.hotWaterMethod
        if (method == null || (method == HotWaterMethod.VOLUME && split.hotWaterTemperature == null)) {
            warnings.blocker("HEATING_HOT_WATER_METHOD_MISSING", "CA-05", "heating/costSplit")
            return Fraction.ZERO
        }
        val (heat, heatText) =
            when (method) {
                HotWaterMethod.MEASURED -> {
                    val q = meters.ofBuilding(MeterType.HOT_WATER_HEAT)
                    if (q == null) {
                        warnings.blocker(
                            "METER_MISSING",
                            "PT-05",
                            "building/meters/${MeterType.HOT_WATER_HEAT}",
                            "unit" to MeterConsumption.BUILDING,
                            "meterType" to "Wärme für Warmwasser",
                        )
                    }
                    Fraction.of(q ?: BigDecimal.ZERO) to "Q = gemessen ${GermanFormat.number(q ?: BigDecimal.ZERO)} kWh"
                }

                HotWaterMethod.VOLUME -> {
                    val volume = meters.ofBuilding(MeterType.HOT_WATER) ?: meters.totalOfUnits(MeterType.HOT_WATER)
                    val tw = split.hotWaterTemperature!!
                    val q = r.hotWaterFactor * volume * (tw - r.baseTemperature)
                    Fraction.of(q) to
                        "Q = ${GermanFormat.number(r.hotWaterFactor)} kWh/(m³·K) × ${GermanFormat.number(volume)} m³ × " +
                        "(${GermanFormat.number(tw)} °C − ${GermanFormat.number(r.baseTemperature)} °C) = ${GermanFormat.number(q)} kWh"
                }

                HotWaterMethod.AREA -> {
                    val area = input.property.totalLivingArea
                    val period = input.period
                    val twelveMonths = period.start.plusYears(1).minusDays(1) == period.endInclusive
                    val year = if (twelveMonths) Fraction.of(1, 1) else Fraction.of(period.days, 365)
                    val q = Fraction.of(r.areaKwhPerM2 * area) * year
                    val yearText = if (twelveMonths) "" else " × ${period.days}/365 Tage"
                    q to
                        "Q = ${GermanFormat.number(r.areaKwhPerM2)} kWh/m² × ${GermanFormat.number(area)} m²$yearText = " +
                        "${GermanFormat.number(q.toInternal())} kWh"
                }
            }
        val energy = fuelEnergy(input, split, r)
        if (energy == null || energy.first.signum <= 0) {
            warnings.blocker("HEATING_FUEL_MISSING", "CA-05", "heating/costSplit")
            return Fraction.ZERO
        }
        var share = heat / energy.first
        if (share.numerator > share.denominator) {
            warnings.blocker("HEATING_HOT_WATER_SHARE_INVALID", "CA-05", "heating/costSplit")
            share = Fraction.of(1, 1)
        }
        trace.record(
            "heating/costSplit/hotWaterShare",
            "Warmwasseranteil (§ 9 HeizkostenV): $heatText; ${energy.second}; Anteil = Q / Brennstoffenergie = " +
                GermanFormat.number(share.toInternal()),
            share.toInternal(),
        )
        return share
    }

    /** The fuel's energy in kWh by net calorific value (§ 9 Abs. 3), with its trace text. */
    private fun fuelEnergy(
        input: PeriodInput,
        split: HeatingCostSplit,
        r: HeatingCostSplitRules,
    ): Pair<Fraction, String>? {
        val quantity = split.fuelQuantity ?: return null
        return when (split.fuelUnit ?: return null) {
            FuelUnit.KWH_NET -> {
                Fraction.of(quantity) to "Brennstoffenergie ${GermanFormat.number(quantity)} kWh (Heizwert)"
            }

            FuelUnit.KWH_GROSS -> {
                val e = Fraction.of(quantity) / Fraction.of(r.grossToNetDivisor)
                e to
                    "Brennstoffenergie ${GermanFormat.number(quantity)} kWh (Brennwert) / ${GermanFormat.number(r.grossToNetDivisor)} = " +
                    "${GermanFormat.number(e.toInternal())} kWh (Heizwert)"
            }

            FuelUnit.SOURCE_UNIT -> {
                val source = input.property.energySource ?: return null
                val value = r.netCalorificValues[source] ?: return null
                val e = Fraction.of(quantity * value)
                e to
                    "Brennstoffenergie ${GermanFormat.number(quantity)} × ${GermanFormat.number(value)} kWh = " +
                    "${GermanFormat.number(quantity * value)} kWh (Heizwert)"
            }
        }
    }

    /**
     * Exact share of [total] per party: [percent] % by consumption of [meterType], the rest by living
     * area × days. All by area when nothing was consumed (blocker); null when there's no basis at all.
     */
    private fun shares(
        total: BigDecimal,
        percent: BigDecimal,
        meterType: MeterType,
        label: String,
        part: String,
        timeline: Timeline,
        rules: RuleSet,
        meters: MeterConsumption,
        warnings: Warnings,
    ): Map<Party, Pair<Fraction, String>>? {
        val consumption = if (total.signum() > 0) meters.ofUnits(meterType) else emptyMap()
        val totalConsumption =
            timeline.parties.fold(BigDecimal.ZERO) { acc, p ->
                acc +
                    (consumption[MeterConsumption.consumer(p)] ?: BigDecimal.ZERO)
            }
        val totalArea = timeline.parties.fold(BigDecimal.ZERO) { acc, p -> acc + p.unit.livingArea * BigDecimal(p.days) }
        if (totalArea.signum() <=
            0
        ) {
            return if (total.signum() > 0) null else timeline.parties.associateWith { Fraction.ZERO to "$label: 0,00 €" }
        }
        var p = Fraction.of(percent) / Fraction.of(100, 1)
        if (total.signum() > 0 && totalConsumption.signum() <= 0) {
            warnings.blocker("HEATING_CONSUMPTION_MISSING", "CA-05", "heating/costSplit/$meterType", "part" to part)
            p = Fraction.ZERO
        }
        val unit = rules.meterUnit(meterType)
        return timeline.parties.associateWith { party ->
            val c = consumption[MeterConsumption.consumer(party)] ?: BigDecimal.ZERO
            val areaDays = party.unit.livingArea * BigDecimal(party.days)
            val byConsumption = if (totalConsumption.signum() > 0) p * Fraction.of(c) / Fraction.of(totalConsumption) else Fraction.ZERO
            val byArea = (Fraction.of(1, 1) - p) * Fraction.of(areaDays) / Fraction.of(totalArea)
            val exact = Fraction.of(total) * (byConsumption + byArea)
            val pc = GermanFormat.number(percent.takeIf { p.signum != 0 } ?: BigDecimal.ZERO)
            val pa = GermanFormat.number(BigDecimal(100) - (percent.takeIf { p.signum != 0 } ?: BigDecimal.ZERO))
            val text =
                "$label: ${GermanFormat.euroExact(total)} × ($pc % × ${GermanFormat.number(c)} $unit / " +
                    "${GermanFormat.number(totalConsumption)} $unit + $pa % × (${GermanFormat.number(party.unit.livingArea)} m² × " +
                    "${party.days} Tage) / ${GermanFormat.number(totalArea)} m²-Tage)"
            exact to text
        }
    }

    /** CE-05: the labour part of the pooled costs, by the party's share of all heating and hot-water costs. */
    private fun labour(
        party: TenancyParty,
        fraction: Fraction,
        pool: HeatingPool,
        ledger: Ledger,
        trace: Trace,
    ) {
        pool.costs.forEach { (spread, _) ->
            val type = spread.cost.labourType ?: return@forEach
            if (spread.labour.signum() <= 0) return@forEach
            val amount = fraction.timesToCents(spread.labour)
            ledger.addLabour(party.tenancy.id, LabourShare(spread.cost.id, spread.cost.category, type, amount))
            trace.record(
                "${Ids.tenancy(party.tenancy.id)}/${Ids.cost(spread.cost.id)}/labour",
                "Lohnanteil ${spread.cost.description}: ${GermanFormat.euroInternal(spread.labour)} × Anteil an den Heiz- und " +
                    "Warmwasserkosten ${GermanFormat.number(fraction.toInternal())} = ${GermanFormat.euro(amount)}",
                amount,
            )
        }
    }
}
