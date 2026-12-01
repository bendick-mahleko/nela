package de.nela.beta

import de.nela.periods.CalculationService
import de.nela.periods.CalculationView
import de.nela.platform.audit.AuditableEvent
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.util.UUID

/** Beta tools (Stage 11, ADR 0014): off outside the beta; nothing else depends on them. */
@ConfigurationProperties("nela.beta")
data class BetaProperties(
    val enabled: Boolean = false,
)

enum class ComparisonStatus { OPEN, MATCH, EXPLAINED }

data class ComparisonData(
    val originalTotal: BigDecimal?,
    val originalBalance: BigDecimal?,
    val explanation: String?,
)

data class StoredComparison(
    val tenancyId: UUID,
    val data: ComparisonData,
    val status: ComparisonStatus,
    val version: Int,
)

data class ComparisonLine(
    val tenancyId: UUID,
    val unitName: String,
    val tenantNames: List<String>,
    val nelaTotal: BigDecimal,
    val nelaBalance: BigDecimal,
    val stored: StoredComparison?,
    val status: ComparisonStatus,
) {
    val totalDifference: BigDecimal? get() = stored?.data?.originalTotal?.let { nelaTotal - it }
    val balanceDifference: BigDecimal? get() = stored?.data?.originalBalance?.let { nelaBalance - it }
}

/** Audited: a beta landlord recorded or explained a comparison, or sent feedback. */
data class BetaActivity(
    override val accountId: UUID,
    override val actorId: UUID,
    val kind: String,
) : AuditableEvent {
    override val action = "beta.$kind"
}

/**
 * Parallel run (Stage 11): each beta landlord types in the totals and balances of their original 2026
 * statement; every difference to NELA's figures must be fixed or explained in writing. The status is
 * recomputed whenever NELA's figures change, so a fix in the data closes the difference by itself.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class ComparisonService(
    private val props: BetaProperties,
    private val calculation: CalculationService,
    private val repository: BetaRepository,
    private val events: ApplicationEventPublisher,
) {
    fun list(periodId: UUID): List<ComparisonLine> {
        enabled(props)
        val view = CalculationView.api(calculation.calculate(periodId))
        val stored = repository.comparisons(periodId).associateBy { it.tenancyId }
        return view.statements.map { s ->
            val line =
                ComparisonLine(
                    s.tenancyId,
                    s.unitName,
                    s.tenantNames,
                    BigDecimal(s.totalCosts),
                    BigDecimal(s.balance.amount),
                    stored[s.tenancyId],
                    ComparisonStatus.OPEN,
                )
            val status = status(line)
            val current = line.stored
            if (current != null && current.status != status) repository.setStatus(periodId, s.tenancyId, status)
            line.copy(status = status)
        }
    }

    fun save(
        periodId: UUID,
        tenancyId: UUID,
        version: Int,
        data: ComparisonData,
    ): ComparisonLine {
        enabled(props)
        val lines = list(periodId)
        val line = lines.firstOrNull { it.tenancyId == tenancyId } ?: throw notFound("TENANCY")
        val clean =
            data.copy(
                explanation =
                    data.explanation
                        ?.trim()
                        ?.takeIf { it.isNotEmpty() }
                        ?.take(2000),
            )
        val status = status(line.copy(stored = StoredComparison(tenancyId, clean, ComparisonStatus.OPEN, version)))
        val principal = NelaPrincipal.current()
        val saved =
            if (version == 0) {
                repository.insert(principal.accountId, periodId, tenancyId, clean, status)
            } else {
                repository.update(periodId, tenancyId, version, clean, status)
            }
        if (!saved) throw Etags.conflict()
        events.publishEvent(BetaActivity(principal.accountId, principal.userId, "comparison-saved"))
        return list(periodId).first { it.tenancyId == tenancyId }
    }

    private fun status(line: ComparisonLine): ComparisonStatus {
        val stored = line.stored?.data ?: return ComparisonStatus.OPEN
        if (stored.originalTotal == null || stored.originalBalance == null) return ComparisonStatus.OPEN
        val matches = line.totalDifference!!.signum() == 0 && line.balanceDifference!!.signum() == 0
        return when {
            matches -> ComparisonStatus.MATCH
            !stored.explanation.isNullOrBlank() -> ComparisonStatus.EXPLAINED
            else -> ComparisonStatus.OPEN
        }
    }

    companion object {
        fun enabled(props: BetaProperties) {
            if (!props.enabled) throw NelaException("BETA_DISABLED", HttpStatus.NOT_FOUND, "Not found.")
        }
    }
}

data class FeedbackData(
    val topic: String,
    val message: String,
    val page: String?,
    val priceOpinion: BigDecimal?,
    val traceAppendixWanted: Boolean?,
)

/** Feedback during the beta, with the price test (willingness to pay) and the trace-appendix question. */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class FeedbackService(
    private val props: BetaProperties,
    private val repository: BetaRepository,
    private val events: ApplicationEventPublisher,
) {
    fun send(data: FeedbackData): UUID {
        ComparisonService.enabled(props)
        if (data.message.isBlank() && data.priceOpinion == null && data.traceAppendixWanted == null) {
            throw NelaException("FEEDBACK_EMPTY", HttpStatus.BAD_REQUEST, "Please write something or answer a question.")
        }
        val principal = NelaPrincipal.current()
        val id = UUID.randomUUID()
        repository.insertFeedback(id, principal.accountId, principal.userId, data.copy(message = data.message.trim()))
        events.publishEvent(BetaActivity(principal.accountId, principal.userId, "feedback-sent"))
        return id
    }
}

@Repository
class BetaRepository(
    private val jdbc: JdbcClient,
) {
    fun comparisons(periodId: UUID): List<StoredComparison> =
        jdbc
            .sql("SELECT * FROM beta_comparison WHERE period_id = :p")
            .param("p", periodId)
            .query { rs, _ ->
                StoredComparison(
                    rs.getObject("tenancy_id", UUID::class.java),
                    ComparisonData(rs.getBigDecimal("original_total"), rs.getBigDecimal("original_balance"), rs.getString("explanation")),
                    ComparisonStatus.valueOf(rs.getString("status")),
                    rs.getInt("version"),
                )
            }.list()

    fun insert(
        accountId: UUID,
        periodId: UUID,
        tenancyId: UUID,
        d: ComparisonData,
        status: ComparisonStatus,
    ): Boolean =
        jdbc
            .sql(
                """
                INSERT INTO beta_comparison (account_id, period_id, tenancy_id, original_total, original_balance, explanation, status)
                VALUES (:a, :p, :t, :total, :balance, :explanation, :status) ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).param("a", accountId)
            .param("p", periodId)
            .param("t", tenancyId)
            .param("total", d.originalTotal)
            .param("balance", d.originalBalance)
            .param("explanation", d.explanation)
            .param("status", status.name)
            .update() == 1

    fun update(
        periodId: UUID,
        tenancyId: UUID,
        version: Int,
        d: ComparisonData,
        status: ComparisonStatus,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE beta_comparison SET original_total = :total, original_balance = :balance, explanation = :explanation,
                       status = :status, version = version + 1, updated_at = now()
                 WHERE period_id = :p AND tenancy_id = :t AND version = :v
                """.trimIndent(),
            ).param("p", periodId)
            .param("t", tenancyId)
            .param("v", version)
            .param("total", d.originalTotal)
            .param("balance", d.originalBalance)
            .param("explanation", d.explanation)
            .param("status", status.name)
            .update() == 1

    fun setStatus(
        periodId: UUID,
        tenancyId: UUID,
        status: ComparisonStatus,
    ) {
        jdbc
            .sql("UPDATE beta_comparison SET status = :s WHERE period_id = :p AND tenancy_id = :t")
            .param("p", periodId)
            .param("t", tenancyId)
            .param("s", status.name)
            .update()
    }

    fun insertFeedback(
        id: UUID,
        accountId: UUID,
        userId: UUID,
        d: FeedbackData,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO beta_feedback (id, account_id, user_id, topic, message, page, price_opinion, trace_appendix_wanted)
                VALUES (:id, :a, :u, :topic, :message, :page, :price, :trace)
                """.trimIndent(),
            ).param("id", id)
            .param("a", accountId)
            .param("u", userId)
            .param("topic", d.topic)
            .param("message", d.message)
            .param("page", d.page)
            .param("price", d.priceOpinion)
            .param("trace", d.traceAppendixWanted)
            .update()
    }
}
