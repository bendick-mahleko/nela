package de.nela.calc.pipeline

import de.nela.calc.model.LabourShare
import de.nela.calc.model.StatementLine
import de.nela.calc.model.TenancyId
import de.nela.calc.money.Amounts
import java.math.BigDecimal

/** Collects the cent amounts of one calculation, per tenancy and for the landlord. */
internal class Ledger {
    val lines = mutableMapOf<TenancyId, MutableList<StatementLine>>()
    val labour = mutableMapOf<TenancyId, MutableList<LabourShare>>()
    val heating = mutableMapOf<TenancyId, HeatingAmounts>()

    /** Sum of every cost's period amount plus the imported heating results. */
    var totalCosts: BigDecimal = Amounts.ZERO_CENTS
    var vacancy: BigDecimal = Amounts.ZERO_CENTS
    var nonPassable: BigDecimal = Amounts.ZERO_CENTS
    var notAgreed: BigDecimal = Amounts.ZERO_CENTS
    var unallocated: BigDecimal = Amounts.ZERO_CENTS
    var co2: BigDecimal = Amounts.ZERO_CENTS

    fun addLine(
        tenancyId: TenancyId,
        line: StatementLine,
    ) {
        lines.getOrPut(tenancyId) { mutableListOf() } += line
    }

    fun addLabour(
        tenancyId: TenancyId,
        share: LabourShare,
    ) {
        labour.getOrPut(tenancyId) { mutableListOf() } += share
    }

    fun addHeating(
        tenancyId: TenancyId,
        heating: BigDecimal,
        hotWater: BigDecimal,
        splitByDays: Boolean,
    ) {
        val current = this.heating[tenancyId] ?: HeatingAmounts(Amounts.ZERO_CENTS, Amounts.ZERO_CENTS, false)
        this.heating[tenancyId] = HeatingAmounts(current.heating + heating, current.hotWater + hotWater, current.splitByDays || splitByDays)
    }
}

internal data class HeatingAmounts(
    val heating: BigDecimal,
    val hotWater: BigDecimal,
    val splitByDays: Boolean,
) {
    val total: BigDecimal get() = heating + hotWater
}
