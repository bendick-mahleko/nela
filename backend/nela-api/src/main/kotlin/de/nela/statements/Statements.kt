package de.nela.statements

import de.nela.calc.NelaCalc
import de.nela.contract.model.Calculation
import de.nela.periods.CalculationService
import de.nela.periods.PeriodFinalisation
import de.nela.periods.PeriodRow
import de.nela.periods.PostalAddress
import de.nela.platform.audit.AuditableEvent
import de.nela.platform.jobs.JobQueue
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.storage.ObjectStorage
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
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

enum class DocumentKind { TENANT, LANDLORD_SUMMARY, LANDLORD_CSV, PRINT_BUNDLE }

enum class DeliveryChannel { EMAIL, POST, HAND }

enum class DeliveryStatus { QUEUED, SENT, DELIVERED, BOUNCED, HANDED_OVER }

/** A frozen statement version (design decision N5). Nothing in it changes after finalising. */
data class VersionRow(
    val id: UUID,
    val accountId: UUID,
    val periodId: UUID,
    val number: Int,
    val corrects: UUID?,
    val inputJson: String,
    val inputHash: String,
    val viewJson: String,
    val resultHash: String,
    val contentHash: String,
    val engineVersion: String,
    val ruleSetVersion: String,
    val templateVersion: String,
    val sender: Sender,
    val property: PostalAddress,
    val traceAppendix: Boolean,
    val finalisedAt: OffsetDateTime,
) {
    val correction: Boolean get() = corrects != null
}

data class TenantRow(
    val id: UUID,
    val versionId: UUID,
    val tenancyId: UUID,
    val position: Int,
    val unitName: String,
    val tenantNames: List<String>,
    val address: String?,
    val email: String?,
    val balance: BigDecimal,
)

data class DocumentRow(
    val id: UUID,
    val versionId: UUID,
    val tenantStatementId: UUID?,
    val kind: DocumentKind,
    val fileName: String,
    val mediaType: String,
    val storageKey: String,
    val sha256: String,
    val size: Long,
)

data class DeliveryRow(
    val tenantStatementId: UUID,
    val channel: DeliveryChannel,
    val status: DeliveryStatus,
    val occurredOn: LocalDate,
    val messageId: String?,
)

data class VersionDetails(
    val version: VersionRow,
    val tenants: List<TenantRow>,
    val documents: List<DocumentRow>,
    /** The latest delivery event per tenant statement. */
    val deliveries: Map<UUID, DeliveryRow>,
) {
    /** One PDF per tenant, the landlord summary, its CSV and the print bundle. */
    val documentsReady: Boolean get() = documents.size >= tenants.size + 3
}

/** Design §3: published when a statement version is frozen; deadlines (Stage 8) listens. */
data class StatementFinalised(
    override val accountId: UUID,
    override val actorId: UUID,
    val periodId: UUID,
    val versionId: UUID,
    val number: Int,
) : AuditableEvent {
    override val action = "statements.version.finalised"
    override val details get() = mapOf("period" to periodId.toString(), "version" to versionId.toString(), "number" to number.toString())
}

data class PeriodReopened(
    override val accountId: UUID,
    override val actorId: UUID,
    val periodId: UUID,
) : AuditableEvent {
    override val action = "statements.period.reopened"
    override val details get() = mapOf("period" to periodId.toString())
}

/**
 * Finalising (UC-08): recalculate, refuse on blockers, and freeze input, result, versions and the
 * sender in one transaction; the worker renders the PDFs. A correction reopens the period and the
 * next finalising creates version n+1, labelled "korrigierte Abrechnung" (NF-06).
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class StatementsService(
    private val periods: PeriodFinalisation,
    private val settings: StatementSettingsService,
    private val repository: StatementRepository,
    private val storage: ObjectStorage,
    private val jobs: JobQueue,
    private val json: JsonMapper,
    private val events: ApplicationEventPublisher,
    private val clock: Clock,
    private val licences: de.nela.billing.Licences,
) {
    fun finalise(periodId: UUID): UUID {
        // AC-02: calculating is free; finalising (and with it the final PDFs) needs a licence.
        licences.requireLicence()
        val sender = settings.get()
        if (!sender.sender.complete) {
            throw NelaException("SENDER_MISSING", HttpStatus.CONFLICT, "Please enter your name and address for the letters first.")
        }
        val data = periods.prepare(periodId)
        if (data.view.hasBlockers) {
            throw NelaException("PERIOD_HAS_BLOCKERS", HttpStatus.CONFLICT, "Fix the open points before finalising.")
        }
        val principal = NelaPrincipal.current()
        val previous = repository.latest(periodId)
        val viewJson = json.writeValueAsString(data.view)
        val version =
            VersionRow(
                id = UUID.randomUUID(),
                accountId = principal.accountId,
                periodId = periodId,
                number = (previous?.number ?: 0) + 1,
                corrects = previous?.id,
                inputJson = data.inputJson,
                inputHash = data.draft.inputHash,
                viewJson = viewJson,
                resultHash = CalculationService.sha256(data.draft.result.toString()),
                contentHash = CalculationService.sha256(data.inputJson + "\n" + viewJson),
                engineVersion = NelaCalc.ENGINE_VERSION,
                ruleSetVersion = data.draft.result.ruleSetVersion,
                templateVersion = LetterTemplates.CURRENT.version,
                sender = sender.sender,
                property = data.property,
                traceAppendix = sender.traceAppendix,
                finalisedAt = OffsetDateTime.now(clock).withNano(0),
            )
        repository.insertVersion(version, principal.userId, json)
        data.view.statements.forEachIndexed { position, s ->
            val recipient = data.recipients.firstOrNull { it.tenancyId == s.tenancyId }
            repository.insertTenant(
                TenantRow(
                    id = UUID.randomUUID(),
                    versionId = version.id,
                    tenancyId = s.tenancyId,
                    position = position,
                    unitName = s.unitName,
                    tenantNames = s.tenantNames,
                    address = recipient?.address,
                    email = recipient?.email,
                    balance = BigDecimal(s.balance.amount),
                ),
                principal.accountId,
            )
        }
        periods.markFinal(periodId)
        jobs.enqueue(RenderStatementJob.TYPE, RenderStatementJob.Payload(version.id), accountId = principal.accountId, maxAttempts = 5)
        events.publishEvent(StatementFinalised(principal.accountId, principal.userId, periodId, version.id, version.number))
        return version.id
    }

    fun reopen(periodId: UUID): PeriodRow {
        val period = periods.reopen(periodId)
        val principal = NelaPrincipal.current()
        events.publishEvent(PeriodReopened(principal.accountId, principal.userId, periodId))
        return period
    }

    fun list(periodId: UUID): List<VersionDetails> = repository.forPeriod(periodId).map(::details)

    fun get(versionId: UUID): VersionDetails = details(repository.find(versionId) ?: throw notFound("STATEMENT"))

    fun view(version: VersionRow): Calculation = json.readValue(version.viewJson, Calculation::class.java)

    fun downloadUrl(
        versionId: UUID,
        documentId: UUID,
    ): String {
        val document = repository.documents(versionId).firstOrNull { it.id == documentId } ?: throw notFound("DOCUMENT")
        return storage.presignDownload(document.storageKey, document.fileName, document.mediaType, Duration.ofMinutes(5))
    }

    private fun details(version: VersionRow) =
        VersionDetails(version, repository.tenants(version.id), repository.documents(version.id), repository.latestDeliveries(version.id))
}

@Repository
class StatementRepository(
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
) {
    fun insertVersion(
        v: VersionRow,
        userId: UUID,
        mapper: JsonMapper,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO statement_version (id, account_id, period_id, number, corrects, input_snapshot, input_hash, result_view,
                    result_hash, content_hash, engine_version, rule_set_version, template_version, sender, property_address,
                    trace_appendix, finalised_by, finalised_at)
                VALUES (:id, :account, :period, :number, :corrects, CAST(:input AS json), :inputHash, CAST(:view AS json),
                    :resultHash, :contentHash, :engine, :rules, :template, CAST(:sender AS jsonb), CAST(:property AS jsonb),
                    :trace, :by, :at)
                """.trimIndent(),
            ).param("id", v.id)
            .param("account", v.accountId)
            .param("period", v.periodId)
            .param("number", v.number)
            .param("corrects", v.corrects)
            .param("input", v.inputJson)
            .param("inputHash", v.inputHash)
            .param("view", v.viewJson)
            .param("resultHash", v.resultHash)
            .param("contentHash", v.contentHash)
            .param("engine", v.engineVersion)
            .param("rules", v.ruleSetVersion)
            .param("template", v.templateVersion)
            .param("sender", mapper.writeValueAsString(v.sender))
            .param("property", mapper.writeValueAsString(v.property))
            .param("trace", v.traceAppendix)
            .param("by", userId)
            .param("at", v.finalisedAt)
            .update()
    }

    fun insertTenant(
        t: TenantRow,
        accountId: UUID,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO tenant_statement (id, account_id, version_id, tenancy_id, position, unit_name, tenant_names, address, email, balance)
                VALUES (:id, :account, :version, :tenancy, :position, :unit, :names, :address, :email, :balance)
                """.trimIndent(),
            ).param("id", t.id)
            .param("account", accountId)
            .param("version", t.versionId)
            .param("tenancy", t.tenancyId)
            .param("position", t.position)
            .param("unit", t.unitName)
            .param("names", t.tenantNames.toTypedArray())
            .param("address", t.address)
            .param("email", t.email)
            .param("balance", t.balance)
            .update()
    }

    /** Inserts a document once; a retried render job finds it already there. */
    fun insertDocument(
        d: DocumentRow,
        accountId: UUID,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO statement_document (id, account_id, version_id, tenant_statement_id, kind, file_name, media_type, storage_key, sha256, size)
                VALUES (:id, :account, :version, :tenant, :kind, :name, :media, :key, :sha, :size)
                ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).param("id", d.id)
            .param("account", accountId)
            .param("version", d.versionId)
            .param("tenant", d.tenantStatementId)
            .param("kind", d.kind.name)
            .param("name", d.fileName)
            .param("media", d.mediaType)
            .param("key", d.storageKey)
            .param("sha", d.sha256)
            .param("size", d.size)
            .update()
    }

    fun insertDelivery(
        accountId: UUID,
        tenantStatementId: UUID,
        channel: DeliveryChannel,
        status: DeliveryStatus,
        occurredOn: LocalDate,
        messageId: String?,
        userId: UUID?,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO delivery_event (id, account_id, tenant_statement_id, channel, status, occurred_on, message_id, created_by)
                VALUES (:id, :account, :tenant, :channel, :status, :on, :message, :by)
                """.trimIndent(),
            ).param("id", UUID.randomUUID())
            .param("account", accountId)
            .param("tenant", tenantStatementId)
            .param("channel", channel.name)
            .param("status", status.name)
            .param("on", occurredOn)
            .param("message", messageId)
            .param("by", userId)
            .update()
    }

    fun latest(periodId: UUID): VersionRow? = forPeriod(periodId).firstOrNull()

    /** Every version of the current account (RLS), for the reproducibility check. */
    fun allVersions(): List<VersionRow> =
        jdbc
            .sql("SELECT * FROM statement_version ORDER BY finalised_at, id")
            .query { rs, _ -> version(rs) }
            .list()

    fun forPeriod(periodId: UUID): List<VersionRow> =
        jdbc
            .sql("SELECT * FROM statement_version WHERE period_id = :p ORDER BY number DESC")
            .param("p", periodId)
            .query { rs, _ -> version(rs) }
            .list()

    fun find(id: UUID): VersionRow? =
        jdbc
            .sql("SELECT * FROM statement_version WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> version(rs) }
            .optional()
            .orElse(null)

    fun tenants(versionId: UUID): List<TenantRow> =
        jdbc
            .sql("SELECT * FROM tenant_statement WHERE version_id = :v ORDER BY position")
            .param("v", versionId)
            .query { rs, _ ->
                @Suppress("UNCHECKED_CAST")
                val names = (rs.getArray("tenant_names").array as Array<String>).toList()
                TenantRow(
                    rs.getObject("id", UUID::class.java),
                    rs.getObject("version_id", UUID::class.java),
                    rs.getObject("tenancy_id", UUID::class.java),
                    rs.getInt("position"),
                    rs.getString("unit_name"),
                    names,
                    rs.getString("address"),
                    rs.getString("email"),
                    rs.getBigDecimal("balance"),
                )
            }.list()

    fun tenant(id: UUID): TenantRow? =
        jdbc
            .sql(
                "SELECT version_id FROM tenant_statement WHERE id = :id",
            ).param("id", id)
            .query(UUID::class.java)
            .optional()
            .orElse(null)
            ?.let { v ->
                tenants(v).firstOrNull {
                    it.id ==
                        id
                }
            }

    fun documents(versionId: UUID): List<DocumentRow> =
        jdbc
            .sql("SELECT * FROM statement_document WHERE version_id = :v ORDER BY kind, file_name")
            .param("v", versionId)
            .query { rs, _ ->
                DocumentRow(
                    rs.getObject("id", UUID::class.java),
                    rs.getObject("version_id", UUID::class.java),
                    rs.getObject("tenant_statement_id", UUID::class.java),
                    DocumentKind.valueOf(rs.getString("kind")),
                    rs.getString("file_name"),
                    rs.getString("media_type"),
                    rs.getString("storage_key"),
                    rs.getString("sha256"),
                    rs.getLong("size"),
                )
            }.list()

    fun latestDeliveries(versionId: UUID): Map<UUID, DeliveryRow> =
        jdbc
            .sql(
                """
                SELECT DISTINCT ON (d.tenant_statement_id) d.* FROM delivery_event d
                  JOIN tenant_statement t ON t.id = d.tenant_statement_id
                 WHERE t.version_id = :v
                 ORDER BY d.tenant_statement_id, d.created_at DESC, d.id
                """.trimIndent(),
            ).param("v", versionId)
            .query { rs, _ -> delivery(rs) }
            .list()
            .associateBy { it.tenantStatementId }

    /** Emails the account queued on [day] (the daily sending cap). */
    fun emailsQueuedOn(day: java.time.LocalDate): Int =
        jdbc
            .sql("SELECT count(*) FROM delivery_event WHERE channel = 'EMAIL' AND status = 'QUEUED' AND occurred_on = :day")
            .param("day", day)
            .query(Int::class.java)
            .single()

    fun deliveriesOf(tenantStatementId: UUID): List<DeliveryRow> =
        jdbc
            .sql("SELECT * FROM delivery_event WHERE tenant_statement_id = :t ORDER BY created_at, id")
            .param("t", tenantStatementId)
            .query { rs, _ -> delivery(rs) }
            .list()

    private fun delivery(rs: ResultSet) =
        DeliveryRow(
            rs.getObject("tenant_statement_id", UUID::class.java),
            DeliveryChannel.valueOf(rs.getString("channel")),
            DeliveryStatus.valueOf(rs.getString("status")),
            rs.getObject("occurred_on", LocalDate::class.java),
            rs.getString("message_id"),
        )

    private fun version(rs: ResultSet) =
        VersionRow(
            id = rs.getObject("id", UUID::class.java),
            accountId = rs.getObject("account_id", UUID::class.java),
            periodId = rs.getObject("period_id", UUID::class.java),
            number = rs.getInt("number"),
            corrects = rs.getObject("corrects", UUID::class.java),
            inputJson = rs.getString("input_snapshot"),
            inputHash = rs.getString("input_hash"),
            viewJson = rs.getString("result_view"),
            resultHash = rs.getString("result_hash"),
            contentHash = rs.getString("content_hash"),
            engineVersion = rs.getString("engine_version"),
            ruleSetVersion = rs.getString("rule_set_version"),
            templateVersion = rs.getString("template_version"),
            sender = json.readValue(rs.getString("sender"), Sender::class.java),
            property = json.readValue(rs.getString("property_address"), PostalAddress::class.java),
            traceAppendix = rs.getBoolean("trace_appendix"),
            finalisedAt = rs.getObject("finalised_at", OffsetDateTime::class.java).withOffsetSameInstant(ZoneOffset.UTC),
        )
}
