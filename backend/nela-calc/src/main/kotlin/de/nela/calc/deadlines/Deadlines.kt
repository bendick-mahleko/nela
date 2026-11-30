package de.nela.calc.deadlines

import de.nela.calc.time.DateRange
import java.time.LocalDate
import java.time.YearMonth

/**
 * Statement deadlines (BR-01, BR-02, AC-01), used by the deadlines module (Stage 8) and the cover
 * letter (Stage 7). ⚖ The month arithmetic follows § 188 Abs. 2 BGB; confirm with the lawyer.
 */
public object Deadlines {
    /**
     * BR-01 (§ 556 Abs. 3 BGB): the statement must reach the tenant by the end of the twelfth month
     * after the period. A period ending on the last day of a month is due on the last day of the
     * twelfth month after it (31 Dec 2027 → 31 Dec 2028, 28 Feb 2027 → 29 Feb 2028).
     */
    public fun statementDue(period: DateRange): LocalDate {
        val end = period.endInclusive
        return if (end == YearMonth.from(end).atEndOfMonth()) YearMonth.from(end).plusMonths(12).atEndOfMonth() else end.plusMonths(12)
    }

    /** BR-02: the tenant may object until twelve months after receiving the statement. */
    public fun objectionUntil(receivedOn: LocalDate): LocalDate = receivedOn.plusMonths(12)

    /** AC-01: reminders 3 months, 1 month and 2 weeks before the statement is due. */
    public fun reminderDates(due: LocalDate): List<LocalDate> = listOf(due.minusMonths(3), due.minusMonths(1), due.minusWeeks(2))
}
