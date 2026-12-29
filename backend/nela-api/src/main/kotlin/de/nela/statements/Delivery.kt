package de.nela.statements

import de.nela.periods.PeriodFinalisation
import de.nela.periods.PeriodState
import de.nela.platform.audit.AuditableEvent
import de.nela.platform.jobs.JobContext
import de.nela.platform.jobs.JobHandler
import de.nela.platform.jobs.JobQueue
import de.nela.platform.mail.Mail
import de.nela.platform.mail.MailAttachment
import de.nela.platform.mail.MailTransport
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.tenancy.TenantContext
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.time.Clock
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.HexFormat
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private val BERLIN: ZoneId = ZoneId.of("Europe/Berlin")

/** OD-04: a statement was sent by email or its delivery by post or hand was recorded (audited). */
data class StatementDelivered(
    override val accountId: UUID,
    override val actorId: UUID,
    val tenantStatementId: UUID,
    val channel: DeliveryChannel,
    val periodId: UUID,
) : AuditableEvent {
    override val action = "statements.delivery.${channel.name.lowercase()}"
    override val details get() = mapOf("tenantStatement" to tenantStatementId.toString())
}

/**
 * Delivery per tenant (OD-04): by email with the PDF attached (queued now, sent by the worker), or
 * recorded with the day it was posted or handed over. Each step is an event; nothing is overwritten.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class DeliveryService(
    private val repository: StatementRepository,
    private val periods: PeriodFinalisation,
    private val jobs: JobQueue,
    private val events: ApplicationEventPublisher,
    private val clock: Clock,
    @param:Value("\${nela.statements.mails-per-day:100}") private val mailsPerDay: Int,
) {
    fun deliver(
        versionId: UUID,
        tenantStatementId: UUID,
        channel: DeliveryChannel,
        deliveredOn: LocalDate?,
    ): DeliveryRow {
        val version = repository.find(versionId) ?: throw notFound("STATEMENT")
        val tenant = repository.tenants(versionId).firstOrNull { it.id == tenantStatementId } ?: throw notFound("TENANT_STATEMENT")
        if (repository.latest(version.periodId)?.id != version.id || periods.state(version.periodId) == PeriodState.DRAFT) {
            throw NelaException(
                "STATEMENT_SUPERSEDED",
                HttpStatus.CONFLICT,
                "A correction of this statement is in progress or finished; send the newest version.",
            )
        }
        val principal = NelaPrincipal.current()
        val today = LocalDate.now(clock.withZone(BERLIN))
        when (channel) {
            DeliveryChannel.EMAIL -> {
                if (tenant.email.isNullOrBlank()) {
                    throw NelaException("TENANT_EMAIL_MISSING", HttpStatus.CONFLICT, "There is no email address for this tenant.")
                }
                if (repository.documents(versionId).none { it.kind == DocumentKind.TENANT && it.tenantStatementId == tenant.id }) {
                    throw NelaException(
                        "DOCUMENTS_NOT_READY",
                        HttpStatus.CONFLICT,
                        "The PDF is still being prepared; try again in a moment.",
                    )
                }
                // Mails go out from NELA's domain with free text in them: a daily cap per account keeps an
                // abused account from becoming a spam or phishing relay.
                if (repository.emailsQueuedOn(today) >= mailsPerDay) {
                    throw NelaException(
                        "MAIL_LIMIT_REACHED",
                        HttpStatus.TOO_MANY_REQUESTS,
                        "Today's limit of emails for this account is reached. Please send the rest tomorrow or by post.",
                    )
                }
                repository.insertDelivery(principal.accountId, tenant.id, channel, DeliveryStatus.QUEUED, today, null, principal.userId)
                jobs.enqueue(
                    SendStatementMailJob.TYPE,
                    SendStatementMailJob.Payload(tenant.id),
                    accountId = principal.accountId,
                    maxAttempts = 8,
                )
            }

            DeliveryChannel.POST, DeliveryChannel.HAND -> {
                val day =
                    deliveredOn
                        ?: throw NelaException("DELIVERY_DATE_REQUIRED", HttpStatus.BAD_REQUEST, "Please enter the day of delivery.")
                if (day.isAfter(today) || day.isBefore(version.finalisedAt.atZoneSameInstant(BERLIN).toLocalDate())) {
                    throw NelaException("DELIVERY_DATE_INVALID", HttpStatus.BAD_REQUEST, "The day must lie between finalising and today.")
                }
                repository.insertDelivery(principal.accountId, tenant.id, channel, DeliveryStatus.HANDED_OVER, day, null, principal.userId)
            }
        }
        periods.markSent(version.periodId)
        events.publishEvent(StatementDelivered(principal.accountId, principal.userId, tenant.id, channel, version.periodId))
        return repository.latestDeliveries(versionId).getValue(tenant.id)
    }
}

/**
 * Sends one tenant's statement by email with the PDF attached and records it as SENT with the
 * Message-ID, so the provider's webhook can report delivery or a bounce. Skips if already sent.
 */
@Component
class SendStatementMailJob(
    private val repository: StatementRepository,
    private val transport: MailTransport,
    private val clock: Clock,
    @param:Value("\${nela.mail.enabled:true}") private val enabled: Boolean,
) : JobHandler<SendStatementMailJob.Payload> {
    data class Payload(
        val tenantStatementId: UUID,
    )

    override val type = TYPE
    override val payloadType = Payload::class.java

    override fun handle(
        payload: Payload,
        context: JobContext,
    ) {
        val tenant = repository.tenant(payload.tenantStatementId) ?: return
        val last = repository.deliveriesOf(tenant.id).lastOrNull() ?: return
        if (last.channel != DeliveryChannel.EMAIL || last.status != DeliveryStatus.QUEUED) return
        val version = repository.find(tenant.versionId) ?: return
        val document =
            repository.documents(version.id).firstOrNull { it.kind == DocumentKind.TENANT && it.tenantStatementId == tenant.id }
                ?: error("PDF missing")
        val email = tenant.email ?: return
        val template = LetterTemplates.byVersion(version.templateVersion)
        val period =
            de.nela.periods.PeriodInputJson
                .read(version.inputJson)
                .period
        val from = StatementPdf.date(period.start)
        val to = StatementPdf.date(period.endInclusive)
        val messageId = "${UUID.randomUUID()}@nela"
        if (enabled) {
            transport.deliver(
                Mail(
                    to = email,
                    subject = template.text("mail.subject", "from" to from, "to" to to),
                    body =
                        template.text(
                            "mail.body",
                            "names" to tenant.tenantNames.joinToString(", "),
                            "unit" to tenant.unitName,
                            "from" to from,
                            "to" to to,
                            "sender" to version.sender.name,
                        ),
                    attachments = listOf(MailAttachment(document.fileName, "application/pdf", document.storageKey)),
                    messageId = messageId,
                    replyTo = version.sender.email,
                ),
            )
        }
        repository.insertDelivery(
            version.accountId,
            tenant.id,
            DeliveryChannel.EMAIL,
            DeliveryStatus.SENT,
            LocalDate.now(clock.withZone(BERLIN)),
            messageId,
            null,
        )
    }

    companion object {
        const val TYPE = "statements.send-mail"
    }
}

/**
 * The mail provider reports delivery or a bounce by Message-ID. The request carries no session; it is
 * authenticated by an HMAC over the body with the shared secret. The account is found through the
 * SECURITY DEFINER lookup, then the event is written under that account's RLS.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class MailWebhookService(
    private val jdbc: JdbcClient,
    private val repository: StatementRepository,
    private val tenant: TenantContext,
    transactionManager: PlatformTransactionManager,
    @param:Value("\${nela.mail.webhook-secret:}") private val secret: String,
    private val clock: java.time.Clock,
) {
    private val tx = TransactionTemplate(transactionManager)

    fun receive(
        body: ByteArray,
        signature: String?,
        messageId: String,
        delivered: Boolean,
        occurredAt: OffsetDateTime,
    ) {
        if (secret.isBlank()) throw NelaException("MAIL_WEBHOOK_DISABLED", HttpStatus.NOT_FOUND, "Not found.")
        if (!valid(body, signature)) throw NelaException("SIGNATURE_INVALID", HttpStatus.UNAUTHORIZED, "Invalid signature.")
        val id = messageId.trim().removePrefix("<").removeSuffix(">")
        tx.executeWithoutResult {
            val match =
                jdbc
                    .sql("SELECT account_id, tenant_statement_id FROM delivery_account_by_message(:id)")
                    .param("id", id)
                    .query {
                        rs,
                        _,
                        ->
                        rs.getObject("account_id", UUID::class.java) to rs.getObject("tenant_statement_id", UUID::class.java)
                    }.optional()
                    .orElse(null) ?: return@executeWithoutResult
            tenant.enterAccount(match.first)
            val status = if (delivered) DeliveryStatus.DELIVERED else DeliveryStatus.BOUNCED
            if (repository.deliveriesOf(match.second).any { it.messageId == id && it.status == status }) return@executeWithoutResult
            repository.insertDelivery(
                match.first,
                match.second,
                DeliveryChannel.EMAIL,
                status,
                occurredAt.atZoneSameInstant(BERLIN).toLocalDate(),
                id,
                null,
            )
        }
    }

    /**
     * `t=<unix time>,sha256=<hex HMAC-SHA256 of "t." + body>`, as Stripe signs: the time is signed with the
     * body, so a captured request can't be replayed after [TOLERANCE].
     */
    private fun valid(
        body: ByteArray,
        signature: String?,
    ): Boolean {
        val parts =
            signature
                ?.split(',')
                ?.mapNotNull { it.split('=', limit = 2).takeIf { p -> p.size == 2 } }
                ?.associate { it[0].trim() to it[1].trim() } ?: return false
        val time = parts["t"]?.toLongOrNull() ?: return false
        if (java.time.Duration
                .between(java.time.Instant.ofEpochSecond(time), clock.instant())
                .abs() > TOLERANCE
        ) {
            return false
        }
        val given = parts["sha256"]?.lowercase() ?: return false
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(secret.toByteArray(), "HmacSHA256")) }
        val expected = HexFormat.of().formatHex(mac.doFinal("$time.".toByteArray() + body))
        return MessageDigest.isEqual(expected.toByteArray(), given.toByteArray())
    }

    private companion object {
        val TOLERANCE: java.time.Duration = java.time.Duration.ofMinutes(5)
    }
}
