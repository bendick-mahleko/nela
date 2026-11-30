package de.nela.platform.mail

// Adapted from ERIKA de/erika/platform/mail/Mail.kt (ADR 0002): keep behaviour in step when either side changes.

import de.nela.platform.jobs.JobContext
import de.nela.platform.jobs.JobHandler
import de.nela.platform.jobs.JobQueue
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.mail.SimpleMailMessage
import org.springframework.mail.javamail.JavaMailSender
import org.springframework.stereotype.Component

/** A plain-text email. Never contains statement amounts or receipt content. */
data class Mail(
    val to: String,
    val subject: String,
    val body: String,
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
) : MailTransport {
    override fun deliver(mail: Mail) {
        sender.send(
            SimpleMailMessage().apply {
                from = props.from
                setTo(mail.to)
                subject = mail.subject
                text = mail.body
            },
        )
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
