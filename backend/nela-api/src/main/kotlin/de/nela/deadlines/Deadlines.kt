package de.nela.deadlines

import de.nela.identity.AccountOwners
import de.nela.periods.PeriodCreated
import de.nela.periods.PeriodRepository
import de.nela.platform.audit.AuditableEvent
import de.nela.platform.jobs.JobContext
import de.nela.platform.jobs.JobHandler
import de.nela.platform.jobs.JobQueue
import de.nela.platform.mail.Mail
import de.nela.platform.mail.MailProperties
import de.nela.platform.mail.Outbox
import de.nela.platform.runtime.RuntimeInstance
import de.nela.statements.StatementDelivered
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.MessageSource
import org.springframework.context.annotation.Profile
import org.springframework.context.event.EventListener
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/** Design §3: a reminder about the 12-month deadline went out (AC-01; audited). */
data class DeadlineApproaching(
    override val accountId: UUID,
    val periodId: UUID,
    val kind: String,
    val due: LocalDate,
) : AuditableEvent {
    override val actorId: UUID? = null
    override val action = "deadlines.reminder.sent"
    override val details get() = mapOf("period" to periodId.toString(), "kind" to kind, "due" to due.toString())
}

/** Keeps one deadline row per period: created with the period, closed by the first delivery. */
@Component
class DeadlineListener(
    private val repository: DeadlineRepository,
) {
    @EventListener
    fun on(event: PeriodCreated) = repository.insert(event.periodId, event.accountId, event.statementDue)

    @EventListener
    fun on(event: StatementDelivered) = repository.markDelivered(event.periodId)
}

/**
 * AC-01: reminders 3 months, 1 month and 2 weeks before the statement is due, to the account's
 * owners, until the statement is delivered. [run] takes the day explicitly, so tests drive it with any
 * date; the worker calls it every morning. Only the latest due reminder is sent, never one late.
 */
@Component
class DeadlineReminders(
    private val jdbc: JdbcClient,
    private val jobs: JobQueue,
    transactionManager: PlatformTransactionManager,
) {
    private val tx = TransactionTemplate(transactionManager)

    fun run(day: LocalDate): Int =
        tx.execute {
            val due =
                jdbc
                    .sql("SELECT account_id, period_id, kind FROM deadline_reminders_due(:day)")
                    .param("day", day)
                    .query { rs, _ -> Triple(rs.getObject(1, UUID::class.java), rs.getObject(2, UUID::class.java), rs.getString(3)) }
                    .list()
            due.forEach { (account, period, kind) ->
                jobs.enqueue(RemindJob.TYPE, RemindJob.Payload(period, kind), accountId = account, maxAttempts = 8)
            }
            due.size
        } ?: 0
}

@Component
@Profile(RuntimeInstance.PROFILE_WORKER)
internal class DeadlineSchedule(
    private val reminders: DeadlineReminders,
    private val clock: Clock,
) {
    @Scheduled(cron = "\${nela.deadlines.reminder-cron:0 0 7 * * *}", zone = "Europe/Berlin")
    fun daily() {
        reminders.run(LocalDate.now(clock.withZone(ZoneId.of("Europe/Berlin"))))
    }
}

/** Sends one reminder to the owners. Idempotent: the reminder row is written once per period and kind. */
@Component
class RemindJob(
    private val repository: DeadlineRepository,
    private val periods: PeriodRepository,
    private val owners: AccountOwners,
    private val outbox: Outbox,
    private val messages: MessageSource,
    private val mail: MailProperties,
    private val events: ApplicationEventPublisher,
) : JobHandler<RemindJob.Payload> {
    data class Payload(
        val periodId: UUID,
        val kind: String,
    )

    override val type = TYPE
    override val payloadType = Payload::class.java

    override fun handle(
        payload: Payload,
        context: JobContext,
    ) {
        val accountId = context.accountId ?: return
        val deadline = repository.find(payload.periodId) ?: return
        if (deadline.delivered) return
        if (!repository.recordReminder(payload.periodId, accountId, payload.kind)) return
        val period = periods.find(payload.periodId) ?: return
        val german = Locale.GERMANY
        val format = DateTimeFormatter.ofPattern("dd.MM.yyyy")
        owners.ownersOf(accountId).forEach { owner ->
            outbox.send(
                Mail(
                    to = owner.email,
                    subject = messages.getMessage("mail.deadline.subject.${payload.kind}", null, german),
                    body =
                        messages.getMessage(
                            "mail.deadline.body",
                            arrayOf(
                                owner.name,
                                format.format(period.range.start),
                                format.format(period.range.endInclusive),
                                format.format(deadline.due),
                                "${mail.webBaseUrl}/abrechnung/versand",
                            ),
                            german,
                        ),
                ),
            )
        }
        events.publishEvent(DeadlineApproaching(accountId, payload.periodId, payload.kind, deadline.due))
    }

    companion object {
        const val TYPE = "deadlines.remind"
    }
}

data class DeadlineRow(
    val periodId: UUID,
    val due: LocalDate,
    val delivered: Boolean,
)

@Repository
class DeadlineRepository(
    private val jdbc: JdbcClient,
) {
    fun insert(
        periodId: UUID,
        accountId: UUID,
        due: LocalDate,
    ) {
        jdbc
            .sql("INSERT INTO deadline (period_id, account_id, due) VALUES (:p, :a, :d) ON CONFLICT DO NOTHING")
            .param("p", periodId)
            .param("a", accountId)
            .param("d", due)
            .update()
    }

    fun markDelivered(periodId: UUID) {
        jdbc.sql("UPDATE deadline SET delivered_at = now() WHERE period_id = :p AND delivered_at IS NULL").param("p", periodId).update()
    }

    fun find(periodId: UUID): DeadlineRow? =
        jdbc
            .sql("SELECT period_id, due, delivered_at FROM deadline WHERE period_id = :p")
            .param("p", periodId)
            .query {
                rs,
                _,
                ->
                DeadlineRow(rs.getObject(1, UUID::class.java), rs.getObject(2, LocalDate::class.java), rs.getObject(3) != null)
            }.optional()
            .orElse(null)

    /** False if this reminder was already sent. */
    fun recordReminder(
        periodId: UUID,
        accountId: UUID,
        kind: String,
    ): Boolean =
        jdbc
            .sql("INSERT INTO deadline_reminder (period_id, account_id, kind) VALUES (:p, :a, :k) ON CONFLICT DO NOTHING")
            .param("p", periodId)
            .param("a", accountId)
            .param("k", kind)
            .update() == 1
}
