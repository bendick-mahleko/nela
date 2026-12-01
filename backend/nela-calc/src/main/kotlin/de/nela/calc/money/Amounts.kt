package de.nela.calc.money

import java.math.BigDecimal
import java.math.BigInteger
import java.math.RoundingMode

/**
 * Money rules (design decision N6, CR-04).
 *
 * - Amounts are [BigDecimal], never floating point.
 * - Stored intermediate amounts (e.g. a cost spread into the period) keep 4 decimals.
 * - Every result line is rounded to cents once, with [RoundingMode.HALF_UP], directly from the
 *   exact value of its formula (no double rounding via the 4-decimal value).
 * - Differences that rounding leaves are shown on the landlord summary.
 */
public object Amounts {
    public const val INTERNAL_SCALE: Int = 4
    public const val CENT_SCALE: Int = 2
    public val ROUNDING: RoundingMode = RoundingMode.HALF_UP

    public val ZERO_CENTS: BigDecimal = BigDecimal.ZERO.setScale(CENT_SCALE)

    /** Rounds to the 4-decimal internal precision. */
    public fun internal(value: BigDecimal): BigDecimal = value.setScale(INTERNAL_SCALE, ROUNDING)

    /** Rounds to cents (line end). */
    public fun cents(value: BigDecimal): BigDecimal = value.setScale(CENT_SCALE, ROUNDING)

    /** `numerator / denominator`, rounded once to cents from the exact quotient. */
    public fun centsOf(
        numerator: BigDecimal,
        denominator: BigDecimal,
    ): BigDecimal = numerator.divide(denominator, CENT_SCALE, ROUNDING)

    /** `numerator / denominator`, rounded once to 4 decimals from the exact quotient. */
    public fun internalOf(
        numerator: BigDecimal,
        denominator: BigDecimal,
    ): BigDecimal = numerator.divide(denominator, INTERNAL_SCALE, ROUNDING)

    public fun sumCents(values: Iterable<BigDecimal>): BigDecimal = values.fold(ZERO_CENTS) { acc, v -> acc + v }
}

/**
 * An exact rational number, for sums whose terms don't terminate as decimals (e.g. prepayments
 * for partial months: monthly amount × days / days in month). Rounded once at the end.
 */
public class Fraction private constructor(
    public val numerator: BigInteger,
    public val denominator: BigInteger,
) {
    public operator fun plus(other: Fraction): Fraction =
        of(numerator * other.denominator + other.numerator * denominator, denominator * other.denominator)

    public operator fun minus(other: Fraction): Fraction =
        of(numerator * other.denominator - other.numerator * denominator, denominator * other.denominator)

    public operator fun times(other: Fraction): Fraction = of(numerator * other.numerator, denominator * other.denominator)

    public operator fun div(other: Fraction): Fraction = of(numerator * other.denominator, denominator * other.numerator)

    public val signum: Int get() = numerator.signum()

    /** `value × this`, rounded once to cents from the exact result. */
    public fun timesToCents(value: BigDecimal): BigDecimal = Amounts.centsOf(value * BigDecimal(numerator), BigDecimal(denominator))

    public fun toCents(): BigDecimal = Amounts.centsOf(BigDecimal(numerator), BigDecimal(denominator))

    public fun toInternal(): BigDecimal = Amounts.internalOf(BigDecimal(numerator), BigDecimal(denominator))

    override fun equals(other: Any?): Boolean = other is Fraction && numerator == other.numerator && denominator == other.denominator

    override fun hashCode(): Int = 31 * numerator.hashCode() + denominator.hashCode()

    override fun toString(): String = "$numerator/$denominator"

    public companion object {
        public val ZERO: Fraction = Fraction(BigInteger.ZERO, BigInteger.ONE)

        public fun of(
            numerator: BigInteger,
            denominator: BigInteger,
        ): Fraction {
            require(denominator.signum() != 0) { "Denominator is zero" }
            val sign = denominator.signum().toBigInteger()
            val gcd = numerator.gcd(denominator).takeIf { it.signum() != 0 } ?: BigInteger.ONE
            return Fraction(numerator / gcd * sign, denominator / gcd * sign)
        }

        public fun of(
            numerator: Long,
            denominator: Long,
        ): Fraction = of(numerator.toBigInteger(), denominator.toBigInteger())

        /** The exact value of a decimal. */
        public fun of(value: BigDecimal): Fraction = of(value, 1, 1)

        /** `value × multiplier / divisor` with a decimal [value]. */
        public fun of(
            value: BigDecimal,
            multiplier: Long,
            divisor: Long,
        ): Fraction {
            val unscaled = value.unscaledValue() * multiplier.toBigInteger()
            val scale = BigInteger.TEN.pow(value.scale().coerceAtLeast(0))
            val scaled = if (value.scale() < 0) unscaled * BigInteger.TEN.pow(-value.scale()) else unscaled
            return of(scaled, scale * divisor.toBigInteger())
        }
    }
}
