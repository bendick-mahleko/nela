package de.nela.calc.pipeline

import de.nela.calc.model.Cost
import de.nela.calc.money.Amounts
import de.nela.calc.money.GermanFormat
import de.nela.calc.time.DateRange
import java.math.BigDecimal

/** A cost's amounts that fall into the statement period, at 4 decimals (CR-03, CR-04). */
internal data class SpreadCost(
    val cost: Cost,
    /** The days of the cost inside the period: the billing period ∩ the statement period. */
    val range: DateRange?,
    val amount: BigDecimal,
    val passable: BigDecimal,
    val labour: BigDecimal,
) {
    val nonPassable: BigDecimal get() = amount - passable
}

/**
 * Pipeline step 3: costs whose billing period differs from the statement period (e.g. insurance
 * July–June) are apportioned by days (CE-04, CR-03). Costs without a billing period belong
 * wholly to the period. Invalid amounts (a blocker from step 1) are clamped so calculating goes on.
 */
internal object CostSpreading {
    fun spread(
        cost: Cost,
        period: DateRange,
        warnings: Warnings,
        trace: Trace,
    ): SpreadCost {
        val amount = cost.amount.max(BigDecimal.ZERO)
        val passable = cost.passableAmount.max(BigDecimal.ZERO).min(amount)
        val labour = cost.labourAmount.max(BigDecimal.ZERO).min(passable)
        val billing =
            cost.billingPeriod
                ?: return SpreadCost(cost, period, Amounts.internal(amount), Amounts.internal(passable), Amounts.internal(labour))

        val overlap = billing.intersect(period)
        if (overlap == null) {
            warnings.hint("COST_OUTSIDE_PERIOD", "CR-03", Ids.cost(cost.id), "cost" to cost.description)
            val zero = Amounts.internal(BigDecimal.ZERO)
            return SpreadCost(cost, null, zero, zero, zero)
        }
        val inPeriod = overlap.days
        val total = billing.days
        val spread =
            SpreadCost(
                cost,
                overlap,
                Amounts.internalOf(amount * inPeriod.toBigDecimal(), total.toBigDecimal()),
                Amounts.internalOf(passable * inPeriod.toBigDecimal(), total.toBigDecimal()),
                Amounts.internalOf(labour * inPeriod.toBigDecimal(), total.toBigDecimal()),
            )
        val billed = GermanFormat.euro(amount)
        val result = GermanFormat.euroInternal(spread.amount)
        trace.record(
            "${Ids.cost(cost.id)}/periodAmount",
            "${cost.description}: $billed × $inPeriod Tage / $total Tage = $result",
            spread.amount,
            mapOf("billingPeriod" to billing.toString(), "inPeriod" to overlap.toString()),
        )
        return spread
    }
}
