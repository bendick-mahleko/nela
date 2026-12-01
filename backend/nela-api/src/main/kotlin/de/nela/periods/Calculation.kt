package de.nela.periods

import de.nela.calc.NelaCalc
import de.nela.calc.StatementEngine
import de.nela.calc.model.Co2Input
import de.nela.calc.model.CostCategory
import de.nela.calc.model.HeatingInput
import de.nela.calc.model.HeatingResult
import de.nela.calc.model.Meter
import de.nela.calc.model.MeterId
import de.nela.calc.model.MeterReading
import de.nela.calc.model.PeriodInput
import de.nela.calc.model.PeriodResult
import de.nela.calc.model.Prepayment
import de.nela.calc.model.Property
import de.nela.calc.model.RentalUnit
import de.nela.calc.model.Severity
import de.nela.calc.model.SuggestionOptions
import de.nela.calc.model.Tenancy
import de.nela.calc.model.TenancyId
import de.nela.calc.model.UnitId
import de.nela.calc.rules.RuleFeature
import de.nela.calc.time.DateRange
import de.nela.costs.CostInputs
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import de.nela.properties.PropertyDirectory
import de.nela.properties.UnitRow
import de.nela.tenancies.TenancyDirectory
import de.nela.tenancies.TenancyRow
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import java.security.MessageDigest
import java.time.LocalDate
import java.util.Collections
import java.util.HexFormat
import java.util.UUID

/** What the screens need besides the engine result: names for ids, in the order the landlord entered them. */
data class PeriodContext(
    val period: PeriodRow,
    val units: List<UnitRow>,
    val tenancies: List<TenancyRow>,
) {
    fun unitName(id: String): String? = units.firstOrNull { it.id.toString() == id }?.data?.name

    fun tenantNames(id: String): List<String>? = tenancies.firstOrNull { it.id.toString() == id }?.data?.tenantNames

    /** Unit position, for sorting statements as the landlord entered the units. */
    fun unitPosition(id: String): Int = units.indexOfFirst { it.id.toString() == id }.let { if (it < 0) Int.MAX_VALUE else it }

    /**
     * The engine names units and tenancies by id in its texts; the landlord should read names. Ids are
     * UUIDs, so replacing them can't touch anything else.
     */
    fun readable(text: String): String {
        var result = text
        units.forEach { result = result.replace(it.id.toString(), it.data.name) }
        tenancies.forEach { result = result.replace(it.id.toString(), it.data.tenantNames.joinToString(", ")) }
        return result
    }
}

enum class ReadingPurpose { PERIOD_START, TENANT_CHANGE, PERIOD_END }

data class RequiredReading(
    /** The day whose end the reading is for. */
    val readOn: LocalDate,
    val purpose: ReadingPurpose,
    val reading: de.nela.properties.ReadingRow?,
)

data class ReadingSheetEntry(
    val meter: de.nela.properties.MeterRow,
    val unitName: String?,
    val required: List<RequiredReading>,
)

/** A draft calculation: the input snapshot, its hash and the engine's result (Software Design §4). */
data class DraftCalculation(
    val context: PeriodContext,
    val input: PeriodInput,
    val inputHash: String,
    val result: PeriodResult,
)

/** One tenancy or vacancy of the period, for consumption values and heating results. */
data class ConsumerRow(
    val consumer: String,
    val unit: UnitRow,
    val tenancy: TenancyRow?,
    val range: DateRange,
)

/**
 * Assembles a period's [PeriodInput] from the modules' published interfaces and calls nela-calc with
 * the period's rule set (design decision N4). The engine is pure and takes about 0.1 s for 10 units,
 * so the draft is calculated when asked for; results are cached under the hash of the input, so an
 * unchanged period isn't calculated twice.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class CalculationService(
    private val periods: PeriodsService,
    private val repository: PeriodRepository,
    private val properties: PropertyDirectory,
    private val tenancies: TenancyDirectory,
    private val costs: CostInputs,
    private val heating: HeatingRepository,
    private val meterDirectory: de.nela.properties.MeterDirectory,
    private val events: ApplicationEventPublisher,
    private val meters: io.micrometer.core.instrument.MeterRegistry,
) {
    private val engine = StatementEngine.create()
    private val cache: MutableMap<String, PeriodResult> =
        Collections.synchronizedMap(
            object : LinkedHashMap<String, PeriodResult>(64, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, PeriodResult>) = size > CACHE_SIZE
            },
        )

    fun calculate(periodId: UUID): DraftCalculation {
        val context = context(periodId)
        val input = input(context)
        val hash = hash(input, context.period.ruleSetVersion)
        val result = cache[hash] ?: timed { engine.calculate(input, context.period.ruleSet) }.also { cache[hash] = it }
        return DraftCalculation(context, input, hash, result)
    }

    /** NF-07/NF-08: duration of each calculation (p95 < 3 s) and failures, for the alerts. */
    private fun <T> timed(block: () -> T): T {
        val sample =
            io.micrometer.core.instrument.Timer
                .start(meters)
        try {
            return block().also { sample.stop(meters.timer("nela.calculation", "outcome", "ok")) }
        } catch (
            @Suppress("TooGenericExceptionCaught") e: RuntimeException,
        ) {
            sample.stop(meters.timer("nela.calculation", "outcome", "failed"))
            meters.counter("nela.calculation.failures").increment()
            throw e
        }
    }

    fun context(periodId: UUID): PeriodContext {
        val period = periods.get(periodId)
        val units = properties.unitsOf(period.propertyId)
        val tenancies = units.flatMap { tenancies.tenanciesOf(it.id) }.filter { it.touches(period.range) }
        return PeriodContext(period, units, tenancies)
    }

    /** Tenancies and empty stretches per unit (CA-03); a unit's vacancy days share one consumer. */
    fun consumers(periodId: UUID): List<ConsumerRow> {
        val context = context(periodId)
        val range = context.period.range
        return context.units.flatMap { unit ->
            val own = context.tenancies.filter { it.unitId == unit.id }.sortedBy { it.data.startDate }
            val occupied =
                own.map { t ->
                    val start = maxOf(t.data.startDate, range.start)
                    val end = minOf(t.data.endDate ?: range.endInclusive, range.endInclusive)
                    ConsumerRow(t.id.toString(), unit, t, DateRange(start, end))
                }
            val gaps = gaps(range, occupied.map { it.range })
            val vacancy =
                if (gaps.isEmpty()) {
                    emptyList()
                } else {
                    listOf(ConsumerRow("vacancy:${unit.id}", unit, null, DateRange(gaps.first().start, gaps.last().endInclusive)))
                }
            (occupied + vacancy).sortedBy { it.range.start }
        }
    }

    /** Marks a hint as read. Blockers can't be acknowledged: they have to be fixed. */
    fun acknowledge(
        periodId: UUID,
        code: String,
        subject: String?,
    ) {
        periods.editable(periodId)
        val warning =
            calculate(periodId).result.warnings.firstOrNull { it.code == code && it.subject == subject }
                ?: throw notFound("WARNING")
        if (warning.severity != Severity.HINT) {
            throw NelaException("NOT_A_HINT", HttpStatus.CONFLICT, "Blockers can't be acknowledged; they have to be fixed.")
        }
        repository.acknowledge(periodId, entry(code, subject))
        audit(periodId, "hint-acknowledged")
    }

    fun withdraw(
        periodId: UUID,
        code: String,
        subject: String?,
    ) {
        periods.editable(periodId)
        repository.withdraw(periodId, entry(code, subject))
        audit(periodId, "hint-withdrawn")
    }

    private fun audit(
        periodId: UUID,
        change: String,
    ) {
        val principal = NelaPrincipal.current()
        events.publishEvent(PeriodChanged(principal.accountId, principal.userId, periodId, change))
    }

    private fun input(context: PeriodContext): PeriodInput {
        val period = context.period
        val property = properties.findProperty(period.propertyId) ?: throw notFound("PROPERTY")
        val heatingRows = heating.forPeriod(period.id)
        val settings = period.settings
        return PeriodInput(
            property =
                Property(
                    totalLivingArea = property.data.totalLivingArea,
                    heatingType = property.data.heatingType,
                    energySource = property.data.energySource,
                    heatingInstalledOn = property.data.heatingInstalledOn,
                ),
            units =
                context.units.map {
                    RentalUnit(
                        id = UnitId(it.id.toString()),
                        name = it.data.name,
                        livingArea = it.data.livingArea,
                        occupants = it.data.occupants,
                        ownershipShare = it.data.ownershipShare,
                        customKeys = it.data.customKeys.toSortedMap(),
                    )
                },
            tenancies = context.tenancies.map { it.engineTenancy() },
            costs = costs.forPeriod(period.id),
            heating =
                heatingRows.takeIf { it.isNotEmpty() }?.let { rows ->
                    HeatingInput(
                        results =
                            rows.map {
                                HeatingResult(
                                    UnitId(it.unitId.toString()),
                                    it.tenancyId?.let { t ->
                                        TenancyId(t.toString())
                                    },
                                    it.heating,
                                    it.hotWater,
                                )
                            },
                        provider = period.heatingProvider,
                    )
                },
            co2 =
                if (settings.co2Cost != null && settings.co2EmissionsKg != null) {
                    Co2Input(settings.co2Cost, settings.co2EmissionsKg)
                } else {
                    null
                },
            period = period.range,
            suggestion = SuggestionOptions(surchargePercent = settings.surchargePercent),
            meters = if (RuleFeature.METERS in period.ruleSet.features) meters(period) else emptyList(),
            heatingCostSplit = settings.heatingCostSplit?.takeIf { RuleFeature.HEATING_COST_SPLIT in period.ruleSet.features },
        )
    }

    /**
     * PT-05: the property's meters with the readings the period can use (from the day before it starts
     * to the day after it ends), so older and later readings don't change this period's input hash.
     */
    private fun meters(period: PeriodRow): List<Meter> {
        val from = period.range.start.minusDays(1)
        val to = period.range.endInclusive.plusDays(1)
        return meterDirectory.metersOf(period.propertyId).map { m ->
            Meter(
                id = MeterId(m.meter.id.toString()),
                unitId =
                    m.meter.data.unitId
                        ?.let { UnitId(it.toString()) },
                type = m.meter.data.type,
                label = m.meter.data.label,
                readings =
                    m.readings
                        .filter {
                            !it.readOn.isBefore(
                                from,
                            ) && !it.readOn.isAfter(to)
                        }.map { MeterReading(it.readOn, it.value) },
            )
        }
    }

    /**
     * The readings a period needs per meter (PT-05): at its start, at each change of tenancy or vacancy
     * in the meter's unit, and at its end; a reading on the following day counts too.
     */
    fun readingSheet(periodId: UUID): List<ReadingSheetEntry> {
        val context = context(periodId)
        val range = context.period.range
        return meterDirectory.metersOf(context.period.propertyId).map { m ->
            val changes =
                m.meter.data.unitId?.let { unitId ->
                    val occupied =
                        context.tenancies
                            .filter { it.unitId == unitId }
                            .map {
                                DateRange(
                                    maxOf(it.data.startDate, range.start),
                                    minOf(it.data.endDate ?: range.endInclusive, range.endInclusive),
                                )
                            }
                    (occupied + gaps(range, occupied))
                        .map { it.start }
                        .filter { it.isAfter(range.start) }
                        .distinct()
                        .sorted()
                } ?: emptyList()
            val required =
                listOf(range.start to ReadingPurpose.PERIOD_START) +
                    changes.map { it to ReadingPurpose.TENANT_CHANGE } +
                    listOf(range.endInclusive.plusDays(1) to ReadingPurpose.PERIOD_END)
            val byDate = m.readings.associateBy { it.readOn }
            ReadingSheetEntry(
                meter = m.meter,
                unitName =
                    context.units
                        .firstOrNull { it.id == m.meter.data.unitId }
                        ?.data
                        ?.name,
                required =
                    required.map { (boundary, purpose) ->
                        val day = boundary.minusDays(1)
                        RequiredReading(day, purpose, byDate[day] ?: byDate[boundary])
                    },
            )
        }
    }

    private fun TenancyRow.engineTenancy() =
        Tenancy(
            id = TenancyId(id.toString()),
            unitId = UnitId(unitId.toString()),
            tenantNames = data.tenantNames,
            start = data.startDate,
            end = data.endDate,
            occupants = data.occupants,
            prepayments = data.prepayments.map { Prepayment(it.validFrom, it.operatingCosts, it.heating) },
            agreedCategories = data.agreedItems?.map(CostCategory::valueOf)?.toSortedSet(),
        )

    companion object {
        private const val CACHE_SIZE = 500

        fun entry(
            code: String,
            subject: String?,
        ) = "$code|${subject.orEmpty()}"

        /**
         * SHA-256 over the engine version, the rule-set version and the input. PeriodInput is made of
         * data classes, lists and sorted maps, so its text form is stable for equal inputs.
         */
        fun hash(
            input: PeriodInput,
            ruleSetVersion: String,
        ): String {
            val text = "${NelaCalc.ENGINE_VERSION}\n$ruleSetVersion\n$input"
            return sha256(text)
        }

        fun sha256(text: String): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))

        fun sha256Bytes(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

        internal fun gaps(
            range: DateRange,
            occupied: List<DateRange>,
        ): List<DateRange> {
            val result = mutableListOf<DateRange>()
            var cursor: LocalDate = range.start
            occupied.sortedBy { it.start }.forEach { o ->
                if (o.start.isAfter(cursor)) result += DateRange(cursor, o.start.minusDays(1))
                if (!o.endInclusive.isBefore(cursor)) cursor = o.endInclusive.plusDays(1)
            }
            if (!cursor.isAfter(range.endInclusive)) result += DateRange(cursor, range.endInclusive)
            return result
        }

        private fun TenancyRow.touches(range: DateRange): Boolean =
            !data.startDate.isAfter(range.endInclusive) && (data.endDate == null || !data.endDate.isBefore(range.start))
    }
}
