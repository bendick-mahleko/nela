package de.nela.periods

import de.nela.calc.deadlines.Deadlines
import de.nela.calc.rules.NelaRuleSets
import de.nela.calc.rules.NoRuleSetException
import de.nela.calc.rules.RuleSet
import de.nela.calc.time.DateRange
import de.nela.costs.PeriodInfo
import de.nela.costs.PeriodLookup
import de.nela.platform.audit.AuditableEvent
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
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
import java.sql.ResultSet
import java.time.LocalDate
import java.util.UUID

enum class PeriodState { DRAFT, FINAL, SENT }

data class PeriodRow(
    val id: UUID,
    val propertyId: UUID,
    val range: DateRange,
    val ruleSetVersion: String,
    val state: PeriodState,
) {
    /** BR-01: the statement must reach the tenants by this day. */
    val statementDue: LocalDate get() = Deadlines.statementDue(range)
}

data class PeriodCreated(
    override val accountId: UUID,
    override val actorId: UUID,
    val periodId: UUID,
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
    private val events: ApplicationEventPublisher,
) {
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
        events.publishEvent(PeriodCreated(principal.accountId, principal.userId, id))
        return id
    }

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
    override fun period(periodId: UUID): PeriodInfo? =
        repository.find(periodId)?.let {
            PeriodInfo(it.id, it.propertyId, it.range, it.ruleSetVersion, draft = it.state == PeriodState.DRAFT)
        }
}

@Repository
class PeriodRepository(
    private val jdbc: JdbcClient,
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

    private fun row(rs: ResultSet) =
        PeriodRow(
            id = rs.getObject("id", UUID::class.java),
            propertyId = rs.getObject("property_id", UUID::class.java),
            range = DateRange(rs.getObject("date_from", LocalDate::class.java), rs.getObject("date_to", LocalDate::class.java)),
            ruleSetVersion = rs.getString("rule_set_version"),
            state = PeriodState.valueOf(rs.getString("state")),
        )
}
