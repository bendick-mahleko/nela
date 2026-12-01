package de.nela.costs

import de.nela.calc.model.AllocationKey
import de.nela.calc.model.Consumer
import de.nela.calc.model.CostCategory
import de.nela.calc.model.CostId
import de.nela.calc.model.KeyType
import de.nela.calc.model.LabourType
import de.nela.calc.model.MeterType
import de.nela.calc.model.TenancyId
import de.nela.calc.model.UnitId
import de.nela.calc.rules.NelaRuleSets
import de.nela.calc.rules.Passability
import de.nela.calc.rules.RuleSet
import de.nela.calc.time.DateRange
import de.nela.platform.audit.AuditableEvent
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.LocalDate
import java.util.UUID

/** What the costs module needs to know about a statement period; implemented by the periods module. */
data class PeriodInfo(
    val id: UUID,
    val propertyId: UUID,
    val range: DateRange,
    val ruleSetVersion: String,
    /** False once the period is finalised (Stage 7): its costs are then frozen. */
    val draft: Boolean,
) {
    val ruleSet: RuleSet get() = NelaRuleSets.all.byVersion(ruleSetVersion)
}

/** Port to the periods module (which depends on costs, so costs can't call it directly). */
interface PeriodLookup {
    /** The period if it exists in the current account (RLS), else null. */
    fun period(periodId: UUID): PeriodInfo?

    /**
     * The draft period of [propertyId] for a cost dated [day] (ERIKA intake, Stage 9): the draft period
     * containing the day, else the newest draft period, else null.
     */
    fun openPeriodFor(
        propertyId: UUID,
        day: LocalDate,
    ): PeriodInfo?
}

data class KeyData(
    val type: KeyType,
    /** Name of a custom key. */
    val name: String? = null,
    /** Consumption per tenancy id or `vacancy:<unitId>` (CONSUMPTION only). */
    val values: Map<String, BigDecimal>? = null,
    /** Whose readings give the consumption (METER only, PT-05). */
    val meterType: MeterType? = null,
)

data class CostData(
    val category: CostCategory,
    val description: String,
    val supplier: String?,
    val costDate: LocalDate?,
    val amount: BigDecimal,
    val passableAmount: BigDecimal,
    val labourAmount: BigDecimal,
    val labourType: LabourType?,
    val billedFrom: LocalDate?,
    val billedTo: LocalDate?,
    /** Null until chosen: a blocker for finalising, not for calculating (BR-09). */
    val key: KeyData?,
    val receiptId: UUID?,
)

data class CostHint(
    val code: String,
    val rule: String,
    val message: String,
)

data class CostRow(
    val id: UUID,
    val periodId: UUID,
    val data: CostData,
    val source: String,
    val version: Int,
    /** Suggested from last year and not confirmed yet (CE-07): not calculated, finalising waits. */
    val draft: Boolean = false,
)

data class CostView(
    val row: CostRow,
    val hints: List<CostHint>,
)

data class CostChanged(
    override val accountId: UUID,
    override val actorId: UUID,
    val costId: UUID,
    val change: String,
) : AuditableEvent {
    override val action = "costs.cost.$change"
    override val details get() = mapOf("cost" to costId.toString())
}

/** One entry of the category picker (CE-01): label and explanation come from the period's rule set. */
data class CategoryInfo(
    val category: CostCategory,
    val label: String,
    val explanation: String,
    val passable: Boolean,
)

/**
 * Cost lines of a period (CE-01 to CE-06). Runs in the request's tenant transaction. Amounts are
 * checked here as the engine checks them, so the landlord sees mistakes while typing, not at the end.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class CostsService(
    private val repository: CostRepository,
    private val receipts: ReceiptRepository,
    private val periods: PeriodLookup,
    private val events: ApplicationEventPublisher,
) {
    fun categories(periodId: UUID): List<CategoryInfo> {
        val period = period(periodId)
        val rules = period.ruleSet
        return CostCategory.entries.map {
            CategoryInfo(
                category = it,
                label = rules.categoryLabel(it),
                explanation = rules.categoryExplanation(it),
                passable = rules.passability(it, period.range) == Passability.Passable,
            )
        }
    }

    fun list(periodId: UUID): List<CostView> {
        val period = period(periodId)
        return repository.forPeriod(periodId).map { CostView(it, hints(it.data, period)) }
    }

    fun get(id: UUID): CostView {
        val row = repository.find(id) ?: throw notFound("COST")
        return CostView(row, hints(row.data, period(row.periodId)))
    }

    fun create(
        periodId: UUID,
        data: CostData,
    ): UUID {
        val period = editable(periodId)
        validate(data, period)
        val id = UUID.randomUUID()
        repository.insert(id, NelaPrincipal.current().accountId, periodId, data, source = "MANUAL")
        publish(id, "created")
        return id
    }

    fun update(
        id: UUID,
        version: Int,
        data: CostData,
    ): CostView {
        val current = repository.find(id) ?: throw notFound("COST")
        val period = editable(current.periodId)
        validate(data, period)
        if (!repository.update(id, version, data)) throw Etags.conflict()
        publish(id, "changed")
        return get(id)
    }

    fun delete(id: UUID) {
        val current = repository.find(id) ?: throw notFound("COST")
        editable(current.periodId)
        repository.delete(id)
        publish(id, "deleted")
    }

    /** CE-07: the landlord has checked a cost suggested from last year; from now on it is calculated. */
    fun confirm(
        id: UUID,
        version: Int,
    ): CostView {
        val current = repository.find(id) ?: throw notFound("COST")
        val period = editable(current.periodId)
        validate(current.data, period)
        if (!repository.confirm(id, version)) throw Etags.conflict()
        publish(id, "confirmed")
        return get(id)
    }

    /**
     * Hints shown next to a cost line (CE-06): the category can't be passed on, or needs a mention in
     * the lease. The texts are the rule set's, the same the statement warnings use.
     */
    fun hints(
        data: CostData,
        period: PeriodInfo,
    ): List<CostHint> {
        val rules = period.ruleSet
        val costRange =
            if (data.billedFrom != null && data.billedTo != null) DateRange(data.billedFrom, data.billedTo) else period.range
        val params = mapOf("cost" to data.description, "category" to rules.categoryLabel(data.category))
        return buildList {
            val passability = rules.passability(data.category, costRange)
            if (passability is Passability.NotPassable) {
                add(CostHint(passability.reason, passability.rule, rules.warningText(passability.reason, params)))
            }
            rules.categoryHint(data.category)?.let { add(CostHint(it, "BR-03", rules.warningText(it, params))) }
        }
    }

    private fun period(periodId: UUID): PeriodInfo = periods.period(periodId) ?: throw notFound("PERIOD")

    private fun editable(periodId: UUID): PeriodInfo {
        val period = period(periodId)
        if (!period.draft) {
            throw NelaException("PERIOD_NOT_DRAFT", HttpStatus.CONFLICT, "This statement is finalised; its costs can't be changed.")
        }
        return period
    }

    private fun validate(
        d: CostData,
        period: PeriodInfo,
    ) {
        if (d.description.isBlank()) invalid("COST_DESCRIPTION_REQUIRED", "Please describe the cost.")
        if (d.passableAmount > d.amount) {
            invalid("COST_PASSABLE_EXCEEDS_AMOUNT", "The passable part can't be higher than the amount.")
        }
        if (d.labourAmount > d.passableAmount) {
            invalid("COST_LABOUR_EXCEEDS_PASSABLE", "The labour share can't be higher than the passable part.")
        }
        if (d.labourAmount.signum() > 0 && d.labourType == null) {
            invalid("COST_LABOUR_TYPE_REQUIRED", "Please say whether the labour is a household service or trades work.")
        }
        if ((d.billedFrom == null) != (d.billedTo == null)) {
            invalid("COST_BILLING_PERIOD_INCOMPLETE", "Please enter both the start and the end of the billing period.")
        }
        if (d.billedFrom != null && d.billedTo != null) {
            if (d.billedTo.isBefore(d.billedFrom)) invalid("COST_BILLING_PERIOD_INVALID", "The billing period ends before it starts.")
            if (!DateRange(d.billedFrom, d.billedTo).overlaps(period.range)) {
                invalid("COST_OUTSIDE_PERIOD", "The billing period has no day in the statement period.")
            }
        }
        val key = d.key
        if (key != null && key.type !in period.ruleSet.allowedKeys) invalid("KEY_NOT_ALLOWED", "This allocation key is not allowed.")
        when (key?.type) {
            KeyType.CUSTOM -> {
                if (key.name.isNullOrBlank()) invalid("KEY_NAME_REQUIRED", "Please choose which custom key to use.")
            }

            KeyType.CONSUMPTION -> {
                val values = key.values.orEmpty()
                if (values.isEmpty()) invalid("KEY_VALUES_REQUIRED", "Please enter the consumption per tenancy.")
                if (values.keys.any { !CONSUMER.matches(it) }) invalid("KEY_VALUES_INVALID", "Unknown consumer in the consumption values.")
            }

            KeyType.METER -> {
                if (key.meterType == null) invalid("KEY_METER_TYPE_REQUIRED", "Please choose which meters give the consumption.")
            }

            else -> {
                Unit
            }
        }
        if (d.receiptId != null && receipts.find(d.receiptId) == null) throw notFound("RECEIPT")
    }

    private fun publish(
        id: UUID,
        change: String,
    ) {
        val principal = NelaPrincipal.current()
        events.publishEvent(CostChanged(principal.accountId, principal.userId, id, change))
    }

    private fun invalid(
        code: String,
        detail: String,
    ): Nothing = throw NelaException(code, HttpStatus.BAD_REQUEST, detail)

    companion object {
        private val UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
        internal val CONSUMER = Regex("^(vacancy:)?$UUID_PATTERN$")
    }
}

/**
 * Published interface for the periods module (Stage 6): a period's costs as the engine's input. The
 * whole amount and its passable part go to the engine (CE-03); the engine allocates only the passable
 * part and books the rest to the landlord, so the landlord summary still adds up.
 */
@Service
class CostInputs(
    private val repository: CostRepository,
) {
    /** Confirmed costs only: a suggestion from last year counts once the landlord has checked it (CE-07). */
    fun forPeriod(periodId: UUID): List<de.nela.calc.model.Cost> =
        repository.forPeriod(periodId).filter { !it.draft }.map { it.engineCost() }

    /** Suggestions from last year still waiting for the landlord (finalising is refused while any are open). */
    fun openDrafts(periodId: UUID): Int = repository.forPeriod(periodId).count { it.draft }

    /**
     * CE-07: the fixed yearly costs of the previous period (property tax, insurance, waste and street
     * cleaning, chimney sweep, aerial) as unconfirmed drafts of the new one, with their billing period
     * moved by [months]. Without receipts; consumption values aren't carried, they change every year.
     */
    fun carryOver(
        fromPeriodId: UUID,
        toPeriodId: UUID,
        accountId: UUID,
        months: Long,
    ): Int {
        val recurring = repository.forPeriod(fromPeriodId).filter { !it.draft && it.data.category in RECURRING }
        recurring.forEach { cost ->
            val d = cost.data
            val key = d.key?.let { if (it.type == KeyType.CONSUMPTION) it.copy(values = null) else it }
            repository.insert(
                UUID.randomUUID(),
                accountId,
                toPeriodId,
                d.copy(
                    costDate = d.costDate?.plusMonths(months),
                    billedFrom = d.billedFrom?.plusMonths(months),
                    billedTo = d.billedTo?.plusMonths(months),
                    key = key,
                    receiptId = null,
                ),
                source = "CARRIED_OVER",
                draft = true,
                carriedFrom = cost.id,
            )
        }
        return recurring.size
    }

    companion object {
        /** Fixed yearly costs offered again in the next period (CE-07). */
        val RECURRING =
            setOf(
                CostCategory.GRUNDSTEUER,
                CostCategory.VERSICHERUNG,
                CostCategory.STRASSENREINIGUNG_MUELL,
                CostCategory.SCHORNSTEINREINIGUNG,
                CostCategory.ANTENNE_BREITBAND,
            )

        fun CostRow.engineCost(): de.nela.calc.model.Cost =
            de.nela.calc.model.Cost(
                id = CostId(id.toString()),
                category = data.category,
                description = data.description,
                amount = data.amount,
                passableAmount = data.passableAmount,
                labourAmount = data.labourAmount,
                labourType = data.labourType,
                billedFrom = data.billedFrom,
                billedTo = data.billedTo,
                key = data.key?.engineKey(),
            )

        private fun KeyData.engineKey(): AllocationKey? =
            when (type) {
                KeyType.LIVING_AREA -> {
                    AllocationKey.LivingArea
                }

                KeyType.OCCUPANTS -> {
                    AllocationKey.Occupants
                }

                KeyType.UNITS -> {
                    AllocationKey.Units
                }

                KeyType.OWNERSHIP_SHARE -> {
                    AllocationKey.OwnershipShare
                }

                KeyType.CUSTOM -> {
                    name?.let { AllocationKey.Custom(it) }
                }

                KeyType.METER -> {
                    meterType?.let { AllocationKey.Meters(it) }
                }

                KeyType.CONSUMPTION -> {
                    AllocationKey.Consumption(
                        values.orEmpty().entries.associate { (consumer, value) ->
                            val c =
                                if (consumer.startsWith("vacancy:")) {
                                    Consumer.OfVacancy(UnitId(consumer.removePrefix("vacancy:")))
                                } else {
                                    Consumer.OfTenancy(TenancyId(consumer))
                                }
                            c to value
                        },
                    )
                }
            }
    }
}

@Repository
class CostRepository(
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
) {
    fun forPeriod(periodId: UUID): List<CostRow> =
        jdbc
            .sql("SELECT * FROM cost WHERE period_id = :p ORDER BY created_at DESC, id")
            .param("p", periodId)
            .query { rs, _ -> row(rs) }
            .list()

    fun find(id: UUID): CostRow? =
        jdbc
            .sql("SELECT * FROM cost WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> row(rs) }
            .optional()
            .orElse(null)

    /** The category last used for a supplier in this account (category suggestion, CE-02). */
    fun lastCategoryOf(supplier: String): CostCategory? =
        jdbc
            .sql("SELECT category FROM cost WHERE lower(supplier) = lower(:s) ORDER BY created_at DESC LIMIT 1")
            .param("s", supplier.trim())
            .query(String::class.java)
            .optional()
            .map { CostCategory.valueOf(it) }
            .orElse(null)

    fun insert(
        id: UUID,
        accountId: UUID,
        periodId: UUID,
        d: CostData,
        source: String,
        draft: Boolean = false,
        carriedFrom: UUID? = null,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO cost (id, account_id, period_id, category, description, supplier, cost_date, amount, passable_amount,
                                  labour_amount, labour_type, billed_from, billed_to, key_type, key_name, key_values, receipt_id, source,
                                  draft, carried_from)
                VALUES (:id, :account, :period, :category, :description, :supplier, :costDate, :amount, :passable,
                        :labour, :labourType, :billedFrom, :billedTo, :keyType, :keyName, CAST(:keyValues AS jsonb), :receipt, :source,
                        :draft, :carriedFrom)
                """.trimIndent(),
            ).param("id", id)
            .param("account", accountId)
            .param("period", periodId)
            .param("source", source)
            .param("draft", draft)
            .param("carriedFrom", carriedFrom)
            .params(params(d))
            .update()
    }

    fun update(
        id: UUID,
        version: Int,
        d: CostData,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE cost SET category = :category, description = :description, supplier = :supplier, cost_date = :costDate,
                       amount = :amount, passable_amount = :passable, labour_amount = :labour, labour_type = :labourType,
                       billed_from = :billedFrom, billed_to = :billedTo, key_type = :keyType, key_name = :keyName,
                       key_values = CAST(:keyValues AS jsonb), receipt_id = :receipt, version = version + 1, updated_at = now()
                 WHERE id = :id AND version = :version
                """.trimIndent(),
            ).param("id", id)
            .param("version", version)
            .params(params(d))
            .update() == 1

    fun delete(id: UUID) {
        jdbc.sql("DELETE FROM cost WHERE id = :id").param("id", id).update()
    }

    fun confirm(
        id: UUID,
        version: Int,
    ): Boolean =
        jdbc
            .sql("UPDATE cost SET draft = false, version = version + 1, updated_at = now() WHERE id = :id AND version = :version AND draft")
            .param("id", id)
            .param("version", version)
            .update() == 1

    private fun params(d: CostData) =
        mapOf(
            "category" to d.category.name,
            "description" to d.description.trim(),
            "supplier" to d.supplier?.trim()?.takeIf { it.isNotEmpty() },
            "costDate" to d.costDate,
            "amount" to d.amount,
            "passable" to d.passableAmount,
            "labour" to d.labourAmount,
            "labourType" to d.labourType?.name,
            "billedFrom" to d.billedFrom,
            "billedTo" to d.billedTo,
            "keyType" to d.key?.type?.name,
            "keyName" to
                when (d.key?.type) {
                    KeyType.CUSTOM -> {
                        d.key.name
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                    }

                    KeyType.METER -> {
                        d.key.meterType?.name
                    }

                    else -> {
                        null
                    }
                },
            "keyValues" to
                d.key
                    ?.values
                    ?.takeIf { d.key.type == KeyType.CONSUMPTION }
                    ?.mapValues { it.value.toPlainString() }
                    ?.let { json.writeValueAsString(it.toSortedMap()) },
            "receipt" to d.receiptId,
        )

    private fun row(rs: ResultSet): CostRow {
        val values =
            rs.getString("key_values")?.let { text ->
                json.readTree(text).properties().associate { (k, v) -> k to BigDecimal(v.asString()) }
            }
        return CostRow(
            id = rs.getObject("id", UUID::class.java),
            periodId = rs.getObject("period_id", UUID::class.java),
            data =
                CostData(
                    category = CostCategory.valueOf(rs.getString("category")),
                    description = rs.getString("description"),
                    supplier = rs.getString("supplier"),
                    costDate = rs.getObject("cost_date", LocalDate::class.java),
                    amount = rs.getBigDecimal("amount"),
                    passableAmount = rs.getBigDecimal("passable_amount"),
                    labourAmount = rs.getBigDecimal("labour_amount"),
                    labourType = rs.getString("labour_type")?.let { LabourType.valueOf(it) },
                    billedFrom = rs.getObject("billed_from", LocalDate::class.java),
                    billedTo = rs.getObject("billed_to", LocalDate::class.java),
                    key =
                        rs.getString("key_type")?.let {
                            val type = KeyType.valueOf(it)
                            val name = rs.getString("key_name")
                            if (type == KeyType.METER) {
                                KeyData(type, meterType = name?.let(MeterType::valueOf))
                            } else {
                                KeyData(type, name, values)
                            }
                        },
                    receiptId = rs.getObject("receipt_id", UUID::class.java),
                ),
            source = rs.getString("source"),
            version = rs.getInt("version"),
            draft = rs.getBoolean("draft"),
        )
    }
}
