package de.nela.calc.pipeline

import de.nela.calc.model.PeriodInput
import de.nela.calc.model.RentalUnit
import de.nela.calc.model.Tenancy
import de.nela.calc.model.UnitId
import de.nela.calc.time.DateRange

/** Somebody who gets a share: a tenancy for its days, or a unit for its vacant days. */
internal sealed interface Party {
    val unit: RentalUnit
    val days: Long
}

internal data class TenancyParty(
    val tenancy: Tenancy,
    override val unit: RentalUnit,
    val range: DateRange,
) : Party {
    override val days: Long get() = range.days
}

internal data class VacancyParty(
    override val unit: RentalUnit,
    val ranges: List<DateRange>,
) : Party {
    override val days: Long get() = ranges.sumOf { it.days }
}

/**
 * Pipeline step 2: for each unit, the period split into day ranges of tenancy A, vacancy,
 * tenancy B. Every unit is covered on every day, so the key units of a static key add up to
 * the key value × period days. Overlapping tenancies (a blocker) are clipped so no day counts twice.
 */
internal class Timeline(
    val tenancies: List<TenancyParty>,
    val vacancies: List<VacancyParty>,
) {
    /** Tenancies first, both sorted by unit id and start: independent of the input order. */
    val parties: List<Party> get() = tenancies + vacancies

    fun tenancy(id: de.nela.calc.model.TenancyId): TenancyParty? = tenancies.firstOrNull { it.tenancy.id == id }

    fun vacancy(unitId: UnitId): VacancyParty? = vacancies.firstOrNull { it.unit.id == unitId }

    /** All parties of one unit in date order (for splitting unit results by days). */
    fun ofUnit(unitId: UnitId): List<Party> = parties.filter { it.unit.id == unitId }

    companion object {
        fun build(input: PeriodInput): Timeline {
            val period = input.period
            val tenancies = mutableListOf<TenancyParty>()
            val vacancies = mutableListOf<VacancyParty>()
            input.units.sortedBy { it.id.value }.forEach { unit ->
                val occupied = mutableListOf<TenancyParty>()
                var nextFree = period.start
                input.tenancies
                    .filter { it.unitId == unit.id && (it.end == null || !it.end.isBefore(it.start)) }
                    .sortedWith(compareBy({ it.start }, { it.id.value }))
                    .forEach { t ->
                        val start = maxOf(t.start, nextFree)
                        val range = DateRange.clipped(start, t.end, period)
                        if (range != null) {
                            occupied += TenancyParty(t, unit, range)
                            nextFree = range.endInclusive.plusDays(1)
                        }
                    }
                tenancies += occupied
                val gaps = gaps(period, occupied.map { it.range })
                if (gaps.isNotEmpty()) vacancies += VacancyParty(unit, gaps)
            }
            return Timeline(tenancies, vacancies)
        }

        /** Day ranges of [period] not covered by [occupied] (sorted, non-overlapping). */
        internal fun gaps(
            period: DateRange,
            occupied: List<DateRange>,
        ): List<DateRange> {
            val result = mutableListOf<DateRange>()
            var cursor = period.start
            occupied.sortedBy { it.start }.forEach { r ->
                if (r.start.isAfter(cursor)) result += DateRange(cursor, r.start.minusDays(1))
                if (!r.endInclusive.isBefore(cursor)) cursor = r.endInclusive.plusDays(1)
            }
            if (!cursor.isAfter(period.endInclusive)) result += DateRange(cursor, period.endInclusive)
            return result
        }
    }
}
