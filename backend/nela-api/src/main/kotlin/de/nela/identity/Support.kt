package de.nela.identity

import de.nela.platform.audit.AuditableEvent
import de.nela.platform.mail.Mail
import de.nela.platform.mail.Outbox
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.NelaException
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import java.util.UUID

/** A support request was sent (audited; the text is in the support mailbox, not in the audit log). */
data class SupportRequested(
    override val accountId: UUID,
    override val actorId: UUID,
    val topic: String,
) : AuditableEvent {
    override val action = "identity.support.requested"
    override val details get() = mapOf("topic" to topic)
}

/**
 * Stage 12: questions and problems go to NELA's support mailbox (Reply-To the landlord) and are
 * counted for the season figures. The landlord's text may name tenants; it is mailed to support only,
 * never logged.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
internal class SupportService(
    private val jdbc: JdbcClient,
    private val users: UserRepository,
    private val accounts: AccountRepository,
    private val outbox: Outbox,
    private val events: ApplicationEventPublisher,
    @param:Value("\${nela.support.email:support@nela-app.de}") private val supportEmail: String,
) {
    fun request(
        topic: String,
        message: String,
        page: String?,
    ): UUID {
        if (message.isBlank()) throw NelaException("SUPPORT_MESSAGE_EMPTY", HttpStatus.BAD_REQUEST, "Please describe your question.")
        val principal = NelaPrincipal.current()
        val user = checkNotNull(users.findById(principal.userId))
        val account = checkNotNull(accounts.find(principal.accountId))
        val id = UUID.randomUUID()
        jdbc
            .sql(
                "INSERT INTO support_request (id, account_id, user_id, topic, message, page) VALUES (:id, :a, :u, :topic, :message, :page)",
            ).param("id", id)
            .param("a", principal.accountId)
            .param("u", principal.userId)
            .param("topic", topic)
            .param("message", message.trim())
            .param("page", page)
            .update()
        outbox.send(
            Mail(
                to = supportEmail,
                subject = "[NELA Support] $topic – ${account.name}",
                body =
                    listOf(
                        "Von: ${user.displayName} <${user.email}>",
                        "Konto: ${account.name} (${account.id})",
                        "Seite: ${page ?: "-"}",
                        "Anfrage: $id",
                        "",
                        message.trim(),
                    ).joinToString("\n", postfix = "\n"),
                replyTo = user.email,
            ),
        )
        events.publishEvent(SupportRequested(principal.accountId, principal.userId, topic))
        return id
    }
}
