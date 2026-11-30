package de.nela.calc.model

import de.nela.calc.time.DateRange
import java.math.BigDecimal

/** Everything the engine computes for one period (Software Design §4). All money in cents. */
public data class PeriodResult(
    /** One statement per tenancy that touches the period, sorted by unit, start and id. */
    val statements: List<TenantStatement>,
    val landlordSummary: LandlordSummary,
    /** BLOCKERs stop finalising, never calculating; HINTs can be acknowledged. */
    val warnings: List<Warning>,
    /** Formula and inputs for every computed value (design decision N7). */
    val trace: Map<ValueId, TraceEntry>,
    val ruleSetVersion: String,
    val engineVersion: String,
) {
    val hasBlockers: Boolean get() = warnings.any { it.severity == Severity.BLOCKER }

    public fun statement(tenancyId: TenancyId): TenantStatement? = statements.firstOrNull { it.tenancyId == tenancyId }
}

/**
 * One tenant's statement. Holds what BR-09 requires for formal validity: total costs per item,
 * the key, how the tenant's share was calculated, and the deduction of prepayments.
 */
public data class TenantStatement(
    val tenancyId: TenancyId,
    val unitId: UnitId,
    val tenantNames: List<String>,
    /** The days of this tenancy inside the statement period. */
    val billedRange: DateRange,
    val lines: List<StatementLine>,
    val heating: HeatingShare?,
    val co2: Co2Share?,
    /** Sum of the operating-cost lines. */
    val operatingCosts: BigDecimal,
    /** Heating and hot water after the CO2 relief. */
    val heatingCosts: BigDecimal,
    val totalCosts: BigDecimal,
    val prepayments: PrepaymentTotals,
    /** totalCosts − prepayments (CA-07): positive = the tenant pays, negative = refund. */
    val balance: BigDecimal,
    /** § 35a EStG labour costs passed on to this tenant (OD-03). */
    val labour: List<LabourShare>,
    /** New monthly prepayments (CA-08); null if the tenancy ended within the period. */
    val suggestion: PrepaymentSuggestion?,
)

/** One cost item on a tenant's statement (OD-01). */
public data class StatementLine(
    val costId: CostId,
    val category: CostCategory,
    val description: String,
    /** The item's passable amount in the period: the total that is allocated. */
    val itemTotal: BigDecimal,
    val key: KeyType,
    /** Key label, e.g. "Wohnfläche". */
    val keyLabel: String,
    /** The unit of the key value, e.g. "m²". */
    val keyUnit: String,
    /** This tenancy's key value (e.g. 72 m²); for consumption the consumed quantity. */
    val tenantKeyValue: BigDecimal,
    /** Days the value counts; null for consumption, which is already period-specific. */
    val tenantDays: Long?,
    /** Key value × days for this tenancy. */
    val tenantKeyUnits: BigDecimal,
    /** Sum of key value × days over all units and the whole period. */
    val totalKeyUnits: BigDecimal,
    /** Sum of the units' key values (e.g. 210 m²) when the key is static per unit, else null. */
    val totalKeyValue: BigDecimal?,
    val periodDays: Long,
    /** The tenant's share, rounded to cents. */
    val share: BigDecimal,
)

public data class HeatingShare(
    val heating: BigDecimal,
    val hotWater: BigDecimal,
    val total: BigDecimal,
    val provider: String?,
    /** True if a unit result was split between tenancies by days (no reading at the tenant change). */
    val splitByDays: Boolean,
)

public data class Co2Share(
    /** Share of the landlord in the building's CO2 costs, 0 to 1. */
    val landlordFraction: BigDecimal,
    /** The model the rule set applied (e.g. "Stufenmodell, Stufe 4"). */
    val model: String,
    /** The tenant's heating costs are reduced by this amount. */
    val relief: BigDecimal,
    /** kg CO2 per m² and year of the building (display value), if the model uses it. */
    val emissionsPerM2: BigDecimal? = null,
    val step: Int? = null,
)

public data class PrepaymentTotals(
    val operatingCosts: BigDecimal,
    val heating: BigDecimal,
    val total: BigDecimal,
)

public data class LabourShare(
    val costId: CostId,
    val category: CostCategory,
    val type: LabourType,
    val amount: BigDecimal,
)

public data class PrepaymentSuggestion(
    val currentOperatingCosts: BigDecimal,
    val currentHeating: BigDecimal,
    val suggestedOperatingCosts: BigDecimal,
    val suggestedHeating: BigDecimal,
    val surchargePercent: BigDecimal,
)

/**
 * The landlord's side (OD-05). totalCosts = recoveredFromTenants + landlordShare, and
 * landlordShare is the sum of its parts.
 */
public data class LandlordSummary(
    /** All costs of the period (after spreading) plus the imported heating results. */
    val totalCosts: BigDecimal,
    val recoveredFromTenants: BigDecimal,
    /** Shares of days without a tenancy (CA-03, CR-02). */
    val vacancy: BigDecimal,
    /** Non-passable parts of receipts and non-passable categories (CE-03, BR-04). */
    val nonPassable: BigDecimal,
    /** Tenancies' shares of items their lease doesn't allow (PT-04). */
    val notAgreed: BigDecimal,
    /** Costs that couldn't be allocated because of a blocker (e.g. no key). */
    val unallocated: BigDecimal,
    /** The landlord's part of the CO2 costs, as relief to tenants (CA-06). */
    val co2: BigDecimal,
    /** What cent rounding of the lines left over (CR-04). */
    val roundingDifference: BigDecimal,
) {
    val landlordShare: BigDecimal get() = vacancy + nonPassable + notAgreed + unallocated + co2 + roundingDifference
}

public enum class Severity { BLOCKER, HINT }

/** A problem found in the input, with the rule it refers to. */
public data class Warning(
    val code: String,
    val severity: Severity,
    /** The requirement or legal rule, e.g. "BR-01". */
    val rule: String,
    /** German text from the rule set. */
    val message: String,
    /** What the warning is about, e.g. "cost/C7" or "unit/W2". */
    val subject: String? = null,
)

/** Identifies a computed value, e.g. `tenancy/T1/cost/C1/share`. */
@JvmInline
public value class ValueId(
    public val value: String,
) : Comparable<ValueId> {
    override fun compareTo(other: ValueId): Int = value.compareTo(other.value)

    override fun toString(): String = value
}

/** How a value was computed, in German for the UI and the PDF appendix (N7). */
public data class TraceEntry(
    /** e.g. "Wasser: 1.240,00 € × (72 m² × 120 Tage) / (210 m² × 365 Tage) = 139,77 €" */
    val formula: String,
    val value: BigDecimal,
    val inputs: Map<String, String> = emptyMap(),
)
