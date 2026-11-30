package de.nela.calc

import de.nela.calc.money.Amounts
import de.nela.calc.money.Fraction
import de.nela.calc.money.GermanFormat
import de.nela.calc.support.Fixtures.d
import de.nela.calc.support.Fixtures.m
import de.nela.calc.support.Fixtures.range
import de.nela.calc.time.DateRange
import org.junit.jupiter.api.Test
import java.math.BigInteger
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Day counting (CR-05), rounding (CR-04, N6) and German number formatting for trace texts. */
class BasicsTest {
    @Test
    fun `day counts include both ends and leap days`() {
        assertEquals(365, range("2027-01-01", "2027-12-31").days)
        assertEquals(366, range("2028-01-01", "2028-12-31").days)
        assertEquals(120, range("2027-01-01", "2027-04-30").days)
        assertEquals(1, range("2027-05-01", "2027-05-01").days)
    }

    @Test
    fun `ranges intersect, contain and clip`() {
        val year = range("2027-01-01", "2027-12-31")
        assertEquals(range("2027-01-01", "2027-06-30"), range("2026-07-01", "2027-06-30").intersect(year))
        assertNull(range("2026-01-01", "2026-12-31").intersect(year))
        assertTrue(range("2027-12-31", "2028-01-01").overlaps(year))
        assertFalse(range("2028-01-01", "2028-01-31").overlaps(year))
        assertTrue(d("2027-02-28") in year)
        assertFalse(d("2028-01-01") in year)
        assertEquals(range("2027-06-01", "2027-12-31"), DateRange.clipped(d("2027-06-01"), null, year))
        assertNull(DateRange.clipped(d("2027-06-01"), d("2027-05-31"), year))
        assertNull(DateRange.clipped(d("2028-02-01"), null, year))
        assertFailsWith<IllegalArgumentException> { range("2027-02-01", "2027-01-31") }
        assertEquals("2027-01-01..2027-12-31", year.toString())
    }

    @Test
    fun `month slices are clipped to the range`() {
        val slices = range("2027-03-15", "2027-05-10").monthSlices()
        assertEquals(
            listOf(range("2027-03-15", "2027-03-31"), range("2027-04-01", "2027-04-30"), range("2027-05-01", "2027-05-10")),
            slices,
        )
        assertEquals(29, range("2028-02-01", "2028-02-29").monthSlices().single().days)
    }

    @Test
    fun `cents are rounded half up from the exact value, without double rounding`() {
        assertEquals(m("0.13"), Amounts.cents(m("0.125")))
        assertEquals(m("-0.13"), Amounts.cents(m("-0.125")))
        assertEquals(m("2.68"), Amounts.cents(m("2.675")))
        // 0.12499999… must give 0.12; rounding to 4 decimals first (0.1250) would give 0.13.
        assertEquals(m("0.12"), Amounts.centsOf(m("124999"), m("1000000.01")))
        assertEquals(m("0.1250"), Amounts.internalOf(m("124999"), m("1000000.01")))
        assertEquals(m("10.00"), Amounts.sumCents(listOf(m("3.33"), m("3.33"), m("3.34"))))
        assertEquals(m("1.2346"), Amounts.internal(m("1.23455")))
    }

    @Test
    fun `fractions stay exact and reduce`() {
        val a = Fraction.of(m("80.00"), 17, 31)
        val b = Fraction.of(m("80"), 9, 1)
        assertEquals(m("763.87"), (a + b).toCents())
        assertEquals(m("43.8710"), a.toInternal())
        assertEquals(Fraction.of(BigInteger.ONE, BigInteger.TWO), Fraction.of(BigInteger.valueOf(-3), BigInteger.valueOf(-6)))
        assertEquals("1/2", Fraction.of(BigInteger.valueOf(2), BigInteger.valueOf(4)).toString())
        assertEquals(Fraction.ZERO, Fraction.of(BigInteger.ZERO, BigInteger.TEN))
        assertEquals(Fraction.of(BigInteger.valueOf(200), BigInteger.ONE), Fraction.of(m("1E+2"), 2, 1))
        assertEquals(Fraction.of(BigInteger.ONE, BigInteger.TWO).hashCode(), Fraction.of(BigInteger.TWO, BigInteger.valueOf(4)).hashCode())
        assertFalse(Fraction.ZERO.equals("0"))
        assertFailsWith<IllegalArgumentException> { Fraction.of(BigInteger.ONE, BigInteger.ZERO) }
    }

    @Test
    fun `German formatting`() {
        assertEquals("1.240,00 €", GermanFormat.euro(m("1240")))
        assertEquals("1.234.567,89 €", GermanFormat.euro(m("1234567.885")))
        assertEquals("-0,01 €", GermanFormat.euro(m("-0.01")))
        assertEquals("604,9315 €", GermanFormat.euroInternal(m("604.931506")))
        assertEquals("452,50 €", GermanFormat.euroExact(m("452.5000")))
        assertEquals("477,0929 €", GermanFormat.euroExact(m("477.0929")))
        assertEquals("72", GermanFormat.number(m("72.00")))
        assertEquals("72,5", GermanFormat.number(m("72.50")))
        assertEquals("1.825", GermanFormat.number(m("1825")))
        assertEquals("100", GermanFormat.number(m("1E+2")))
    }
}
