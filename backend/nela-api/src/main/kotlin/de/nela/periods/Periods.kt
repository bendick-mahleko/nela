package de.nela.periods

import de.nela.calc.deadlines.Deadlines
import de.nela.calc.rules.NelaRuleSets
import de.nela.calc.rules.NoRuleSetException
import de.nela.calc.rules.RuleFeature
import de.nela.calc.rules.RuleSet
import de.nela.calc.time.DateRange
import de.nela.costs.PeriodInfo
import de.nela.costs.PeriodLookup
import de.nela.platform.audit.AuditableEvent
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import de.nela.properties.PropertyDirectory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.LocalDate
import java.util.UUID

enum class PeriodState { DRAFT, FINAL, SENT }

/** A suggested key for a cost category (carry-over, AC-04): the key type and, for a custom key, its name. */
data class KeyDefault(
    val type: String,
    val name: String? = null,
)

/** CO2 figures from the fuel invoices (CA-06) and the prepayment surcharge (CA-08). */
data class PeriodSettings(
    val co2Cost: BigDecimal?,
    val co2EmissionsKg: BigDecimal?,
    val surchargePercent: BigDecimal,
    /** HeizkostenV split for buildings without a metering service (CA-05), or null. */
    val heatingCostSplit: de.nela.calc.model.HeatingCostSplit? = null,
)

data class PeriodRow(
    val id: UUID,
    val propertyId: UUID,
    val range: DateRange,
    val ruleSetVersion: String,
    val state: PeriodState,
    val version: Int = 0,
    val settings: PeriodSettings = PeriodSettings(null, null, BigDecimal.ZERO),
    /** Keys used per cost category in the previous period (AC-04), suggested for new costs. */
    val keyDefaults: Map<String, KeyDefault> = emptyMap(),
    val heatingProvider: String? = null,
    /** Hints the landlord has read, as "CODE|subject". */
    val acknowledged: Set<String> = emptySet(),
) {
    /** BR-01: the statement must reach the tenants by this day. */
    val statementDue: LocalDate get() = Deadlines.statementDue(range)

    val ruleSet: RuleSet get() = NelaRuleSets.all.byVersion(ruleSetVersion)

    val draft: Boolean get() = state == PeriodState.DRAFT
}

/** A draft period's settings, heating results or acknowledged hints changed (audited). */
data class PeriodChanged(
    override val accountId: UUID,
    override val actorId: UUID,
    val periodId: UUID,
    val change: String,
) : AuditableEvent {
    override val action = "periods.period.$change"
    override val details get() = mapOf("period" to periodId.toString())
}

data class PeriodCreated(
    override val accountId: UUID,
    override val actorId: UUID,
    val periodId: UUID,
    /** BR-01: the day the statement must reach the tenants (deadlines listens). */
    val statementDue: LocalDate,
) : AuditableEvent {
    override val action = "periods.period.created"
    override val details get() = mapOf("period" to periodId.toString())
}

/**
 * Statement periods (design decision N4): the rule set is chosen by the period's end date when the
 * period is created and stays with it, so a later rule set never changes an existing statement.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class PeriodsService(
    private val repository: PeriodRepository,
    private val properties: PropertyDirectory,
    private val costs: de.nela.costs.CostInputs,
    private val events: ApplicationEventPublisher,
) {
    /**
     * AC-04 "Nächstes Jahr starten": the period right after [periodId], as long as it, with the rule set
     * of its own end date. Property, units, tenancies and prepayments are master data and simply stay;
     * the keys used per cost category and the metering service carry over as suggestions.
     */
    fun startNext(periodId: UUID): UUID {
        val previous = get(periodId)
        val from = previous.range.endInclusive.plusDays(1)
        val months =
            java.time.temporal.ChronoUnit.MONTHS
                .between(previous.range.start, previous.range.endInclusive.plusDays(1))
                .coerceIn(1, 12)
        val id = create(previous.propertyId, from, from.plusMonths(months).minusDays(1))
        val defaults =
            costs
                .forPeriod(periodId)
                .filter { it.key != null }
                .associate { cost ->
                    val key = cost.key!!
                    val name =
                        when (key) {
                            is de.nela.calc.model.AllocationKey.Custom -> key.name
                            is de.nela.calc.model.AllocationKey.Meters -> key.meterType.name
                            else -> null
                        }
                    cost.category.name to KeyDefault(key.type.name, name)
                }.toSortedMap()
        repository.carryOver(id, defaults, previous.heatingProvider)
        // CE-07: fixed yearly costs as drafts; the HeizkostenV split settings stay as they were (CA-05).
        costs.carryOver(periodId, id, NelaPrincipal.current().accountId, months)
        if (previous.settings.heatingCostSplit != null && RuleFeature.HEATING_COST_SPLIT in get(id).ruleSet.features) {
            repository.saveHeatingCostSplit(id, previous.settings.heatingCostSplit)
        }
        return id
    }

    fun ruleSets(): List<RuleSet> = NelaRuleSets.released

    fun list(propertyId: UUID): List<PeriodRow> {
        properties.findProperty(propertyId) ?: throw notFound("PROPERTY")
        return repository.forProperty(propertyId)
    }

    fun get(id: UUID): PeriodRow = repository.find(id) ?: throw notFound("PERIOD")

    fun create(
        propertyId: UUID,
        dateFrom: LocalDate,
        dateTo: LocalDate,
    ): UUID {
        properties.findProperty(propertyId) ?: throw notFound("PROPERTY")
        if (dateTo.isBefore(dateFrom)) invalid("PERIOD_ENDS_BEFORE_START", "The period can't end before it starts.")
        val range = DateRange(dateFrom, dateTo)
        val rules =
            try {
                NelaRuleSets.all.forPeriod(range)
            } catch (e: NoRuleSetException) {
                throw NelaException(
                    "NO_RULE_SET",
                    HttpStatus.UNPROCESSABLE_CONTENT,
                    "NELA can't yet prepare statements for periods ending on $dateTo.",
                )
            }
        if (!dateTo.isBefore(dateFrom.plusMonths(rules.maxPeriodMonths))) {
            invalid("PERIOD_TOO_LONG", "A statement can cover at most ${rules.maxPeriodMonths} months (§ 556 Abs. 3 BGB).")
        }
        if (repository.forProperty(propertyId).any { it.range.overlaps(range) }) overlap()
        val id = UUID.randomUUID()
        try {
            repository.insert(id, NelaPrincipal.current().accountId, propertyId, range, rules.version)
        } catch (e: DataIntegrityViolationException) {
            if (e.message?.contains("period_no_overlap") == true) overlap()
            throw e
        }
        val principal = NelaPrincipal.current()
        events.publishEvent(PeriodCreated(principal.accountId, principal.userId, id, Deadlines.statementDue(range)))
        return id
    }

    /** CO2 figures and the surcharge (CA-06, CA-08); only while the period is a draft. */
    fun updateSettings(
        id: UUID,
        version: Int,
        settings: PeriodSettings,
    ): PeriodRow {
        val period = editable(id)
        if ((settings.co2Cost == null) != (settings.co2EmissionsKg == null)) {
            invalid("CO2_FIGURES_INCOMPLETE", "Please enter both the CO2 costs and the emissions from the fuel invoice.")
        }
        if (settings.surchargePercent > period.ruleSet.maxSurchargePercent) {
            invalid("SURCHARGE_OUT_OF_RANGE", "The surcharge can be at most ${period.ruleSet.maxSurchargePercent.toPlainString()} %.")
        }
        settings.heatingCostSplit?.let { split ->
            val rules = period.ruleSet.heatingCostSplit
            if (rules == null || RuleFeature.HEATING_COST_SPLIT !in period.ruleSet.features) {
                invalid("HEATING_SPLIT_NOT_AVAILABLE", "The HeizkostenV split is available for periods ending in 2028 or later.")
            }
            val range = rules.minConsumptionPercent..rules.maxConsumptionPercent
            if (split.heatingByConsumptionPercent !in range || split.hotWaterByConsumptionPercent !in range) {
                invalid(
                    "HEATING_SPLIT_PERCENT_INVALID",
                    "The share by consumption must be between 50 and 70 percent (§§ 7, 8 HeizkostenV).",
                )
            }
            if (split.heatingMeterType !in setOf(de.nela.calc.model.MeterType.HEAT, de.nela.calc.model.MeterType.HEAT_COST_ALLOCATOR)) {
                invalid("HEATING_SPLIT_METER_TYPE_INVALID", "Heating is measured with heat meters or heat cost allocators.")
            }
        }
        if (!repository.updateSettings(id, version, settings)) throw Etags.conflict()
        publish(PeriodChanged(NelaPrincipal.current().accountId, NelaPrincipal.current().userId, id, "settings"))
        return get(id)
    }

    /** A period whose data can still change (Stage 7 freezes it when finalised). */
    fun editable(id: UUID): PeriodRow {
        val period = get(id)
        if (!period.draft) {
            throw NelaException("PERIOD_NOT_DRAFT", HttpStatus.CONFLICT, "This statement is finalised and can't be changed.")
        }
        return period
    }

    private fun publish(event: AuditableEvent) = events.publishEvent(event)

    private fun overlap(): Nothing =
        throw NelaException("PERIOD_OVERLAP", HttpStatus.CONFLICT, "This property already has a statement period covering these days.")

    private fun invalid(
        code: String,
        detail: String,
    ): Nothing = throw NelaException(code, HttpStatus.BAD_REQUEST, detail)
}

/** Answers the costs module's [PeriodLookup] port. */
@Component
class PeriodDirectory(
    private val repository: PeriodRepository,
) : PeriodLookup {
    override fun period(periodId: UUID): PeriodInfo? = repository.find(periodId)?.info()

    override fun openPeriodFor(
        propertyId: UUID,
        day: LocalDate,
    ): PeriodInfo? {
        val drafts = repository.forProperty(propertyId).filter { it.state == PeriodState.DRAFT }
        return (drafts.firstOrNull { day in it.range } ?: drafts.firstOrNull())?.info()
    }

    private fun PeriodRow.info() = PeriodInfo(id, propertyId, range, ruleSetVersion, draft = state == PeriodState.DRAFT)
}

@Repository
class PeriodRepository(
    private val jdbc: JdbcClient,
    private val json: tools.jackson.databind.json.JsonMapper,
) {
    fun forProperty(propertyId: UUID): List<PeriodRow> =
        jdbc
            .sql("SELECT * FROM period WHERE property_id = :p ORDER BY date_from DESC, id")
            .param("p", propertyId)
            .query { rs, _ -> row(rs) }
            .list()

    fun find(id: UUID): PeriodRow? =
        jdbc
            .sql("SELECT * FROM period WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> row(rs) }
            .optional()
            .orElse(null)

    fun insert(
        id: UUID,
        accountId: UUID,
        propertyId: UUID,
        range: DateRange,
        ruleSetVersion: String,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO period (id, account_id, property_id, date_from, date_to, rule_set_version)
                VALUES (:id, :account, :property, :from, :to, :rules)
                """.trimIndent(),
            ).param("id", id)
            .param("account", accountId)
            .param("property", propertyId)
            .param("from", range.start)
            .param("to", range.endInclusive)
            .param("rules", ruleSetVersion)
            .update()
    }

    fun updateSettings(
        id: UUID,
        version: Int,
        s: PeriodSettings,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE period SET co2_cost = :co2, co2_emissions_kg = :kg, surcharge_percent = :surcharge,
                       heating_cost_split = CAST(:split AS jsonb), version = version + 1
                 WHERE id = :id AND version = :version AND state = 'DRAFT'
                """.trimIndent(),
            ).param("id", id)
            .param("version", version)
            .param("co2", s.co2Cost)
            .param("kg", s.co2EmissionsKg)
            .param("surcharge", s.surchargePercent)
            .param("split", s.heatingCostSplit?.let(::splitJson))
            .update() == 1

    /** Carries the HeizkostenV settings into the next period (CA-05). */
    fun saveHeatingCostSplit(
        id: UUID,
        split: de.nela.calc.model.HeatingCostSplit,
    ) {
        jdbc
            .sql("UPDATE period SET heating_cost_split = CAST(:split AS jsonb) WHERE id = :id")
            .param("id", id)
            .param("split", splitJson(split))
            .update()
    }

    private fun splitJson(s: de.nela.calc.model.HeatingCostSplit): String =
        json.writeValueAsString(
            buildMap {
                put("heatingByConsumptionPercent", s.heatingByConsumptionPercent.toPlainString())
                put("hotWaterByConsumptionPercent", s.hotWaterByConsumptionPercent.toPlainString())
                put("heatingMeterType", s.heatingMeterType.name)
                s.hotWaterMethod?.let { put("hotWaterMethod", it.name) }
                s.hotWaterTemperature?.let { put("hotWaterTemperature", it.toPlainString()) }
                s.fuelQuantity?.let { put("fuelQuantity", it.toPlainString()) }
                s.fuelUnit?.let { put("fuelUnit", it.name) }
            },
        )

    private fun split(text: String?): de.nela.calc.model.HeatingCostSplit? =
        text?.let { json.readTree(it) }?.let { n ->
            fun opt(f: String) = n.path(f).takeIf { !it.isMissingNode && !it.isNull }?.asString()
            de.nela.calc.model.HeatingCostSplit(
                heatingByConsumptionPercent = BigDecimal(n.path("heatingByConsumptionPercent").asString()),
                hotWaterByConsumptionPercent = BigDecimal(n.path("hotWaterByConsumptionPercent").asString()),
                heatingMeterType =
                    de.nela.calc.model.MeterType
                        .valueOf(n.path("heatingMeterType").asString()),
                hotWaterMethod = opt("hotWaterMethod")?.let(de.nela.calc.model.HotWaterMethod::valueOf),
                hotWaterTemperature = opt("hotWaterTemperature")?.let(::BigDecimal),
                fuelQuantity = opt("fuelQuantity")?.let(::BigDecimal),
                fuelUnit = opt("fuelUnit")?.let(de.nela.calc.model.FuelUnit::valueOf),
            )
        }

    /** Bumps the version (optimistic lock) when the heating results are replaced. */
    fun touchHeating(
        id: UUID,
        version: Int,
        provider: String?,
    ): Boolean =
        jdbc
            .sql(
                "UPDATE period SET heating_provider = :provider, version = version + 1 WHERE id = :id AND version = :version AND state = 'DRAFT'",
            ).param("id", id)
            .param("version", version)
            .param("provider", provider)
            .update() == 1

    fun carryOver(
        id: UUID,
        keyDefaults: Map<String, KeyDefault>,
        heatingProvider: String?,
    ) {
        jdbc
            .sql("UPDATE period SET key_defaults = CAST(:keys AS jsonb), heating_provider = :provider WHERE id = :id")
            .param("id", id)
            .param("keys", json.writeValueAsString(keyDefaults))
            .param("provider", heatingProvider)
            .update()
    }

    /** Moves the period to [to] if it is in one of [from]; false otherwise. */
    fun setState(
        id: UUID,
        from: Set<PeriodState>,
        to: PeriodState,
    ): Boolean =
        jdbc
            .sql("UPDATE period SET state = :to, version = version + 1 WHERE id = :id AND state = ANY (:from)")
            .param("id", id)
            .param("to", to.name)
            .param("from", from.map { it.name }.toTypedArray())
            .update() == 1

    fun acknowledge(
        id: UUID,
        entry: String,
    ) {
        jdbc
            .sql(
                """
                UPDATE period SET acknowledged_hints = array_append(acknowledged_hints, :entry)
                 WHERE id = :id AND NOT (:entry = ANY (acknowledged_hints))
                """.trimIndent(),
            ).param("id", id)
            .param("entry", entry)
            .update()
    }

    fun withdraw(
        id: UUID,
        entry: String,
    ) {
        jdbc
            .sql("UPDATE period SET acknowledged_hints = array_remove(acknowledged_hints, :entry) WHERE id = :id")
            .param("id", id)
            .param("entry", entry)
            .update()
    }

    private fun row(rs: ResultSet): PeriodRow {
        @Suppress("UNCHECKED_CAST")
        val acknowledged = (rs.getArray("acknowledged_hints").array as Array<String>).toSet()
        return PeriodRow(
            id = rs.getObject("id", UUID::class.java),
            propertyId = rs.getObject("property_id", UUID::class.java),
            range = DateRange(rs.getObject("date_from", LocalDate::class.java), rs.getObject("date_to", LocalDate::class.java)),
            ruleSetVersion = rs.getString("rule_set_version"),
            state = PeriodState.valueOf(rs.getString("state")),
            version = rs.getInt("version"),
            settings =
                PeriodSettings(
                    rs.getBigDecimal("co2_cost"),
                    rs.getBigDecimal("co2_emissions_kg"),
                    rs.getBigDecimal("surcharge_percent"),
                    split(rs.getString("heating_cost_split")),
                ),
            heatingProvider = rs.getString("heating_provider"),
            acknowledged = acknowledged,
            keyDefaults =
                rs.getString("key_defaults")?.let { text ->
                    json.readTree(text).properties().associate { (category, key) ->
                        category to
                            KeyDefault(key.path("type").asString(), key.path("name").takeIf { !it.isMissingNode && !it.isNull }?.asString())
                    }
                } ?: emptyMap(),
        )
    }
}
