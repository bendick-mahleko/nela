package de.nela.calc.pipeline

import de.nela.calc.model.Prepayment
import de.nela.calc.model.PrepaymentSuggestion
import de.nela.calc.model.SuggestionOptions
import de.nela.calc.model.Tenancy
import de.nela.calc.money.Amounts
import de.nela.calc.money.Fraction
import de.nela.calc.money.GermanFormat
import de.nela.calc.time.DateRange
import java.math.BigDecimal
import java.math.RoundingMode

internal data class PrepaymentSums(
    val operatingCosts: BigDecimal,
    val heating: BigDecimal,
)

/**
 * Pipeline step 8 (CR-06, CA-07): prepayments are counted by month due within the tenancy's days
 * in the period; partial months count pro rata by days (monthly amount × days / days in month).
 * When the amount changes, each part of a month counts with the amount valid then. The sum is
 * exact (fractions) and rounded to cents once.
 */
internal object Prepayments {
    fun sum(
        tenancy: Tenancy,
        billed: DateRange,
        trace: Trace,
    ): PrepaymentSums {
        var operating = Fraction.ZERO
        var heating = Fraction.ZERO
        val terms = mutableListOf<String>()
        val entries = tenancy.prepayments.sortedBy { it.validFrom }
        billed.monthSlices().forEach { month ->
            val monthLength = month.start.lengthOfMonth().toLong()
            entries.forEachIndexed { i, entry ->
                val validTo = entries.getOrNull(i + 1)?.validFrom?.minusDays(1)
                val validity = DateRange.clipped(entry.validFrom, validTo, month) ?: return@forEachIndexed
                val days = validity.days
                operating += Fraction.of(entry.operatingCosts, days, monthLength)
                heating += Fraction.of(entry.heating, days, monthLength)
                terms += term(entry, validity, days, monthLength)
            }
        }
        val sums = PrepaymentSums(operating.toCents(), heating.toCents())
        trace.record(
            "${Ids.tenancy(tenancy.id)}/prepayments",
            "Vorauszahlungen: ${terms.joinToString(" + ")} = ${GermanFormat.euro(sums.operatingCosts + sums.heating)}",
            sums.operatingCosts + sums.heating,
            mapOf("operatingCosts" to sums.operatingCosts.toPlainString(), "heating" to sums.heating.toPlainString()),
        )
        return sums
    }

    private fun term(
        entry: Prepayment,
        validity: DateRange,
        days: Long,
        monthLength: Long,
    ): String {
        val monthly = GermanFormat.euro(entry.operatingCosts + entry.heating)
        val month = "${validity.start.monthValue.toString().padStart(2, '0')}/${validity.start.year}"
        return if (days == monthLength) "$month: $monthly" else "$month: $monthly × $days/$monthLength"
    }

    /** The monthly amounts valid on [date], or null if no entry is valid yet. */
    fun current(
        tenancy: Tenancy,
        date: java.time.LocalDate,
    ): Prepayment? = tenancy.prepayments.filter { !it.validFrom.isAfter(date) }.maxByOrNull { it.validFrom }
}

/**
 * Pipeline step 9b (CA-08): suggested new monthly prepayments = the tenancy's costs, scaled to
 * the whole period if it lived there for only part of it, / 12, plus the optional surcharge,
 * rounded to [SuggestionOptions.roundTo]. Only for tenancies still running at the period's end.
 */
internal object Suggestion {
    fun suggest(
        tenancy: Tenancy,
        billed: DateRange,
        period: DateRange,
        operatingCosts: BigDecimal,
        heatingCosts: BigDecimal,
        options: SuggestionOptions,
        maxSurcharge: BigDecimal,
        trace: Trace,
    ): PrepaymentSuggestion? {
        if (tenancy.end != null && !tenancy.end.isAfter(period.endInclusive)) return null
        val surcharge = options.surchargePercent.max(BigDecimal.ZERO).min(maxSurcharge)
        val roundTo = options.roundTo.takeIf { it.signum() > 0 } ?: BigDecimal.ONE
        val current = Prepayments.current(tenancy, period.endInclusive)
        val operating = monthly(operatingCosts, billed.days, period.days, surcharge, roundTo)
        val heating = monthly(heatingCosts, billed.days, period.days, surcharge, roundTo)
        val factor = "${period.days}/${billed.days} / 12 × (100 + ${GermanFormat.number(surcharge)}) %"
        val operatingText = "Betriebskosten ${GermanFormat.euro(operatingCosts)} × $factor = ${GermanFormat.euro(operating)}"
        val heatingText = "Heizung ${GermanFormat.euro(heatingCosts)} × $factor = ${GermanFormat.euro(heating)}"
        trace.record(
            "${Ids.tenancy(tenancy.id)}/suggestion",
            "Neue Vorauszahlung: $operatingText; $heatingText",
            operating + heating,
        )
        return PrepaymentSuggestion(
            currentOperatingCosts = Amounts.cents(current?.operatingCosts ?: BigDecimal.ZERO),
            currentHeating = Amounts.cents(current?.heating ?: BigDecimal.ZERO),
            suggestedOperatingCosts = operating,
            suggestedHeating = heating,
            surchargePercent = surcharge,
        )
    }

    /** costs × periodDays / billedDays / 12 × (100 + surcharge) / 100, rounded to a multiple of [roundTo]. */
    internal fun monthly(
        costs: BigDecimal,
        billedDays: Long,
        periodDays: Long,
        surcharge: BigDecimal,
        roundTo: BigDecimal,
    ): BigDecimal {
        val numerator = costs * periodDays.toBigDecimal() * (BigDecimal(100) + surcharge)
        val denominator = billedDays.toBigDecimal() * BigDecimal(1200) * roundTo
        val steps = numerator.divide(denominator, 0, RoundingMode.HALF_UP)
        return Amounts.cents(steps * roundTo)
    }
}
