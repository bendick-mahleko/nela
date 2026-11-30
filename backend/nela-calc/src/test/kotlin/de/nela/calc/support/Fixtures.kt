package de.nela.calc.support

import de.nela.calc.StatementEngine
import de.nela.calc.model.AllocationKey
import de.nela.calc.model.Co2Input
import de.nela.calc.model.Cost
import de.nela.calc.model.CostCategory
import de.nela.calc.model.CostId
import de.nela.calc.model.HeatingInput
import de.nela.calc.model.LabourType
import de.nela.calc.model.PeriodInput
import de.nela.calc.model.PeriodResult
import de.nela.calc.model.Prepayment
import de.nela.calc.model.Property
import de.nela.calc.model.RentalUnit
import de.nela.calc.model.SuggestionOptions
import de.nela.calc.model.Tenancy
import de.nela.calc.model.TenancyId
import de.nela.calc.model.UnitId
import de.nela.calc.rules.RuleSet
import de.nela.calc.time.DateRange
import java.math.BigDecimal
import java.time.LocalDate

/** Small builders for engine tests. Amounts and dates are strings to keep tests readable. */
object Fixtures {
    val Y2027 = DateRange(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 12, 31))
    val Y2028 = DateRange(LocalDate.of(2028, 1, 1), LocalDate.of(2028, 12, 31))

    fun d(text: String): LocalDate = LocalDate.parse(text)

    fun m(text: String): BigDecimal = BigDecimal(text)

    fun range(
        from: String,
        to: String,
    ) = DateRange(d(from), d(to))

    fun unit(
        id: String,
        area: String = "50",
        occupants: Int = 1,
        ownershipShare: String? = null,
        customKeys: Map<String, String> = emptyMap(),
    ) = RentalUnit(UnitId(id), "Wohnung $id", m(area), occupants, ownershipShare?.let(::m), customKeys.mapValues { m(it.value) })

    fun tenancy(
        id: String,
        unit: String,
        start: String = "2020-01-01",
        end: String? = null,
        occupants: Int? = null,
        prepayments: List<Prepayment> = listOf(Prepayment(d("2020-01-01"), m("50.00"))),
        agreed: Set<CostCategory>? = null,
    ) = Tenancy(TenancyId(id), UnitId(unit), listOf("Mieter $id"), d(start), end?.let(::d), occupants, prepayments, agreed)

    fun prepayment(
        from: String,
        operating: String,
        heating: String = "0",
    ) = Prepayment(d(from), m(operating), m(heating))

    fun cost(
        id: String,
        amount: String,
        category: CostCategory = CostCategory.WASSERVERSORGUNG,
        key: AllocationKey? = AllocationKey.LivingArea,
        passable: String? = null,
        labour: String = "0",
        labourType: LabourType? = null,
        billedFrom: String? = null,
        billedTo: String? = null,
        description: String = "Kosten $id",
    ) = Cost(
        CostId(id),
        category,
        description,
        m(amount),
        passable?.let(::m) ?: m(amount),
        m(labour),
        labourType,
        billedFrom?.let(::d),
        billedTo?.let(::d),
        key,
    )

    fun input(
        units: List<RentalUnit>,
        tenancies: List<Tenancy>,
        costs: List<Cost>,
        period: DateRange = Y2027,
        totalArea: BigDecimal? = null,
        heating: HeatingInput? = null,
        co2: Co2Input? = null,
        suggestion: SuggestionOptions = SuggestionOptions(),
    ) = PeriodInput(
        property = Property(totalLivingArea = totalArea ?: units.fold(BigDecimal.ZERO) { acc, u -> acc + u.livingArea }),
        units = units,
        tenancies = tenancies,
        costs = costs,
        heating = heating,
        co2 = co2,
        period = period,
        suggestion = suggestion,
    )

    fun calculate(
        input: PeriodInput,
        rules: RuleSet = TestRules(),
    ): PeriodResult = StatementEngine.create().calculate(input, rules)

    /** Three units, one full-year tenancy each: the usual starting point. */
    fun threeUnits(vararg costs: Cost): PeriodInput =
        input(
            units = listOf(unit("W1", "72", 2), unit("W2", "58", 1), unit("W3", "80", 3)),
            tenancies = listOf(tenancy("T1", "W1"), tenancy("T2", "W2"), tenancy("T3", "W3")),
            costs = costs.toList(),
        )
}
