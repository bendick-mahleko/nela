package de.nela.calc.money

import java.math.BigDecimal

/**
 * German number formatting for trace texts ("1.240,00 €", "72,5 m²"). Written by hand because the
 * engine may not use java.text (design decision N3: JDK basics only, CalcPurityTest).
 */
public object GermanFormat {
    /** Euro amount with two decimals: `1.240,00 €`. */
    public fun euro(value: BigDecimal): String = "${grouped(Amounts.cents(value))} €"

    /** Euro amount with the 4 internal decimals: `604,9315 €`. */
    public fun euroInternal(value: BigDecimal): String = "${grouped(Amounts.internal(value))} €"

    /** Euro amount with two decimals, or with four when the value has more than two. */
    public fun euroExact(value: BigDecimal): String = if (value.stripTrailingZeros().scale() <= 2) euro(value) else euroInternal(value)

    /** A plain number without trailing zeros: `72`, `72,5`, `1.825`. */
    public fun number(value: BigDecimal): String {
        val stripped = value.stripTrailingZeros()
        return grouped(if (stripped.scale() < 0) stripped.setScale(0) else stripped)
    }

    /** A date as `31.12.2028` (no java.text, independent of the locale). */
    public fun date(value: java.time.LocalDate): String =
        "${value.dayOfMonth.toString().padStart(2, '0')}.${value.monthValue.toString().padStart(2, '0')}.${value.year}"

    private fun grouped(value: BigDecimal): String {
        val plain = value.abs().toPlainString()
        val intPart = plain.substringBefore('.')
        val fraction = plain.substringAfter('.', "")
        val groupedInt =
            intPart
                .reversed()
                .chunked(3)
                .joinToString(".")
                .reversed()
        val sign = if (value.signum() < 0) "-" else ""
        return if (fraction.isEmpty()) "$sign$groupedInt" else "$sign$groupedInt,$fraction"
    }
}
