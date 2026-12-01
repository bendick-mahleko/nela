package de.nela.calc.pipeline

import de.nela.calc.model.AllocationKey
import de.nela.calc.model.Consumer
import de.nela.calc.model.LabourShare
import de.nela.calc.model.RentalUnit
import de.nela.calc.model.StatementLine
import de.nela.calc.money.Amounts
import de.nela.calc.money.GermanFormat
import de.nela.calc.rules.Passability
import de.nela.calc.rules.RuleSet
import java.math.BigDecimal

/**
 * Pipeline step 4: only costs listed in the BetrKV and passable in the period may be allocated
 * (BR-03, BR-04). Non-passable categories and the non-passable part of a receipt (CE-03) go to
 * the landlord. Heating costs that the imported metering result already covers are not allocated
 * a second time (blocker from step 1).
 */
internal object PassableFilter {
    /** Returns the amount to allocate, or null if nothing of this cost is allocated. */
    fun apply(
        spread: SpreadCost,
        rules: RuleSet,
        hasHeatingInput: Boolean,
        ledger: Ledger,
        warnings: Warnings,
    ): BigDecimal? {
        val range = spread.range ?: return null
        val cost = spread.cost
        val passability = rules.passability(cost.category, range)
        if (passability is Passability.NotPassable) {
            ledger.nonPassable += Amounts.cents(spread.amount)
            warnings.hint(
                passability.reason,
                passability.rule,
                Ids.cost(cost.id),
                "cost" to cost.description,
                "category" to rules.categoryLabel(cost.category),
            )
            return null
        }
        ledger.nonPassable += Amounts.cents(spread.nonPassable)
        if (cost.category.isHeating && hasHeatingInput) {
            ledger.unallocated += Amounts.cents(spread.passable)
            return null
        }
        return spread.passable
    }
}

/** One party's key units for one cost. */
internal data class PartyUnits(
    val party: Party,
    /** e.g. 72 m², 2 persons, 35 m³ consumed. */
    val keyValue: BigDecimal,
    /** Days the value counts; null for consumption. */
    val days: Long?,
    val units: BigDecimal,
)

internal data class AllocationBasis(
    val parts: List<PartyUnits>,
    val total: BigDecimal,
    /** Sum of the units' values for keys that are static per unit (e.g. 210 m²). */
    val totalKeyValue: BigDecimal?,
)

/**
 * Pipeline step 5 (CR-01): tenant share per item = item total × (tenant's key units × days in
 * tenancy) / (sum of all key units × days in period). Vacant days get their share too, charged
 * to the landlord (CR-02, CA-03); so do the shares of items a lease doesn't allow (PT-04).
 */
internal object Allocation {
    fun allocate(
        spread: SpreadCost,
        amount: BigDecimal,
        timeline: Timeline,
        units: List<RentalUnit>,
        periodDays: Long,
        rules: RuleSet,
        ledger: Ledger,
        warnings: Warnings,
        trace: Trace,
        meters: MeterConsumption? = null,
    ) {
        val cost = spread.cost
        val key = cost.key
        if (key == null || key.type !in rules.allowedKeys) {
            ledger.unallocated += Amounts.cents(amount)
            return
        }
        val basis = basis(key, timeline, units, rules, cost.description, cost.id.value, warnings, meters)
        if (basis == null) {
            warnings.blocker("KEY_WITHOUT_UNITS", "CA-01", Ids.cost(cost.id), "cost" to cost.description, "key" to rules.keyLabel(key.type))
            ledger.unallocated += Amounts.cents(amount)
            return
        }
        val itemTotal = Amounts.cents(amount)
        val keyUnit =
            when (key) {
                is AllocationKey.Consumption -> key.unitLabel
                is AllocationKey.Meters -> rules.meterUnit(key.meterType)
                else -> rules.keyUnit(key.type, (key as? AllocationKey.Custom)?.name)
            }
        val keyLabel =
            if (key is AllocationKey.Meters) {
                "${rules.keyLabel(
                    key.type,
                )} (${rules.meterTypeLabel(key.meterType)})"
            } else {
                rules.keyLabel(key.type)
            }
        basis.parts.forEach { part ->
            val share = Amounts.centsOf(amount * part.units, basis.total)
            val formula = formula(cost.description, amount, part, basis, keyUnit, periodDays, share)
            when (val party = part.party) {
                is VacancyParty -> {
                    ledger.vacancy += share
                    trace.record("${Ids.unit(party.unit.id)}/vacancy/${Ids.cost(cost.id)}/share", formula, share)
                }

                is TenancyParty -> {
                    val tenancyId = party.tenancy.id
                    // A unit with key value 0 (e.g. the ground floor under a lift key) doesn't take part: no line.
                    // Consumption keeps its line, because "consumed nothing" is information for the tenant.
                    if (part.days != null && part.keyValue.signum() == 0) return@forEach
                    if (!party.tenancy.agrees(cost.category)) {
                        ledger.notAgreed += share
                        trace.record(
                            "${Ids.tenancy(tenancyId)}/${Ids.cost(cost.id)}/notAgreed",
                            "$formula (laut Mietvertrag nicht umlagefähig)",
                            share,
                        )
                        return@forEach
                    }
                    ledger.addLine(
                        tenancyId,
                        StatementLine(
                            costId = cost.id,
                            category = cost.category,
                            description = cost.description,
                            itemTotal = itemTotal,
                            key = key.type,
                            keyLabel = keyLabel,
                            keyUnit = keyUnit,
                            tenantKeyValue = part.keyValue,
                            tenantDays = part.days,
                            tenantKeyUnits = part.units,
                            totalKeyUnits = basis.total,
                            totalKeyValue = basis.totalKeyValue,
                            periodDays = periodDays,
                            share = share,
                        ),
                    )
                    trace.record("${Ids.tenancy(tenancyId)}/${Ids.cost(cost.id)}/share", formula, share)
                    labour(spread, part, basis, ledger, trace)
                }
            }
        }
    }

    /** CE-05, BR-10: the tenant's part of the labour share, by the same fraction as the cost. */
    private fun labour(
        spread: SpreadCost,
        part: PartyUnits,
        basis: AllocationBasis,
        ledger: Ledger,
        trace: Trace,
    ) {
        val type = spread.cost.labourType ?: return
        if (spread.labour.signum() <= 0) return
        val tenancyId = (part.party as TenancyParty).tenancy.id
        val amount = Amounts.centsOf(spread.labour * part.units, basis.total)
        ledger.addLabour(tenancyId, LabourShare(spread.cost.id, spread.cost.category, type, amount))
        trace.record(
            "${Ids.tenancy(tenancyId)}/${Ids.cost(spread.cost.id)}/labour",
            "Lohnanteil ${spread.cost.description}: ${GermanFormat.euroInternal(spread.labour)} × " +
                "${GermanFormat.number(part.units)} / ${GermanFormat.number(basis.total)} = ${GermanFormat.euro(amount)}",
            amount,
        )
    }

    /** The key units of every party for [key], or null if they add up to nothing. */
    internal fun basis(
        key: AllocationKey,
        timeline: Timeline,
        units: List<RentalUnit>,
        rules: RuleSet,
        costName: String,
        costId: String,
        warnings: Warnings,
        meters: MeterConsumption? = null,
    ): AllocationBasis? {
        val parts =
            if (key is AllocationKey.Consumption) {
                consumptionParts(key, timeline, costName, costId, warnings)
            } else if (key is AllocationKey.Meters) {
                val consumption = meters?.ofUnits(key.meterType).orEmpty()
                timeline.parties.map { party ->
                    val value = consumption[MeterConsumption.consumer(party)] ?: BigDecimal.ZERO
                    PartyUnits(party, value, null, value)
                }
            } else {
                timeline.parties.map { party ->
                    val value = keyValue(key, party, rules)
                    PartyUnits(party, value, party.days, value * party.days.toBigDecimal())
                }
            }
        val total = parts.fold(BigDecimal.ZERO) { acc, p -> acc + p.units }
        if (total.signum() <= 0) return null
        val totalKeyValue =
            when (key) {
                AllocationKey.Occupants, is AllocationKey.Consumption, is AllocationKey.Meters -> null
                else -> units.fold(BigDecimal.ZERO) { acc, u -> acc + (staticValue(key, u) ?: BigDecimal.ZERO) }
            }
        return AllocationBasis(parts, total, totalKeyValue)
    }

    private fun consumptionParts(
        key: AllocationKey.Consumption,
        timeline: Timeline,
        costName: String,
        costId: String,
        warnings: Warnings,
    ): List<PartyUnits> {
        key.values.keys.forEach { consumer ->
            val known =
                when (consumer) {
                    is Consumer.OfTenancy -> timeline.tenancy(consumer.tenancyId) != null
                    is Consumer.OfVacancy -> timeline.vacancy(consumer.unitId) != null
                }
            if (!known) {
                val label =
                    when (consumer) {
                        is Consumer.OfTenancy -> "Mietverhältnis ${consumer.tenancyId}"
                        is Consumer.OfVacancy -> "Leerstand ${consumer.unitId}"
                    }
                warnings.blocker("CONSUMPTION_UNKNOWN_CONSUMER", "CA-01", "cost/$costId/$consumer", "cost" to costName, "consumer" to label)
            }
        }
        return timeline.parties.map { party ->
            val consumer =
                when (party) {
                    is TenancyParty -> Consumer.OfTenancy(party.tenancy.id)
                    is VacancyParty -> Consumer.OfVacancy(party.unit.id)
                }
            val value = (key.values[consumer] ?: BigDecimal.ZERO).max(BigDecimal.ZERO)
            PartyUnits(party, value, null, value)
        }
    }

    private fun keyValue(
        key: AllocationKey,
        party: Party,
        rules: RuleSet,
    ): BigDecimal =
        when (key) {
            AllocationKey.Occupants -> {
                when (party) {
                    is TenancyParty -> (party.tenancy.occupants ?: party.unit.occupants).toBigDecimal()
                    is VacancyParty -> rules.vacantUnitOccupants
                }
            }

            else -> {
                staticValue(key, party.unit) ?: BigDecimal.ZERO
            }
        }

    private fun staticValue(
        key: AllocationKey,
        unit: RentalUnit,
    ): BigDecimal? =
        when (key) {
            AllocationKey.LivingArea -> unit.livingArea
            AllocationKey.Units -> BigDecimal.ONE
            AllocationKey.OwnershipShare -> unit.ownershipShare ?: BigDecimal.ZERO
            is AllocationKey.Custom -> unit.customKeys[key.name] ?: BigDecimal.ZERO
            AllocationKey.Occupants, is AllocationKey.Consumption, is AllocationKey.Meters -> null
        }

    /** e.g. "Wasser: 1.240,00 € × (72 m² × 120 Tage) / (210 m² × 365 Tage) = 139,77 €". */
    internal fun formula(
        label: String,
        amount: BigDecimal,
        part: PartyUnits,
        basis: AllocationBasis,
        keyUnit: String,
        periodDays: Long,
        share: BigDecimal,
    ): String {
        val total = GermanFormat.euroExact(amount)
        val value = GermanFormat.number(part.keyValue)
        val ratio =
            when {
                part.days == null -> {
                    "$value $keyUnit / ${GermanFormat.number(basis.total)} $keyUnit"
                }

                basis.totalKeyValue != null -> {
                    "($value $keyUnit × ${part.days} Tage) / (${GermanFormat.number(basis.totalKeyValue)} $keyUnit × $periodDays Tage)"
                }

                else -> {
                    "($value $keyUnit × ${part.days} Tage) / (${GermanFormat.number(basis.total)} ${dayUnit(keyUnit)})"
                }
            }
        return "$label: $total × $ratio = ${GermanFormat.euro(share)}"
    }

    private fun dayUnit(keyUnit: String) = if (keyUnit == "Personen") "Personentage" else "$keyUnit-Tage"
}
