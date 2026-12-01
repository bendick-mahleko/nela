package de.nela.calc

import de.nela.calc.model.HeatingShare
import de.nela.calc.model.LandlordSummary
import de.nela.calc.model.PeriodInput
import de.nela.calc.model.PeriodResult
import de.nela.calc.model.PrepaymentTotals
import de.nela.calc.model.TenantStatement
import de.nela.calc.money.Amounts
import de.nela.calc.money.GermanFormat
import de.nela.calc.pipeline.Allocation
import de.nela.calc.pipeline.Co2
import de.nela.calc.pipeline.CostSpreading
import de.nela.calc.pipeline.Heating
import de.nela.calc.pipeline.HeatingCostSplitStep
import de.nela.calc.pipeline.HeatingPool
import de.nela.calc.pipeline.InputCheck
import de.nela.calc.pipeline.Ledger
import de.nela.calc.pipeline.MeterConsumption
import de.nela.calc.pipeline.PassableFilter
import de.nela.calc.pipeline.Prepayments
import de.nela.calc.pipeline.Suggestion
import de.nela.calc.pipeline.Timeline
import de.nela.calc.pipeline.Trace
import de.nela.calc.pipeline.Warnings
import de.nela.calc.rules.RuleSet

/**
 * The calculation engine (Software Design §4): one pure function. A complete, immutable input
 * snapshot goes in; statements, warnings and a trace for every number come out. It reads no
 * database and no clock, so the same input always gives the same result.
 */
public interface StatementEngine {
    public fun calculate(
        input: PeriodInput,
        rules: RuleSet,
    ): PeriodResult

    public companion object {
        public fun create(): StatementEngine = Pipeline
    }
}

/** The ten pipeline steps of Software Design §4, in order. */
internal object Pipeline : StatementEngine {
    override fun calculate(
        input: PeriodInput,
        rules: RuleSet,
    ): PeriodResult {
        val warnings = Warnings(rules)
        val trace = Trace()
        val ledger = Ledger()
        val period = input.period
        val periodDays = period.days

        // 1. Check input.
        InputCheck.check(input, rules, warnings)
        // 2. Build the occupancy timeline.
        val timeline = Timeline.build(input)
        // Consumption from meter readings (PT-05), calculated when a key or the heating split needs it.
        val meters = MeterConsumption(input, timeline, rules, warnings, trace)
        val heatingSplit = HeatingCostSplitStep.active(input, rules)
        val heatingPool = HeatingPool()

        input.costs.sortedBy { it.id.value }.forEach { cost ->
            // 3. Spread costs into the period.
            val spread = CostSpreading.spread(cost, period, warnings, trace)
            ledger.totalCosts += Amounts.cents(spread.amount)
            // 4. Filter passable costs; 5. allocate.
            val amount = PassableFilter.apply(spread, rules, input.heating != null, ledger, warnings) ?: return@forEach
            if (heatingSplit && cost.category.isHeating) {
                heatingPool.add(spread, amount)
                return@forEach
            }
            Allocation.allocate(spread, amount, timeline, input.units, periodDays, rules, ledger, warnings, trace, meters)
        }

        // 6. Heating and hot water.
        val vacancyBeforeHeating = ledger.vacancy
        Heating.apply(input, timeline, rules, ledger, warnings, trace)
        if (heatingSplit) HeatingCostSplitStep.apply(input, timeline, rules, heatingPool, meters, ledger, warnings, trace)
        val vacancyHeating = ledger.vacancy - vacancyBeforeHeating
        // 7. CO2 split.
        val co2 = Co2.apply(input, rules, ledger, vacancyHeating, warnings, trace)

        // 8. Prepayments and balance; 9. extras (§ 35a, suggested prepayments).
        val statements =
            timeline.tenancies.map { party ->
                val tenancy = party.tenancy
                val id = tenancy.id
                val lines = ledger.lines[id].orEmpty().sortedWith(compareBy({ it.category.ordinal }, { it.costId.value }))
                val operating = Amounts.sumCents(lines.map { it.share })
                val heatingAmounts = ledger.heating[id]
                val relief = co2[id]?.relief ?: Amounts.ZERO_CENTS
                val heatingCosts = (heatingAmounts?.total ?: Amounts.ZERO_CENTS) - relief
                val total = operating + heatingCosts
                val sums = Prepayments.sum(tenancy, party.range, trace)
                val prepaid = sums.operatingCosts + sums.heating
                val balance = total - prepaid
                trace.record(
                    "tenancy/$id/balance",
                    listOf(total, prepaid, balance).map(GermanFormat::euro).let { (t, p, b) ->
                        "Saldo: Kosten $t − Vorauszahlungen $p = $b"
                    },
                    balance,
                )
                TenantStatement(
                    tenancyId = id,
                    unitId = party.unit.id,
                    tenantNames = tenancy.tenantNames,
                    billedRange = party.range,
                    lines = lines,
                    heating =
                        heatingAmounts?.let {
                            HeatingShare(it.heating, it.hotWater, it.total, input.heating?.provider, it.splitByDays)
                        },
                    co2 = co2[id],
                    operatingCosts = operating,
                    heatingCosts = heatingCosts,
                    totalCosts = total,
                    prepayments = PrepaymentTotals(sums.operatingCosts, sums.heating, prepaid),
                    balance = balance,
                    labour = ledger.labour[id].orEmpty().sortedWith(compareBy({ it.category.ordinal }, { it.costId.value })),
                    suggestion =
                        Suggestion.suggest(
                            tenancy,
                            party.range,
                            period,
                            operating,
                            heatingCosts,
                            input.suggestion,
                            rules.maxSurchargePercent,
                            trace,
                        ),
                )
            }

        // 10. Round and reconcile (CR-04): what the cent rounding of the lines left goes to the landlord.
        val recovered = Amounts.sumCents(statements.map { it.totalCosts })
        val allocated = recovered + ledger.vacancy + ledger.nonPassable + ledger.notAgreed + ledger.unallocated + ledger.co2
        val rounding = ledger.totalCosts - allocated
        trace.record(
            "landlord/roundingDifference",
            listOf(ledger.totalCosts, allocated, rounding)
                .map(GermanFormat::euro)
                .let { (t, a, r) -> "Rundungsdifferenz: Gesamtkosten $t − verteilte Beträge $a = $r" },
            rounding,
        )
        val summary =
            LandlordSummary(
                totalCosts = ledger.totalCosts,
                recoveredFromTenants = recovered,
                vacancy = ledger.vacancy,
                nonPassable = ledger.nonPassable,
                notAgreed = ledger.notAgreed,
                unallocated = ledger.unallocated,
                co2 = ledger.co2,
                roundingDifference = rounding,
            )
        return PeriodResult(
            statements = statements,
            landlordSummary = summary,
            warnings = warnings.sorted(),
            trace = trace.entries(),
            ruleSetVersion = rules.version,
            engineVersion = NelaCalc.ENGINE_VERSION,
        )
    }
}
