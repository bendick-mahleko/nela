package de.nela.identity

import de.nela.platform.jobs.JobContext
import de.nela.platform.jobs.JobHandler
import de.nela.platform.jobs.JobQueue
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.AccountRole
import de.nela.platform.storage.ObjectStorage
import de.nela.platform.tenancy.TenantContext
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/** Someone to notify about an account (name and email address). */
data class Contact(
    val name: String,
    val email: String,
)

/** Published interface (deadlines): the owners of an account, read in that account's scope. */
interface AccountOwners {
    fun ownersOf(accountId: UUID): List<Contact>
}

@Component
internal class AccountOwnersDirectory(
    private val accounts: AccountRepository,
) : AccountOwners {
    override fun ownersOf(accountId: UUID): List<Contact> =
        accounts.membersOf(accountId).filter { it.role == AccountRole.OWNER }.map { Contact(it.displayName, it.email) }
}

/**
 * AC-03: deletes accounts whose closure is due. A daily run queues one job per account; the job calls
 * `delete_account` (SECURITY DEFINER, refuses unless due) and removes the account's files.
 */
@Component
class AccountDeletion(
    private val jdbc: JdbcClient,
    private val jobs: JobQueue,
    transactionManager: PlatformTransactionManager,
) {
    private val tx = TransactionTemplate(transactionManager)

    /** Queues a deletion job per due account; returns how many. */
    fun run(): Int =
        tx.execute {
            val due =
                jdbc
                    .sql("SELECT accounts_due_for_deletion()")
                    .query(UUID::class.java)
                    .list()
                    .filterNotNull()
            due.forEach { jobs.enqueue(DeleteAccountJob.TYPE, DeleteAccountJob.Payload(it), maxAttempts = 10) }
            due.size
        } ?: 0
}

@Component
@Profile(RuntimeInstance.PROFILE_WORKER)
internal class AccountDeletionSchedule(
    private val deletion: AccountDeletion,
) {
    @Scheduled(cron = "\${nela.accounts.deletion-cron:0 30 3 * * *}", zone = "Europe/Berlin")
    fun daily() {
        deletion.run()
    }
}

/**
 * Deletes one account's rows and files. Idempotent: an account that is gone only has its files removed
 * (again). The files go only once the account row is really gone: if an earlier attempt failed and the
 * owner has withdrawn the closure meanwhile, the account is no longer due and keeps its receipts and
 * statements, which landlords must keep (security review, Dec 2026).
 */
@Component
class DeleteAccountJob(
    private val jdbc: JdbcClient,
    private val storage: ObjectStorage,
    private val tenant: TenantContext,
) : JobHandler<DeleteAccountJob.Payload> {
    private val log = LoggerFactory.getLogger(javaClass)

    data class Payload(
        val accountId: UUID,
    )

    override val type = TYPE
    override val payloadType = Payload::class.java

    override fun handle(
        payload: Payload,
        context: JobContext,
    ) {
        val id = payload.accountId
        val stillThere =
            jdbc
                .sql("SELECT count(*) FROM accounts_due_for_deletion() a WHERE a = :id")
                .param("id", id)
                .query(Int::class.java)
                .single() > 0
        if (stillThere) {
            jdbc
                .sql("SELECT delete_account(:id)")
                .param("id", id)
                .query { _, _ -> 1 }
                .list()
        }
        tenant.enterAccount(id)
        val exists =
            jdbc
                .sql("SELECT count(*) FROM account WHERE id = :id")
                .param("id", id)
                .query(Int::class.java)
                .single() > 0
        if (exists) {
            log.info("Account {} is no longer due for deletion; its files are kept", id)
            return
        }
        storage.deletePrefix("acc/$id/")
        storage.deletePrefix("upload/$id/")
        log.info("Account {} deleted", id)
    }

    companion object {
        const val TYPE = "identity.delete-account"
    }
}
