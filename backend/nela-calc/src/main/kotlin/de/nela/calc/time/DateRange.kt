package de.nela.calc.time

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * A range of calendar days, both ends included (Software Design §4: "Day counts include both
 * start and end date"). Leap years count 366 days because every day is counted (CR-05).
 * Time zones play no role.
 */
public data class DateRange(
    val start: LocalDate,
    val endInclusive: LocalDate,
) {
    init {
        require(!endInclusive.isBefore(start)) { "Range ends before it starts: $start..$endInclusive" }
    }

    /** Number of days, both ends included. */
    public val days: Long get() = ChronoUnit.DAYS.between(start, endInclusive) + 1

    public operator fun contains(date: LocalDate): Boolean = !date.isBefore(start) && !date.isAfter(endInclusive)

    /** The days both ranges share, or null if they share none. */
    public fun intersect(other: DateRange): DateRange? {
        val s = maxOf(start, other.start)
        val e = minOf(endInclusive, other.endInclusive)
        return if (e.isBefore(s)) null else DateRange(s, e)
    }

    public fun overlaps(other: DateRange): Boolean = intersect(other) != null

    /** The calendar months this range touches, each clipped to the range. */
    public fun monthSlices(): List<DateRange> {
        val slices = mutableListOf<DateRange>()
        var cursor = start
        while (!cursor.isAfter(endInclusive)) {
            val monthEnd = cursor.withDayOfMonth(cursor.lengthOfMonth())
            val sliceEnd = minOf(monthEnd, endInclusive)
            slices += DateRange(cursor, sliceEnd)
            cursor = sliceEnd.plusDays(1)
        }
        return slices
    }

    override fun toString(): String = "$start..$endInclusive"

    public companion object {
        /** A range from [start] to an open end, clipped to [within]; null if it doesn't reach into it. */
        public fun clipped(
            start: LocalDate,
            endInclusive: LocalDate?,
            within: DateRange,
        ): DateRange? {
            val end = endInclusive ?: within.endInclusive
            if (end.isBefore(start)) return null
            return DateRange(start, end).intersect(within)
        }
    }
}
