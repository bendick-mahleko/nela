package de.nela.calc.pipeline

import de.nela.calc.model.Cost
import de.nela.calc.model.PeriodInput
import de.nela.calc.rules.RuleFeature
import de.nela.calc.rules.RuleSet
import de.nela.calc.time.DateRange
import java.math.BigDecimal
import java.math.MathContext

/**
 * Pipeline step 1 (Software Design §4): checks the input. Problems become warnings; blockers stop
 * finalising, never calculating. Checks that need the occupancy timeline or the allocation
 * (unknown consumers, keys without units) are made in those steps.
 */
internal object InputCheck {
    fun check(
        input: PeriodInput,
        rules: RuleSet,
        warnings: Warnings,
    ) {
        checkPeriod(input.period, rules, warnings)
        checkAreas(input, rules, warnings)
        checkTenancies(input, warnings)
        input.costs.forEach { checkCost(it, rules, input, warnings) }
        checkHeating(input, warnings)
        checkHeatingSplit(input, rules, warnings)
        checkCo2(input, rules, warnings)
        checkSuggestion(input, rules, warnings)
    }

    /** BR-01: at most 12 months. */
    internal fun checkPeriod(
        period: DateRange,
        rules: RuleSet,
        warnings: Warnings,
    ) {
        val latestEnd = period.start.plusMonths(rules.maxPeriodMonths).minusDays(1)
        if (period.endInclusive.isAfter(latestEnd)) {
            warnings.blocker("PERIOD_TOO_LONG", "BR-01", "period", "months" to rules.maxPeriodMonths.toString())
        }
    }

    /** PT-02: the unit areas should add up to the property's total living area. */
    internal fun checkAreas(
        input: PeriodInput,
        rules: RuleSet,
        warnings: Warnings,
    ) {
        val total = input.property.totalLivingArea
        val units = input.units.fold(BigDecimal.ZERO) { acc, u -> acc + u.livingArea }
        if (total.signum() <= 0) {
            warnings.blocker("AREA_MISMATCH", "PT-02", "property", "units" to plain(units), "total" to plain(total))
            return
        }
        val relative = (units - total).abs().divide(total, MathContext.DECIMAL64)
        val params = arrayOf("units" to plain(units), "total" to plain(total))
        when {
            relative > rules.areaBlockerTolerance -> warnings.blocker("AREA_MISMATCH", "PT-02", "property", *params)
            relative > rules.areaHintTolerance -> warnings.hint("AREA_MISMATCH", "PT-02", "property", *params)
        }
    }

    /** PT-03: tenancies belong to a known unit, end after they start and don't overlap in a unit. */
    internal fun checkTenancies(
        input: PeriodInput,
        warnings: Warnings,
    ) {
        val unitIds = input.units.map { it.id }.toSet()
        input.tenancies.forEach { t ->
            if (t.unitId !in unitIds) warnings.blocker("TENANCY_UNKNOWN_UNIT", "PT-03", Ids.tenancy(t.id), "tenancy" to t.id.value)
            if (t.end != null && t.end.isBefore(t.start)) {
                warnings.blocker("TENANCY_ENDS_BEFORE_START", "PT-03", Ids.tenancy(t.id), "tenancy" to t.id.value)
            }
        }
        input.tenancies
            .filter { it.end == null || !it.end.isBefore(it.start) }
            .groupBy { it.unitId }
            .values
            .forEach { inUnit ->
                inUnit.sortedWith(compareBy({ it.start }, { it.id.value })).zipWithNext().forEach { (a, b) ->
                    if (a.end == null || !b.start.isAfter(a.end)) {
                        warnings.blocker(
                            "TENANCY_OVERLAP",
                            "PT-03",
                            Ids.tenancy(b.id),
                            "first" to a.id.value,
                            "second" to b.id.value,
                        )
                    }
                }
            }
        input.tenancies
            .filter { it.prepayments.isEmpty() && DateRange.clipped(it.start, it.end, input.period) != null }
            .forEach { warnings.hint("PREPAYMENTS_MISSING", "CA-07", Ids.tenancy(it.id), "tenancy" to it.id.value) }
    }

    internal fun checkCost(
        cost: Cost,
        rules: RuleSet,
        input: PeriodInput,
        warnings: Warnings,
    ) {
        val subject = Ids.cost(cost.id)
        val name = "cost" to cost.description
        if (!amountsValid(cost)) warnings.blocker("COST_INVALID_AMOUNTS", "CE-03", subject, name)
        if (cost.labourAmount.signum() > 0 && cost.labourType == null) {
            warnings.blocker("COST_LABOUR_WITHOUT_TYPE", "CE-05", subject, name)
        }
        val key = cost.key
        // In the HeizkostenV split (CA-05) heating costs are split by §§ 7–9 HeizkostenV, not by their own key.
        val split = cost.category.isHeating && HeatingCostSplitStep.active(input, rules)
        when {
            split -> {
                Unit
            }

            key == null -> {
                warnings.blocker("COST_WITHOUT_KEY", "BR-09", subject, name)
            }

            key.type !in rules.allowedKeys -> {
                warnings.blocker("KEY_NOT_ALLOWED", "CA-01", subject, name, "key" to rules.keyLabel(key.type))
            }
        }
        rules.categoryHint(cost.category)?.let { warnings.hint(it, "BR-03", subject, name) }
        if (cost.category.isHeating) {
            if (input.heating != null) {
                warnings.blocker("HEATING_DOUBLE_COUNTED", "CA-04", subject, name)
            } else if (!split && key != null && key !is de.nela.calc.model.AllocationKey.Consumption &&
                key !is de.nela.calc.model.AllocationKey.Meters
            ) {
                warnings.hint("HEATING_NOT_BY_CONSUMPTION", "BR-06", subject, name)
            }
        }
    }

    internal fun amountsValid(cost: Cost): Boolean =
        cost.amount.signum() >= 0 &&
            cost.passableAmount.signum() >= 0 &&
            cost.passableAmount <= cost.amount &&
            cost.labourAmount.signum() >= 0 &&
            cost.labourAmount <= cost.passableAmount

    /** CA-05: a HeizkostenV split next to metering-service results is ignored; the service's results count. */
    internal fun checkHeatingSplit(
        input: PeriodInput,
        rules: RuleSet,
        warnings: Warnings,
    ) {
        if (input.heatingCostSplit == null || RuleFeature.HEATING_COST_SPLIT !in rules.features) return
        if (input.heating != null) warnings.hint("HEATING_SPLIT_WITH_IMPORT", "CA-05", "heating/costSplit")
    }

    /** CA-04: every heating result belongs to a known unit, and a named tenancy to that unit. */
    internal fun checkHeating(
        input: PeriodInput,
        warnings: Warnings,
    ) {
        val heating = input.heating ?: return
        val units = input.units.map { it.id }.toSet()
        heating.results.forEach { r ->
            val tenancyOk = r.tenancyId == null || input.tenancies.any { it.id == r.tenancyId && it.unitId == r.unitId }
            if (r.unitId !in units || !tenancyOk) {
                warnings.blocker("HEATING_UNKNOWN_UNIT", "CA-04", Ids.unit(r.unitId), "unit" to r.unitId.value)
            }
        }
    }

    /**
     * BR-07 (§ 7 Abs. 4 CO2KostAufG): with heating costs for a CO2-priced energy source but no CO2
     * data, the split can't be shown and tenants may cut their heating share by 3 %.
     */
    internal fun checkCo2(
        input: PeriodInput,
        rules: RuleSet,
        warnings: Warnings,
    ) {
        val source = input.property.energySource ?: return
        val hasHeating = input.heating != null || input.costs.any { it.category.isHeating }
        if (hasHeating && input.co2 == null && rules.co2Model != null && rules.isCo2Priced(source)) {
            warnings.hint("CO2_SPLIT_MISSING", "BR-07", "co2", "energy" to rules.energySourceLabel(source))
        }
    }

    /** CA-08: surcharge between 0 and the rule set's maximum. */
    internal fun checkSuggestion(
        input: PeriodInput,
        rules: RuleSet,
        warnings: Warnings,
    ) {
        val s = input.suggestion.surchargePercent
        if (s.signum() < 0 || s > rules.maxSurchargePercent || input.suggestion.roundTo.signum() <= 0) {
            warnings.blocker("SURCHARGE_OUT_OF_RANGE", "CA-08", "suggestion", "max" to plain(rules.maxSurchargePercent))
        }
    }

    private fun plain(value: BigDecimal) =
        de.nela.calc.money.GermanFormat
            .number(value)
}
