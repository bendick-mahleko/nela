package de.nela.platform.mail

// Adapted from ERIKA de/erika/platform/mail/Mail.kt (ADR 0002): keep behaviour in step when either side changes.

import de.nela.platform.jobs.JobContext
import de.nela.platform.jobs.JobHandler
import de.nela.platform.jobs.JobQueue
import de.nela.platform.storage.ObjectStorage
import jakarta.mail.internet.MimeMessage
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.core.io.ByteArrayResource
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.mail.javamail.MimeMessageHelper
import org.springframework.stereotype.Component

/** A file attached to a mail, read from the bucket when the mail is sent (Stage 7: statement PDFs). */
data class MailAttachment(
    val fileName: String,
    val contentType: String,
    val storageKey: String,
)

/**
 * A plain-text email, optionally with attachments from the bucket. The body never contains statement
 * amounts or receipt content; a statement travels only as the attached PDF.
 */
data class Mail(
    val to: String,
    val subject: String,
    val body: String,
    val attachments: List<MailAttachment> = emptyList(),
    /** Message-ID to set (without angle brackets), so a provider's delivery webhook can be matched. */
    val messageId: String? = null,
    val replyTo: String? = null,
)

@ConfigurationProperties("nela.mail")
data class MailProperties(
    val from: String = "NELA <no-reply@nela.local>",
    /** Public base URL of the web app, used in links (e.g. https://nela-app.de). */
    val webBaseUrl: String = "http://localhost:3100",
)

/**
 * Sends mail through the job queue: queued in the caller's transaction and sent by nela-worker with
 * retries, so a mail goes out if and only if the change that caused it commits.
 */
@Component
class Outbox(
    private val jobs: JobQueue,
) {
    fun send(mail: Mail) {
        jobs.enqueue(SendMailJobHandler.TYPE, mail, maxAttempts = 8)
    }
}

/** Port for delivery; SMTP in every environment (Mailpit locally, an EU provider in production). */
fun interface MailTransport {
    fun deliver(mail: Mail)
}

@Component
class SmtpMailTransport(
    private val sender: JavaMailSender,
    private val props: MailProperties,
    private val storage: ObjectStorage,
) : MailTransport {
    override fun deliver(mail: Mail) {
        if (mail.attachments.isNotEmpty() || mail.messageId != null || mail.replyTo != null) return deliverMime(mail)
        sender.send(
            SimpleMailMessage().apply {
                from = props.from
                setTo(mail.to)
                subject = mail.subject
                text = mail.body
            },
        )
    }

    /** NELA addition (not in ERIKA): attachments, a fixed Message-ID and Reply-To. */
    private fun deliverMime(mail: Mail) {
        val message =
            object : MimeMessage(sender.createMimeMessage().session) {
                override fun updateMessageID() {
                    if (mail.messageId != null) setHeader("Message-ID", "<${mail.messageId}>") else super.updateMessageID()
                }
            }
        MimeMessageHelper(message, mail.attachments.isNotEmpty(), "UTF-8").apply {
            setFrom(props.from)
            setTo(mail.to)
            mail.replyTo?.let { setReplyTo(it) }
            setSubject(mail.subject)
            setText(mail.body, false)
            mail.attachments.forEach { a ->
                val bytes = storage.get(a.storageKey) ?: error("Attachment missing in the bucket")
                addAttachment(a.fileName, ByteArrayResource(bytes), a.contentType)
            }
        }
        sender.send(message)
    }
}

/**
 * SMTP has no idempotency key, so a crash between "sent" and "job done" can send a mail twice; for
 * account notifications that is acceptable.
 */
@Component
class SendMailJobHandler(
    private val transport: MailTransport,
    @param:Value("\${nela.mail.enabled:true}") private val enabled: Boolean,
) : JobHandler<Mail> {
    private val log = LoggerFactory.getLogger(javaClass)
    override val type = TYPE
    override val payloadType = Mail::class.java

    override fun handle(
        payload: Mail,
        context: JobContext,
    ) {
        if (!enabled) {
            log.info("Mail sending disabled; dropping mail from job {}", context.jobId)
            return
        }
        transport.deliver(payload)
    }

    companion object {
        const val TYPE = "platform.send-mail"
    }
}
