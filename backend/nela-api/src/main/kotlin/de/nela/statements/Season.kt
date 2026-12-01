package de.nela.statements

import de.nela.calc.deadlines.Deadlines
import de.nela.periods.Recalculation
import de.nela.platform.audit.AuditableEvent
import de.nela.platform.jobs.JobContext
import de.nela.platform.jobs.JobHandler
import de.nela.platform.jobs.JobQueue
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.tenancy.TenantContext
import de.nela.platform.web.Etags
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.LocalDate
import java.util.UUID

enum class ObjectionOutcome { OPEN, CORRECTED, REJECTED, WITHDRAWN }

data class ObjectionData(
    val receivedOn: LocalDate,
    val outcome: ObjectionOutcome,
    val note: String?,
)

data class ObjectionRow(
    val tenantStatementId: UUID,
    val data: ObjectionData,
    val version: Int,
)

/** BR-02: a tenant objected to a statement, or the outcome changed (audited). */
data class ObjectionRecorded(
    override val accountId: UUID,
    override val actorId: UUID,
    val tenantStatementId: UUID,
    val outcome: ObjectionOutcome,
) : AuditableEvent {
    override val action = "statements.objection.recorded"
    override val details get() = mapOf("tenantStatement" to tenantStatementId.toString(), "outcome" to outcome.name)
}

/**
 * BR-02 and the season metric "< 2 % disputed statements": the landlord records a tenant's objection
 * with the day it arrived and, later, its outcome. An objection after the 12-month period is marked
 * late (the landlord may refuse it); a correction itself goes through a new statement version.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class ObjectionService(
    private val statements: StatementRepository,
    private val repository: ObjectionRepository,
    private val events: ApplicationEventPublisher,
) {
    fun save(
        tenantStatementId: UUID,
        version: Int,
        data: ObjectionData,
    ): Pair<ObjectionRow, Boolean> {
        val tenant = statements.tenant(tenantStatementId) ?: throw notFound("TENANT_STATEMENT")
        val delivered =
            Delivered.dayOf(statements.deliveriesOf(tenant.id))
                ?: throw NelaException(
                    "OBJECTION_BEFORE_DELIVERY",
                    HttpStatus.CONFLICT,
                    "Record the delivery first; objections run from it.",
                )
        if (data.receivedOn.isBefore(delivered)) {
            throw NelaException(
                "OBJECTION_DATE_INVALID",
                HttpStatus.BAD_REQUEST,
                "An objection can't arrive before the statement was delivered.",
            )
        }
        val clean =
            data.copy(
                note =
                    data.note
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.take(2000),
            )
        val principal = NelaPrincipal.current()
        val saved =
            if (version ==
                0
            ) {
                repository.insert(principal.accountId, tenant.id, clean)
            } else {
                repository.update(tenant.id, version, clean)
            }
        if (!saved) throw Etags.conflict()
        events.publishEvent(ObjectionRecorded(principal.accountId, principal.userId, tenant.id, clean.outcome))
        val row = repository.find(tenant.id)!!
        return row to row.data.receivedOn.isAfter(Deadlines.objectionUntil(delivered))
    }
}

/** When the tenant got the statement: the day it was sent, delivered or handed over. */
object Delivered {
    fun dayOf(events: List<DeliveryRow>): LocalDate? =
        events
            .filter { it.status in setOf(DeliveryStatus.SENT, DeliveryStatus.DELIVERED, DeliveryStatus.HANDED_OVER) }
            .minByOrNull { it.occurredOn }
            ?.occurredOn
}

@Repository
class ObjectionRepository(
    private val jdbc: JdbcClient,
) {
    fun find(tenantStatementId: UUID): ObjectionRow? =
        jdbc
            .sql("SELECT * FROM statement_objection WHERE tenant_statement_id = :t")
            .param("t", tenantStatementId)
            .query { rs, _ ->
                ObjectionRow(
                    rs.getObject("tenant_statement_id", UUID::class.java),
                    ObjectionData(
                        rs.getObject("received_on", LocalDate::class.java),
                        ObjectionOutcome.valueOf(rs.getString("outcome")),
                        rs.getString("note"),
                    ),
                    rs.getInt("version"),
                )
            }.optional()
            .orElse(null)

    fun forVersion(versionId: UUID): Map<UUID, ObjectionRow> =
        jdbc
            .sql(
                "SELECT o.tenant_statement_id FROM statement_objection o JOIN tenant_statement t ON t.id = o.tenant_statement_id WHERE t.version_id = :v",
            ).param("v", versionId)
            .query(UUID::class.java)
            .list()
            .mapNotNull { it?.let(::find) }
            .associateBy { it.tenantStatementId }

    fun insert(
        accountId: UUID,
        tenantStatementId: UUID,
        d: ObjectionData,
    ): Boolean =
        jdbc
            .sql(
                """
                INSERT INTO statement_objection (id, account_id, tenant_statement_id, received_on, outcome, note)
                VALUES (:id, :a, :t, :on, :outcome, :note) ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).param("id", UUID.randomUUID())
            .param("a", accountId)
            .param("t", tenantStatementId)
            .param("on", d.receivedOn)
            .param("outcome", d.outcome.name)
            .param("note", d.note)
            .update() == 1

    fun update(
        tenantStatementId: UUID,
        version: Int,
        d: ObjectionData,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE statement_objection SET received_on = :on, outcome = :outcome, note = :note, version = version + 1, updated_at = now()
                 WHERE tenant_statement_id = :t AND version = :v
                """.trimIndent(),
            ).param("t", tenantStatementId)
            .param("v", version)
            .param("on", d.receivedOn)
            .param("outcome", d.outcome.name)
            .param("note", d.note)
            .update() == 1
}

data class ReproducibilityResult(
    val runId: UUID,
    val checked: Int,
    val failed: List<UUID>,
)

/**
 * Stage 12, design decision N5: every frozen statement version is recalculated from its stored input
 * with its recorded rule set; the result's hash must equal the stored one. Read-only, so it runs in
 * production at night (no copy of personal data to staging is needed). Each account is visited in its
 * own RLS scope; the run stores counts and the ids of differing versions only.
 */
@Component
class ReproducibilityCheck(
    private val jdbc: JdbcClient,
    private val tenant: TenantContext,
    private val statements: StatementRepository,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val tx = TransactionTemplate(transactionManager)

    fun run(): ReproducibilityResult {
        val runId = UUID.randomUUID()
        tx.executeWithoutResult { jdbc.sql("INSERT INTO reproducibility_run (id) VALUES (:id)").param("id", runId).update() }
        val accounts =
            tx
                .execute {
                    jdbc
                        .sql("SELECT all_account_ids()")
                        .query(UUID::class.java)
                        .list()
                        .filterNotNull()
                }.orEmpty()
        var checked = 0
        val failed = mutableListOf<UUID>()
        accounts.forEach { account ->
            tx.executeWithoutResult {
                tenant.enterAccount(account)
                statements.allVersions().forEach { v ->
                    checked++
                    val same =
                        try {
                            Recalculation.resultHash(v.inputJson, v.ruleSetVersion, v.engineVersion) == v.resultHash
                        } catch (
                            @Suppress("TooGenericExceptionCaught") e: RuntimeException,
                        ) {
                            log.error("Version {} could not be recalculated: {}", v.id, e.javaClass.simpleName)
                            false
                        }
                    if (!same) failed += v.id
                }
            }
        }
        tx.executeWithoutResult {
            jdbc
                .sql(
                    "UPDATE reproducibility_run SET finished_at = now(), checked = :c, differences = :d, failed_versions = :f WHERE id = :id",
                ).param("id", runId)
                .param("c", checked)
                .param("d", failed.size)
                .param("f", failed.toTypedArray())
                .update()
        }
        if (failed.isNotEmpty()) log.error("Reproducibility check: {} of {} statement versions differ", failed.size, checked)
        return ReproducibilityResult(runId, checked, failed)
    }
}

@Component
class ReproducibilityJob(
    private val check: ReproducibilityCheck,
) : JobHandler<ReproducibilityJob.Payload> {
    class Payload

    override val type = TYPE
    override val payloadType = Payload::class.java

    override fun handle(
        payload: Payload,
        context: JobContext,
    ) {
        check.run()
    }

    companion object {
        const val TYPE = "statements.verify-reproducibility"
    }
}

@Component
@Profile(RuntimeInstance.PROFILE_WORKER)
internal class ReproducibilitySchedule(
    private val jobs: JobQueue,
    @param:Value("\${nela.reproducibility.enabled:true}") private val enabled: Boolean,
) {
    @Scheduled(cron = "\${nela.reproducibility.cron:0 0 4 * * *}", zone = "Europe/Berlin")
    fun nightly() {
        if (enabled) jobs.enqueue(ReproducibilityJob.TYPE, ReproducibilityJob.Payload(), maxAttempts = 2)
    }
}
