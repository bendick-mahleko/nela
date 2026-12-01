package de.nela.calc.model

import de.nela.calc.time.DateRange
import java.math.BigDecimal
import java.time.LocalDate

@JvmInline
public value class UnitId(
    public val value: String,
) {
    override fun toString(): String = value
}

@JvmInline
public value class TenancyId(
    public val value: String,
) {
    override fun toString(): String = value
}

@JvmInline
public value class CostId(
    public val value: String,
) {
    override fun toString(): String = value
}

/**
 * The complete, immutable input of one statement period (Software Design §4). Everything the
 * engine needs is in here: it reads no database and no clock, so the same input always gives the
 * same result, and a finalised statement can be recalculated from its stored snapshot.
 */
public data class PeriodInput(
    val property: Property,
    val units: List<RentalUnit>,
    val tenancies: List<Tenancy>,
    val costs: List<Cost>,
    /** Imported metering-service results (CA-04), or null if there are none. */
    val heating: HeatingInput? = null,
    /** Fuel and emission data for the CO2 split (CA-06), or null if not entered yet. */
    val co2: Co2Input? = null,
    /** The statement period, at most 12 months (BR-01). */
    val period: DateRange,
    val suggestion: SuggestionOptions = SuggestionOptions(),
    /** Meters with their readings (PT-05); consumption is calculated from the readings. */
    val meters: List<Meter> = emptyList(),
    /** HeizkostenV split for buildings without a metering service (CA-05), or null. */
    val heatingCostSplit: HeatingCostSplit? = null,
)

public data class Property(
    /** Total living area of the building in m² (PT-01); the unit areas are checked against it. */
    val totalLivingArea: BigDecimal,
    val heatingType: String? = null,
    val energySource: String? = null,
    /** Installation date of the heating system; decides the CO2 model (BR-08, Stage 3). */
    val heatingInstalledOn: LocalDate? = null,
)

/** A flat or other rentable unit (PT-02). Named RentalUnit because `Unit` is Kotlin's own type. */
public data class RentalUnit(
    val id: UnitId,
    val name: String,
    /** Living area in m². */
    val livingArea: BigDecimal,
    /** Number of occupants; the default for the unit's tenancies. */
    val occupants: Int = 1,
    /** Ownership share (Miteigentumsanteil), for the key [AllocationKey.OwnershipShare]. */
    val ownershipShare: BigDecimal? = null,
    /** Values of custom keys by name, for [AllocationKey.Custom]. */
    val customKeys: Map<String, BigDecimal> = emptyMap(),
)

/** A tenant's contract on a unit (PT-03). */
public data class Tenancy(
    val id: TenancyId,
    val unitId: UnitId,
    val tenantNames: List<String>,
    val start: LocalDate,
    /** Last day of the tenancy; null while it runs. */
    val end: LocalDate? = null,
    /** Occupants during this tenancy; null = the unit's number. Used by the occupants key. */
    val occupants: Int? = null,
    /** Monthly prepayments over time (CR-06). */
    val prepayments: List<Prepayment> = emptyList(),
    /** Cost categories the lease allows to be passed on (PT-04); null = all of them. */
    val agreedCategories: Set<CostCategory>? = null,
) {
    public fun agrees(category: CostCategory): Boolean = agreedCategories?.contains(category) ?: true
}

/** Monthly prepayment amounts valid from [validFrom] until the next entry (CR-06). */
public data class Prepayment(
    val validFrom: LocalDate,
    val operatingCosts: BigDecimal,
    val heating: BigDecimal = BigDecimal.ZERO,
)

/** One cost line (CE-01). */
public data class Cost(
    val id: CostId,
    val category: CostCategory,
    val description: String,
    /** Gross amount of the receipt or cost line. Credits are entered as a lower amount, not as negatives. */
    val amount: BigDecimal,
    /** The part that may be passed on (CE-03); defaults to the whole amount. */
    val passableAmount: BigDecimal = amount,
    /** Labour share of household services or trades work (CE-05, § 35a EStG), part of [passableAmount]. */
    val labourAmount: BigDecimal = BigDecimal.ZERO,
    val labourType: LabourType? = null,
    /** The period the cost is for, if it differs from the statement period (CE-04, CR-03). */
    val billedFrom: LocalDate? = null,
    val billedTo: LocalDate? = null,
    /** Allocation key (UC-04); null is a blocker. */
    val key: AllocationKey? = null,
) {
    public val billingPeriod: DateRange?
        get() = if (billedFrom != null && billedTo != null && !billedTo.isBefore(billedFrom)) DateRange(billedFrom, billedTo) else null
}

/** § 35a EStG: household-related services (Abs. 2) or trades work (Abs. 3). */
public enum class LabourType { HOUSEHOLD_SERVICES, TRADES }

/**
 * Cost categories: the 17 items of § 2 BetrKV (BR-03), plus the kinds that can never be passed
 * on (BR-04), so landlords can enter a whole invoice and the engine assigns it to the landlord.
 * Whether a category is passable in a period is the rule set's decision, not the enum's.
 */
public enum class CostCategory(
    /** Number in § 2 BetrKV, or null for costs outside the catalogue. */
    public val betrKvNumber: Int?,
) {
    GRUNDSTEUER(1),
    WASSERVERSORGUNG(2),
    ENTWAESSERUNG(3),
    HEIZUNG(4),
    WARMWASSER(5),
    HEIZUNG_UND_WARMWASSER(6),
    AUFZUG(7),
    STRASSENREINIGUNG_MUELL(8),
    GEBAEUDEREINIGUNG_UNGEZIEFER(9),
    GARTENPFLEGE(10),
    BELEUCHTUNG(11),
    SCHORNSTEINREINIGUNG(12),
    VERSICHERUNG(13),
    HAUSWART(14),
    ANTENNE_BREITBAND(15),
    KABELFERNSEHEN(15),
    WAESCHEPFLEGE(16),
    SONSTIGE(17),
    INSTANDHALTUNG(null),
    VERWALTUNG(null),
    BANKGEBUEHREN(null),
    RUECKLAGE(null),
    ABSCHREIBUNG(null),
    ;

    /** Heating and hot water (§ 2 Nr. 4–6 BetrKV): billed through the heating block when imported. */
    public val isHeating: Boolean get() = betrKvNumber in 4..6
}

/** How a cost is split between the units (CA-01). Default: living area (BR-05). */
public sealed interface AllocationKey {
    public val type: KeyType

    /** m² × days. */
    public data object LivingArea : AllocationKey {
        override val type: KeyType = KeyType.LIVING_AREA
    }

    /** Persons × days (person-days). */
    public data object Occupants : AllocationKey {
        override val type: KeyType = KeyType.OCCUPANTS
    }

    /** One per unit × days. */
    public data object Units : AllocationKey {
        override val type: KeyType = KeyType.UNITS
    }

    /** Ownership share × days. */
    public data object OwnershipShare : AllocationKey {
        override val type: KeyType = KeyType.OWNERSHIP_SHARE
    }

    /** A named per-unit value × days (e.g. "Gartennutzung"). */
    public data class Custom(
        val name: String,
    ) : AllocationKey {
        override val type: KeyType get() = KeyType.CUSTOM
    }

    /** Recorded consumption per tenancy or vacancy; already period-specific, so no day weighting. */
    public data class Consumption(
        val values: Map<Consumer, BigDecimal>,
        val unitLabel: String = "Verbrauchseinheiten",
    ) : AllocationKey {
        override val type: KeyType get() = KeyType.CONSUMPTION
    }

    /**
     * Consumption calculated from the readings of the units' meters of [meterType] (PT-05); like
     * [Consumption] already period-specific. Rule sets from 2028 allow it.
     */
    public data class Meters(
        val meterType: MeterType,
    ) : AllocationKey {
        override val type: KeyType get() = KeyType.METER
    }
}

public enum class KeyType { LIVING_AREA, OCCUPANTS, UNITS, OWNERSHIP_SHARE, CUSTOM, CONSUMPTION, METER }

/** Who consumed: a tenancy, or a unit while it stood empty. */
public sealed interface Consumer {
    public data class OfTenancy(
        val tenancyId: TenancyId,
    ) : Consumer

    public data class OfVacancy(
        val unitId: UnitId,
    ) : Consumer
}

/** Imported heating and hot-water results of a metering service (CA-04). */
public data class HeatingInput(
    val results: List<HeatingResult>,
    val provider: String? = null,
)

/**
 * Amounts for one unit, or for one tenancy when the service read the meters at the tenant
 * change. A unit result is split between the unit's tenancies and vacancy by days.
 */
public data class HeatingResult(
    val unitId: UnitId,
    val tenancyId: TenancyId? = null,
    val heating: BigDecimal,
    val hotWater: BigDecimal = BigDecimal.ZERO,
)

/** Data for the CO2 split (CA-06). The rule set's CO2 model interprets it (Stage 3). */
public data class Co2Input(
    /** CO2 costs contained in the heating costs of the period. */
    val co2Cost: BigDecimal,
    /** Emissions of the building in the period, in kg CO2. */
    val emissionsKg: BigDecimal,
)

/** Options for the suggested new monthly prepayments (CA-08). */
public data class SuggestionOptions(
    /** Surcharge for expected price increases, 0 to 10 percent. */
    val surchargePercent: BigDecimal = BigDecimal.ZERO,
    /** Suggestions are rounded to multiples of this amount (default: whole euros). */
    val roundTo: BigDecimal = BigDecimal.ONE,
)

@JvmInline
public value class MeterId(
    public val value: String,
) {
    override fun toString(): String = value
}

/**
 * What a meter measures (PT-05). Unit meters feed the meter key and the HeizkostenV split; a
 * building meter (no unit) of type [HOT_WATER_HEAT] or [HOT_WATER] gives the hot-water share of a
 * combined heating system (§ 9 HeizkostenV).
 */
public enum class MeterType { COLD_WATER, HOT_WATER, HEAT, HEAT_COST_ALLOCATOR, HOT_WATER_HEAT, ELECTRICITY, GAS }

/** A meter of a unit, or of the building when [unitId] is null (PT-05). */
public data class Meter(
    val id: MeterId,
    val unitId: UnitId?,
    val type: MeterType,
    /** e.g. "Bad" or the meter number, shown in the trace. */
    val label: String,
    val readings: List<MeterReading>,
)

/**
 * A reading: the meter's value at the end of [date]. A reading on the last day before a boundary or
 * on the boundary day itself counts for that boundary (31.12. or 1.1. for a calendar year).
 */
public data class MeterReading(
    val date: LocalDate,
    val value: BigDecimal,
)

/**
 * The HeizkostenV split for a building whose landlord reads the meters (CA-05, §§ 7–9 HeizkostenV):
 * heating costs 50–70 % by the heating meters, the rest by living area; hot-water costs 50–70 % by the
 * hot-water meters, the rest by living area. The costs of a combined system (category
 * HEIZUNG_UND_WARMWASSER) are first divided into heating and hot water by § 9 HeizkostenV.
 */
public data class HeatingCostSplit(
    val heatingByConsumptionPercent: BigDecimal,
    val hotWaterByConsumptionPercent: BigDecimal,
    /** Meters that record heating per unit: heat meters or heat cost allocators. */
    val heatingMeterType: MeterType = MeterType.HEAT,
    /** How the hot-water part of a combined system is determined; null if there is none. */
    val hotWaterMethod: HotWaterMethod? = null,
    /** Hot-water temperature in °C for [HotWaterMethod.VOLUME] (§ 9 Abs. 2 HeizkostenV). */
    val hotWaterTemperature: BigDecimal? = null,
    /** Fuel used by the combined system in the period, in [fuelUnit]. */
    val fuelQuantity: BigDecimal? = null,
    val fuelUnit: FuelUnit? = null,
)

/** § 9 Abs. 2 HeizkostenV: the heat for hot water measured, from the volume, or from the living area. */
public enum class HotWaterMethod { MEASURED, VOLUME, AREA }

/** Unit of the fuel quantity: kWh by net or gross calorific value, or the energy source's own unit (l, kg, m³). */
public enum class FuelUnit { KWH_NET, KWH_GROSS, SOURCE_UNIT }
