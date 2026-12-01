package de.nela.calc.pipeline

import de.nela.calc.model.Consumer
import de.nela.calc.model.Meter
import de.nela.calc.model.MeterReading
import de.nela.calc.model.MeterType
import de.nela.calc.model.PeriodInput
import de.nela.calc.model.RentalUnit
import de.nela.calc.money.Fraction
import de.nela.calc.money.GermanFormat
import de.nela.calc.rules.RuleSet
import de.nela.calc.time.DateRange
import java.math.BigDecimal
import java.time.LocalDate

/**
 * PT-05: consumption per tenancy and vacancy from the units' meter readings. A unit's period is
 * cut at every change of party (tenancy A, vacancy, tenancy B); each cut needs a reading, taken on
 * the last day before it or on the day itself. Consumption between two readings is the difference;
 * where a reading at a tenant change is missing, the difference is split by days (with a hint, as
 * § 9b HeizkostenV does for heating). Missing readings at the start or end of the period, or a value
 * that goes down, are blockers; the meter then counts nothing, so calculating goes on.
 *
 * Party values keep 4 decimals (ADR 0005), rounded once from the exact sum.
 */
internal class MeterConsumption(
    private val input: PeriodInput,
    private val timeline: Timeline,
    private val rules: RuleSet,
    private val warnings: Warnings,
    private val trace: Trace,
) {
    private val ofUnits = mutableMapOf<MeterType, Map<Consumer, BigDecimal>>()
    private val ofBuilding = mutableMapOf<MeterType, BigDecimal?>()
    private val period = input.period

    /** Consumption per tenancy and vacancy, from the unit meters of [type]. */
    fun ofUnits(type: MeterType): Map<Consumer, BigDecimal> = ofUnits.getOrPut(type) { computeUnits(type) }

    /** Sum over all tenancies and vacancies of [ofUnits]. */
    fun totalOfUnits(type: MeterType): BigDecimal = ofUnits(type).values.fold(BigDecimal.ZERO) { acc, v -> acc + v }

    /** Consumption of the building meters (no unit) of [type] in the period, or null if there are none. */
    fun ofBuilding(type: MeterType): BigDecimal? =
        if (type in
            ofBuilding
        ) {
            ofBuilding[type]
        } else {
            computeBuilding(type).also { ofBuilding[type] = it }
        }

    private data class Slice(
        val party: Party,
        val range: DateRange,
    )

    private fun computeUnits(type: MeterType): Map<Consumer, BigDecimal> {
        val result = LinkedHashMap<Consumer, BigDecimal>()
        val unitLabel = rules.meterUnit(type)
        input.units.sortedBy { it.id.value }.forEach { unit ->
            val slices = slices(unit)
            if (slices.isEmpty()) return@forEach
            val meters = input.meters.filter { it.unitId == unit.id && it.type == type }.sortedBy { it.id.value }
            val totals = LinkedHashMap<Party, Fraction>()
            val texts = LinkedHashMap<Party, MutableList<String>>()
            if (meters.isEmpty()) {
                warnings.blocker(
                    "METER_MISSING",
                    "PT-05",
                    "${Ids.unit(unit.id)}/meters/$type",
                    "unit" to unit.id.value,
                    "meterType" to rules.meterTypeLabel(type),
                )
            }
            meters.forEach { meter -> add(meter, unit, slices, totals, texts) }
            slices.map { it.party }.distinct().forEach { party ->
                val value = (totals[party] ?: Fraction.ZERO).toInternal()
                result[consumer(party)] = value
                val parts = texts[party].orEmpty()
                val sum = if (parts.size == 1) "" else " = ${GermanFormat.number(value)} $unitLabel"
                trace.record(
                    "meters/$type/${consumerId(party)}",
                    "Verbrauch ${rules.meterTypeLabel(type)} Wohnung ${unit.id} (${partyName(party)}): " +
                        (parts.joinToString("; ").ifEmpty { "kein Zähler erfasst, 0 $unitLabel" }) + sum,
                    value,
                )
            }
        }
        return result
    }

    /** Adds one meter's consumption to the parties of its unit. */
    private fun add(
        meter: Meter,
        unit: RentalUnit,
        slices: List<Slice>,
        totals: MutableMap<Party, Fraction>,
        texts: MutableMap<Party, MutableList<String>>,
    ) {
        val boundaries = listOf(period.start) + slices.drop(1).map { it.range.start } + listOf(period.endInclusive.plusDays(1))
        val readings = boundaries.map { reading(meter, it) }
        val unitLabel = rules.meterUnit(meter.type)
        val missing = listOf(0, boundaries.lastIndex).filter { readings[it] == null }
        if (missing.isNotEmpty()) {
            missing.forEach { i -> missingReading(meter, unit.id.value, boundaries[i]) }
            slices.forEach { texts.getOrPut(it.party) { mutableListOf() } += "Zähler „${meter.label}“: Stand fehlt" }
            return
        }
        val available = readings.indices.filter { readings[it] != null }
        available.zipWithNext().forEach { (a, b) ->
            val from = readings[a]!!
            val to = readings[b]!!
            var diff = to.value - from.value
            if (diff.signum() < 0) {
                warnings.blocker(
                    "METER_READING_DECREASING",
                    "PT-05",
                    "meter/${meter.id}/${to.date}",
                    "meter" to meter.label,
                    "unit" to unit.id.value,
                    "date" to GermanFormat.date(to.date),
                )
                diff = BigDecimal.ZERO
            }
            val segment = slices.subList(a, b)
            val difference =
                "Zähler „${meter.label}“: ${GermanFormat.number(to.value)} (${GermanFormat.date(to.date)}) − " +
                    "${GermanFormat.number(from.value)} (${GermanFormat.date(from.date)}) = ${GermanFormat.number(diff)} $unitLabel"
            if (segment.size == 1) {
                val slice = segment.single()
                totals[slice.party] = (totals[slice.party] ?: Fraction.ZERO) + Fraction.of(diff)
                texts.getOrPut(slice.party) { mutableListOf() } += difference
                return@forEach
            }
            warnings.hint("METER_SPLIT_BY_DAYS", "PT-05", "meter/${meter.id}", "meter" to meter.label, "unit" to unit.id.value)
            val segmentDays = segment.sumOf { it.range.days }
            segment.forEach { slice ->
                val part = Fraction.of(diff) * Fraction.of(slice.range.days, segmentDays)
                totals[slice.party] = (totals[slice.party] ?: Fraction.ZERO) + part
                texts.getOrPut(slice.party) { mutableListOf() } +=
                    "$difference × ${slice.range.days}/$segmentDays Tage = ${GermanFormat.number(part.toInternal())} $unitLabel"
            }
        }
    }

    private fun computeBuilding(type: MeterType): BigDecimal? {
        val meters = input.meters.filter { it.unitId == null && it.type == type }.sortedBy { it.id.value }
        if (meters.isEmpty()) return null
        val unitLabel = rules.meterUnit(type)
        val parts = mutableListOf<String>()
        var total = BigDecimal.ZERO
        meters.forEach { meter ->
            val from = reading(meter, period.start)
            val to = reading(meter, period.endInclusive.plusDays(1))
            if (from == null) missingReading(meter, BUILDING, period.start)
            if (to == null) missingReading(meter, BUILDING, period.endInclusive.plusDays(1))
            if (from == null || to == null) {
                parts += "Zähler „${meter.label}“: Stand fehlt"
                return@forEach
            }
            var diff = to.value - from.value
            if (diff.signum() < 0) {
                warnings.blocker(
                    "METER_READING_DECREASING",
                    "PT-05",
                    "meter/${meter.id}/${to.date}",
                    "meter" to meter.label,
                    "unit" to BUILDING,
                    "date" to GermanFormat.date(to.date),
                )
                diff = BigDecimal.ZERO
            }
            total += diff
            parts +=
                "Zähler „${meter.label}“: ${GermanFormat.number(to.value)} (${GermanFormat.date(to.date)}) − " +
                "${GermanFormat.number(from.value)} (${GermanFormat.date(from.date)}) = ${GermanFormat.number(diff)} $unitLabel"
        }
        trace.record(
            "meters/$type/building",
            "Verbrauch ${rules.meterTypeLabel(type)} Gebäude: ${parts.joinToString("; ")}" +
                (if (parts.size == 1) "" else " = ${GermanFormat.number(total)} $unitLabel"),
            total,
        )
        return total
    }

    private fun missingReading(
        meter: Meter,
        unit: String,
        boundary: LocalDate,
    ) {
        val day = boundary.minusDays(1)
        warnings.blocker(
            "METER_READING_MISSING",
            "PT-05",
            "meter/${meter.id}/$day",
            "meter" to meter.label,
            "unit" to unit,
            "date" to GermanFormat.date(day),
        )
    }

    /** The reading for the cut before [boundary]: on the day before it, or on the day itself. */
    private fun reading(
        meter: Meter,
        boundary: LocalDate,
    ): MeterReading? =
        meter.readings.firstOrNull { it.date == boundary.minusDays(1) }
            ?: meter.readings.firstOrNull { it.date == boundary }

    /** The unit's tenancy and vacancy ranges in date order. */
    private fun slices(unit: RentalUnit): List<Slice> =
        timeline
            .ofUnit(unit.id)
            .flatMap { party ->
                when (party) {
                    is TenancyParty -> listOf(Slice(party, party.range))
                    is VacancyParty -> party.ranges.map { Slice(party, it) }
                }
            }.sortedBy { it.range.start }

    companion object {
        const val BUILDING = "Gebäude"

        fun consumer(party: Party): Consumer =
            when (party) {
                is TenancyParty -> Consumer.OfTenancy(party.tenancy.id)
                is VacancyParty -> Consumer.OfVacancy(party.unit.id)
            }

        fun consumerId(party: Party): String =
            when (party) {
                is TenancyParty -> Ids.tenancy(party.tenancy.id)
                is VacancyParty -> "${Ids.unit(party.unit.id)}/vacancy"
            }

        fun partyName(party: Party): String =
            when (party) {
                is TenancyParty -> party.tenancy.id.value
                is VacancyParty -> "Leerstand"
            }
    }
}
