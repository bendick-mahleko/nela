package de.nela.calc.pipeline

import de.nela.calc.model.Co2Share
import de.nela.calc.model.PeriodInput
import de.nela.calc.model.TenancyId
import de.nela.calc.money.Amounts
import de.nela.calc.money.Fraction
import de.nela.calc.money.GermanFormat
import de.nela.calc.rules.RuleSet
import de.nela.calc.time.DateRange
import java.math.BigDecimal

/**
 * Pipeline step 6 (CA-04): imported per-unit results of a metering service. A result for a named
 * tenancy goes to that tenancy; a unit result is split between the unit's tenancies and vacancy as
 * § 9b HeizkostenV prescribes without a reading at the tenant change (heating by the rule set's
 * degree days, hot water by days), with a hint. Vacant days are the landlord's. The HeizkostenV split for small buildings (CA-05) follows in Stage 13.
 */
internal object Heating {
    fun apply(
        input: PeriodInput,
        timeline: Timeline,
        rules: RuleSet,
        ledger: Ledger,
        warnings: Warnings,
        trace: Trace,
    ) {
        val heating = input.heating ?: return
        heating.results.sortedWith(compareBy({ it.unitId.value }, { it.tenancyId?.value ?: "" })).forEach { r ->
            val heatingCents = Amounts.cents(r.heating)
            val hotWaterCents = Amounts.cents(r.hotWater)
            ledger.totalCosts += heatingCents + hotWaterCents
            val named = r.tenancyId?.let { id -> timeline.tenancy(id)?.takeIf { it.unit.id == r.unitId } }
            when {
                r.tenancyId != null && named != null -> {
                    ledger.addHeating(named.tenancy.id, heatingCents, hotWaterCents, splitByDays = false)
                    trace.record(
                        "${Ids.tenancy(named.tenancy.id)}/heating/${r.unitId}",
                        "Heizkosten laut Messdienst: ${GermanFormat.euro(heatingCents)} + Warmwasser ${GermanFormat.euro(hotWaterCents)}",
                        heatingCents + hotWaterCents,
                    )
                }

                r.tenancyId != null || timeline.ofUnit(r.unitId).isEmpty() -> {
                    ledger.unallocated += heatingCents + hotWaterCents
                }

                else -> {
                    splitWithoutReading(r.unitId, r.heating, r.hotWater, timeline, input.period, rules, ledger, warnings, trace)
                }
            }
        }
    }

    /**
     * § 9b HeizkostenV: without a reading at the tenant change, heating is split by the rule set's
     * degree days and hot water by days (rule sets without degree days split both by days).
     */
    private fun splitWithoutReading(
        unitId: de.nela.calc.model.UnitId,
        heating: BigDecimal,
        hotWater: BigDecimal,
        timeline: Timeline,
        period: DateRange,
        rules: RuleSet,
        ledger: Ledger,
        warnings: Warnings,
        trace: Trace,
    ) {
        val parties = timeline.ofUnit(unitId)
        val split = parties.size > 1
        if (split && parties.count { it is TenancyParty } > 1) {
            warnings.hint("HEATING_SPLIT_WITHOUT_READING", "CA-04", Ids.unit(unitId), "unit" to unitId.value)
        }
        val degreeDays = rules.heatingDegreeDays
        val periodWeight = degreeDays?.let { weight(listOf(period), it) }
        parties.forEach { party ->
            val ranges =
                when (party) {
                    is TenancyParty -> listOf(party.range)
                    is VacancyParty -> party.ranges
                }
            val dayShare = Fraction.of(party.days, period.days)
            val heatingShare = if (degreeDays != null && periodWeight != null) weight(ranges, degreeDays) / periodWeight else dayShare
            val h = heatingShare.timesToCents(heating)
            val w = dayShare.timesToCents(hotWater)
            val basis =
                if (degreeDays !=
                    null
                ) {
                    "Anteil nach Gradtagzahlen ${GermanFormat.number(heatingShare.toInternal())}"
                } else {
                    "${party.days}/${period.days} Tage"
                }
            val formula =
                "Heizkosten Wohnung $unitId: Heizung ${GermanFormat.euro(heating)} × $basis = ${GermanFormat.euro(h)}; " +
                    "Warmwasser ${GermanFormat.euro(hotWater)} × ${party.days}/${period.days} Tage = ${GermanFormat.euro(w)}"
            when (party) {
                is TenancyParty -> {
                    ledger.addHeating(party.tenancy.id, h, w, split)
                    trace.record("${Ids.tenancy(party.tenancy.id)}/heating/$unitId", formula, h + w)
                }

                is VacancyParty -> {
                    ledger.vacancy += h + w
                    trace.record("${Ids.unit(unitId)}/vacancy/heating", formula, h + w)
                }
            }
        }
    }

    /** Sum of the monthly degree-day weights over [ranges], partial months pro rata by days. */
    internal fun weight(
        ranges: List<DateRange>,
        perMonth: List<Fraction>,
    ): Fraction =
        ranges.flatMap { it.monthSlices() }.fold(Fraction.ZERO) { acc, slice ->
            acc + perMonth[slice.start.monthValue - 1] * Fraction.of(slice.days, slice.start.lengthOfMonth().toLong())
        }
}

/**
 * Pipeline step 7 (CA-06): the rule set's CO2 model gives the landlord's share of the building's
 * CO2 costs (10-step model or 50:50, BR-07/BR-08; tables in Stage 3). Tenants' heating costs are
 * reduced by their part of the landlord's share, in proportion to their heating costs.
 */
internal object Co2 {
    fun apply(
        input: PeriodInput,
        rules: RuleSet,
        ledger: Ledger,
        vacancyHeating: BigDecimal,
        warnings: Warnings,
        trace: Trace,
    ): Map<TenancyId, Co2Share> {
        val model = rules.co2Model ?: return emptyMap()
        val co2 = input.co2 ?: return emptyMap()
        if (input.property.totalLivingArea.signum() <= 0) return emptyMap()
        val heatingTotal = ledger.heating.values.fold(vacancyHeating) { acc, h -> acc + h.total }
        if (heatingTotal.signum() <= 0) {
            warnings.blocker("CO2_WITHOUT_HEATING", "CA-06", "co2")
            return emptyMap()
        }
        val split = model.split(co2, input.property, input.period)
        if (split.installationDateMissing) warnings.hint("CO2_INSTALLATION_DATE_MISSING", "BR-08", "co2")
        val landlordPart = co2.co2Cost * split.landlordFraction
        val co2Cost = GermanFormat.euro(co2.co2Cost)
        val fraction = GermanFormat.number(split.landlordFraction)
        trace.record(
            "co2/landlordPart",
            "CO2-Kosten $co2Cost × Vermieteranteil $fraction (${split.model})",
            Amounts.internal(landlordPart),
        )
        return ledger.heating.toSortedMap(compareBy { it.value }).mapValues { (id, h) ->
            val relief = Amounts.centsOf(landlordPart * h.total, heatingTotal)
            ledger.co2 += relief
            trace.record(
                "${Ids.tenancy(id)}/co2/relief",
                "CO2-Entlastung: ${GermanFormat.euroInternal(landlordPart)} × ${GermanFormat.euro(h.total)} / " +
                    "${GermanFormat.euro(heatingTotal)} = ${GermanFormat.euro(relief)}",
                relief,
            )
            Co2Share(split.landlordFraction, split.model, relief, split.emissionsPerM2, split.step)
        }
    }
}
