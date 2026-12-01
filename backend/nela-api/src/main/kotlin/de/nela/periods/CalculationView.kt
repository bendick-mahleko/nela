package de.nela.periods

import de.nela.calc.model.TraceEntry
import de.nela.calc.model.ValueId
import de.nela.contract.model.Calculation
import de.nela.contract.model.CalculationCo2
import de.nela.contract.model.CalculationHeating
import de.nela.contract.model.CalculationLabour
import de.nela.contract.model.CalculationLine
import de.nela.contract.model.CalculationStatement
import de.nela.contract.model.CalculationSuggestion
import de.nela.contract.model.CalculationWarning
import de.nela.contract.model.CostCategory
import de.nela.contract.model.CostSplit
import de.nela.contract.model.KeyType
import de.nela.contract.model.LabourType
import de.nela.contract.model.LandlordSummary
import de.nela.contract.model.Severity
import de.nela.contract.model.Traced
import de.nela.contract.model.WarningTargetKind
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

/**
 * Turns the engine's result into the draft-review API (and the frozen view of a statement version): names instead of ids, a formula next to every
 * amount (design decision N7), and each warning pointing at the record to fix.
 */
object CalculationView {
    fun api(draft: DraftCalculation): Calculation {
        val result = draft.result
        val context = draft.context
        val trace = result.trace

        fun traced(
            amount: BigDecimal,
            id: String?,
        ) = Traced(money(amount), id?.let { trace[ValueId(it)] }?.formula?.let(context::readable))

        val statements =
            result.statements
                .sortedWith(compareBy({ context.unitPosition(it.unitId.value) }, { it.billedRange.start }))
                .map { s ->
                    val t = "tenancy/${s.tenancyId}"
                    CalculationStatement(
                        tenancyId = UUID.fromString(s.tenancyId.value),
                        unitId = UUID.fromString(s.unitId.value),
                        unitName = context.unitName(s.unitId.value) ?: s.unitId.value,
                        tenantNames = s.tenantNames,
                        billedFrom = s.billedRange.start,
                        billedTo = s.billedRange.endInclusive,
                        days = s.billedRange.days,
                        lines =
                            s.lines.map { l ->
                                val shareId = "$t/cost/${l.costId}/share".takeIf { ValueId(it) in trace } ?: "$t/cost/${l.costId}/notAgreed"
                                CalculationLine(
                                    costId = UUID.fromString(l.costId.value),
                                    category = CostCategory.forValue(l.category.name),
                                    description = l.description,
                                    itemTotal = money(l.itemTotal),
                                    keyType = KeyType.forValue(l.key.name),
                                    keyLabel = l.keyLabel,
                                    keyUnit = l.keyUnit,
                                    tenantKeyValue = plain(l.tenantKeyValue),
                                    tenantKeyUnits = plain(l.tenantKeyUnits),
                                    totalKeyUnits = plain(l.totalKeyUnits),
                                    periodDays = l.periodDays,
                                    share = traced(l.share, shareId),
                                    tenantDays = l.tenantDays,
                                    totalKeyValue = l.totalKeyValue?.let(::plain),
                                )
                            },
                        operatingCosts = money(s.operatingCosts),
                        heatingCosts = money(s.heatingCosts),
                        totalCosts = money(s.totalCosts),
                        prepayments = traced(s.prepayments.total, "$t/prepayments"),
                        balance = traced(s.balance, "$t/balance"),
                        labour =
                            s.labour.map {
                                CalculationLabour(
                                    UUID.fromString(it.costId.value),
                                    CostCategory.forValue(it.category.name),
                                    LabourType.forValue(it.type.name),
                                    money(it.amount),
                                )
                            },
                        heating =
                            s.heating?.let { h ->
                                CalculationHeating(
                                    heating = money(h.heating),
                                    hotWater = money(h.hotWater),
                                    total = traced(h.total, trace.keys.firstOrNull { it.value.startsWith("$t/heating/") }?.value),
                                    basis =
                                        if (ValueId("$t/heating/costSplit") in trace) {
                                            de.nela.contract.model.CalculationHeating.Basis.HEIZKOSTENV
                                        } else {
                                            de.nela.contract.model.CalculationHeating.Basis.METERING_SERVICE
                                        },
                                    splitByDays = h.splitByDays,
                                    provider = h.provider,
                                )
                            },
                        co2 =
                            s.co2?.let { c ->
                                CalculationCo2(
                                    landlordFraction = plain(c.landlordFraction),
                                    model = c.model,
                                    relief = traced(c.relief, "$t/co2/relief"),
                                    emissionsPerM2 = c.emissionsPerM2?.let(::plain),
                                    step = c.step,
                                )
                            },
                        suggestion =
                            s.suggestion?.let { p ->
                                CalculationSuggestion(
                                    currentOperatingCosts = money(p.currentOperatingCosts),
                                    currentHeating = money(p.currentHeating),
                                    suggestedOperatingCosts = money(p.suggestedOperatingCosts),
                                    suggestedHeating = money(p.suggestedHeating),
                                    surchargePercent = plain(p.surchargePercent),
                                    formula = trace[ValueId("$t/suggestion")]?.formula?.let(context::readable),
                                )
                            },
                    )
                }

        val summary = result.landlordSummary
        return Calculation(
            periodId = context.period.id,
            inputHash = draft.inputHash,
            ruleSetVersion = result.ruleSetVersion,
            engineVersion = result.engineVersion,
            hasBlockers = result.hasBlockers,
            warnings =
                result.warnings.map { w ->
                    val (kind, id) = target(w.code, w.subject)
                    CalculationWarning(
                        code = w.code,
                        severity = Severity.forValue(w.severity.name),
                        rule = w.rule,
                        message = context.readable(w.message),
                        acknowledged = CalculationService.entry(w.code, w.subject) in context.period.acknowledged,
                        subject = w.subject,
                        targetKind = kind,
                        targetId = id,
                    )
                },
            statements = statements,
            costs = costSplits(draft, trace),
            landlord =
                LandlordSummary(
                    totalCosts = money(summary.totalCosts),
                    recoveredFromTenants = money(summary.recoveredFromTenants),
                    vacancy = money(summary.vacancy),
                    nonPassable = money(summary.nonPassable),
                    notAgreed = money(summary.notAgreed),
                    unallocated = money(summary.unallocated),
                    co2 = money(summary.co2),
                    roundingDifference = money(summary.roundingDifference),
                    landlordShare = money(summary.landlordShare),
                ),
        )
    }

    /** Each cost split into the tenants' shares, the empty units' shares and the rest for the landlord (CA-02, CA-03). */
    private fun costSplits(
        draft: DraftCalculation,
        trace: Map<ValueId, TraceEntry>,
    ): List<CostSplit> =
        draft.input.costs
            .sortedWith(compareBy({ it.category.ordinal }, { it.description }, { it.id.value }))
            .map { cost ->
                val id = cost.id.value
                val inPeriod =
                    trace[ValueId("cost/$id/periodAmount")]?.value
                        ?: if (cost.billingPeriod == null) cost.amount.max(BigDecimal.ZERO) else BigDecimal.ZERO
                val total = cents(inPeriod)
                val tenants =
                    draft.result.statements
                        .flatMap { s -> s.lines.filter { it.costId == cost.id }.map { s.tenancyId.value to it.share } }
                        .groupBy({ it.first }, { it.second })
                        .mapValues { (_, shares) -> shares.fold(BigDecimal.ZERO, BigDecimal::add) }
                val vacancy =
                    trace
                        .filterKeys { it.value.startsWith("unit/") && it.value.endsWith("/vacancy/cost/$id/share") }
                        .values
                        .fold(BigDecimal.ZERO) { sum, entry -> sum + entry.value }
                        .let(::cents)
                val tenantSum = tenants.values.fold(BigDecimal.ZERO, BigDecimal::add)
                CostSplit(
                    costId = UUID.fromString(id),
                    category = CostCategory.forValue(cost.category.name),
                    description = cost.description,
                    total = money(total),
                    tenants = tenants.mapValues { money(it.value) },
                    vacancy = money(vacancy),
                    landlord = money(total - tenantSum - vacancy),
                )
            }

    /** Where the landlord fixes what a warning is about. */
    internal fun target(
        code: String,
        subject: String?,
    ): Pair<WarningTargetKind?, UUID?> {
        val parts = subject?.split('/') ?: return null to null
        val id = parts.getOrNull(1)?.let { runCatching { UUID.fromString(it) }.getOrNull() }
        return when (parts[0]) {
            "cost" -> WarningTargetKind.COST to id
            "unit" -> (if (code.startsWith("HEATING_")) WarningTargetKind.HEATING else WarningTargetKind.UNIT) to id
            "tenancy" -> WarningTargetKind.TENANCY to id
            "property" -> WarningTargetKind.PROPERTY to null
            "period" -> WarningTargetKind.PERIOD to null
            "co2" -> WarningTargetKind.CO2 to null
            "suggestion" -> WarningTargetKind.SUGGESTION to null
            else -> null to null
        }
    }

    private fun cents(value: BigDecimal): BigDecimal = value.setScale(2, RoundingMode.HALF_UP)

    fun money(value: BigDecimal): String = cents(value).toPlainString()

    fun plain(value: BigDecimal): String = value.stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it }.toPlainString()
}
