package de.nela.costs

import de.nela.calc.model.CostCategory
import de.nela.calc.time.DateRange
import de.nela.platform.audit.AuditableEvent
import de.nela.platform.jobs.JobQueue
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.storage.ObjectKeys
import de.nela.platform.storage.ObjectStorage
import de.nela.platform.tenancy.TenantContext
import de.nela.platform.web.Etags
import de.nela.platform.web.Idempotency
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import de.nela.properties.PropertyDirectory
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.math.BigDecimal
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Base64
import java.util.UUID

/** The ERIKA link (N8). NELA holds no ERIKA credentials: only hashes of the codes and tokens it issued. */
@ConfigurationProperties("nela.erika")
data class ErikaProperties(
    /** Off: no link can be made and the internal endpoints answer 404. */
    val enabled: Boolean = false,
    /** ERIKA addresses the browser may be sent back to after consent (exact match). */
    val redirectUris: List<String> = emptyList(),
)

data class ErikaSupplierRow(
    val supplier: String,
    val propertyId: UUID?,
)

data class ErikaLinkRow(
    val id: UUID,
    val userId: UUID,
    val defaultPropertyId: UUID,
    val version: Int,
    val createdAt: OffsetDateTime,
    val lastUsedAt: OffsetDateTime?,
)

data class ErikaLinkView(
    val link: ErikaLinkRow?,
    val suppliers: List<ErikaSupplierRow>,
)

data class ErikaInvoiceData(
    val supplier: String,
    val invoiceNumber: String?,
    val issueDate: LocalDate?,
    val grossAmount: BigDecimal,
    val periodFrom: LocalDate?,
    val periodTo: LocalDate?,
)

data class ErikaPushResult(
    val costId: UUID,
    val receiptId: UUID,
    val periodId: UUID,
    val propertyId: UUID,
)

/** N8: the accounts were linked, unlinked, or ERIKA sent an invoice (audited). */
data class ErikaLinkChanged(
    override val accountId: UUID,
    override val actorId: UUID?,
    val change: String,
) : AuditableEvent {
    override val action = "costs.erika.$change"
}

/**
 * The landlord's side of the link (Stage 9): consent on NELA's page gives a one-time code that ERIKA
 * exchanges server to server for the link token. One active link per account; it can be revoked here
 * or from ERIKA, and the token stops working at once.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class ErikaLinkService(
    private val props: ErikaProperties,
    private val repository: ErikaRepository,
    private val properties: PropertyDirectory,
    private val events: ApplicationEventPublisher,
    private val clock: Clock,
) {
    fun get(): ErikaLinkView = ErikaLinkView(repository.active(), repository.suppliers())

    fun authorize(
        redirectUri: String,
        state: String,
        defaultPropertyId: UUID,
    ): String {
        enabled(props)
        if (redirectUri !in
            props.redirectUris
        ) {
            throw NelaException("REDIRECT_URI_NOT_ALLOWED", HttpStatus.BAD_REQUEST, "This return address is not registered.")
        }
        properties.findProperty(defaultPropertyId) ?: throw notFound("PROPERTY")
        val principal = NelaPrincipal.current()
        val code = Secrets.token()
        repository.insertCode(
            Secrets.hash(code),
            principal.accountId,
            principal.userId,
            defaultPropertyId,
            redirectUri,
            OffsetDateTime.now(clock).plus(CODE_VALIDITY),
        )
        val separator = if ('?' in redirectUri) '&' else '?'
        return "$redirectUri${separator}code=${enc(code)}&state=${enc(state)}"
    }

    fun update(
        version: Int,
        defaultPropertyId: UUID,
        suppliers: List<ErikaSupplierRow>,
    ): ErikaLinkView {
        val link = repository.active() ?: throw notFound("ERIKA_LINK")
        properties.findProperty(defaultPropertyId) ?: throw notFound("PROPERTY")
        suppliers.mapNotNull { it.propertyId }.distinct().forEach { properties.findProperty(it) ?: throw notFound("PROPERTY") }
        if (!repository.updateDefault(link.id, version, defaultPropertyId)) throw Etags.conflict()
        suppliers.forEach { repository.setSupplierProperty(it.supplier, it.propertyId) }
        return get()
    }

    fun unlink() {
        val link = repository.active() ?: return
        repository.revoke(link.id)
        val principal = NelaPrincipal.current()
        events.publishEvent(ErikaLinkChanged(principal.accountId, principal.userId, "unlinked"))
    }

    private fun enc(s: String) = java.net.URLEncoder.encode(s, Charsets.UTF_8)

    companion object {
        val CODE_VALIDITY: Duration = Duration.ofMinutes(5)

        fun enabled(props: ErikaProperties) {
            if (!props.enabled) throw NelaException("ERIKA_LINK_DISABLED", HttpStatus.NOT_FOUND, "Not found.")
        }
    }
}

/**
 * What ERIKA calls on the internal port (mutual TLS, ADR 0012): the code exchange, the revocation and
 * the push of a supplier invoice. These requests carry no session; the token names the link and thus
 * the account, and each request runs in its own transaction scoped to that account (RLS).
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class ErikaIntakeService(
    private val props: ErikaProperties,
    private val repository: ErikaRepository,
    private val receipts: ReceiptRepository,
    private val costs: CostRepository,
    private val periods: PeriodLookup,
    private val properties: PropertyDirectory,
    private val suggester: CategorySuggester,
    private val storage: ObjectStorage,
    private val jobs: JobQueue,
    private val idempotency: Idempotency,
    private val tenant: TenantContext,
    private val events: ApplicationEventPublisher,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val tx = TransactionTemplate(transactionManager)

    /** Code → token. The code works once, for 5 minutes, with the same return address. */
    fun exchange(
        code: String,
        redirectUri: String,
    ): Pair<String, String> {
        ErikaLinkService.enabled(props)
        val hash = Secrets.hash(code)
        return tx.execute {
            val account = repository.accountOfCode(hash) ?: throw invalidCode()
            tenant.enterAccount(account)
            val stored = repository.code(hash) ?: throw invalidCode()
            if (stored.usedAt != null || stored.expiresAt.isBefore(OffsetDateTime.now(clock)) ||
                stored.redirectUri != redirectUri
            ) {
                throw invalidCode()
            }
            repository.useCode(hash)
            repository.active()?.let { repository.revoke(it.id) }
            val token = Secrets.token()
            repository.insertLink(UUID.randomUUID(), account, stored.userId, Secrets.hash(token), stored.defaultPropertyId)
            events.publishEvent(ErikaLinkChanged(account, stored.userId, "linked"))
            val property = properties.findProperty(stored.defaultPropertyId)
            token to (property?.let { "${it.data.street}, ${it.data.postalCode} ${it.data.city}" } ?: "NELA")
        }!!
    }

    /** The user unlinked in ERIKA. */
    fun revoke(authorization: String) {
        ErikaLinkService.enabled(props)
        tx.executeWithoutResult {
            val (linkId, account) = link(authorization)
            tenant.enterAccount(account)
            repository.revoke(linkId)
            events.publishEvent(ErikaLinkChanged(account, null, "unlinked-by-erika"))
        }
    }

    /**
     * A supplier invoice from ERIKA: the file becomes a receipt (scanned and checked by the worker like
     * any upload, ADR 0008), the parsed data a draft cost without a key in the open period of the
     * supplier's property. Repeating it with the same Idempotency-Key returns the first result.
     */
    fun push(
        authorization: String,
        idempotencyKey: String,
        fileName: String,
        contentType: String,
        content: ByteArray,
        invoice: ErikaInvoiceData,
    ): ErikaPushResult {
        ErikaLinkService.enabled(props)
        if (content.isEmpty() || content.size > ReceiptsService.MAX_BYTES) {
            throw NelaException("RECEIPT_TOO_LARGE", HttpStatus.BAD_REQUEST, "The file must have 1 byte to 20 MB.")
        }
        return tx.execute {
            val (linkId, account) = link(authorization)
            tenant.enterAccount(account)
            val link = repository.active()?.takeIf { it.id == linkId } ?: throw unauthorized()
            val result =
                idempotency.once(
                    account,
                    idempotencyKey,
                    "erikaPush",
                ) { createCost(account, link, fileName, contentType, content, invoice) }
            repository.touch(linkId)
            costs.find(result.resourceId)!!.let { cost ->
                val period = periods.period(cost.periodId)!!
                ErikaPushResult(cost.id, cost.data.receiptId!!, period.id, period.propertyId)
            }
        }!!
    }

    private fun createCost(
        account: UUID,
        link: ErikaLinkRow,
        fileName: String,
        contentType: String,
        content: ByteArray,
        invoice: ErikaInvoiceData,
    ): UUID {
        val supplier = invoice.supplier.trim().take(200)
        val propertyId = repository.supplierProperty(supplier) ?: link.defaultPropertyId
        val day = invoice.periodTo ?: invoice.issueDate ?: LocalDate.now(clock.withZone(ZoneId.of("Europe/Berlin")))
        val period =
            periods.openPeriodFor(propertyId, day)
                ?: throw NelaException("NO_OPEN_PERIOD", HttpStatus.CONFLICT, "The property has no open statement period for this invoice.")

        val receiptId = UUID.randomUUID()
        val key = ObjectKeys.upload(account, receiptId)
        val name =
            fileName
                .substringAfterLast(
                    '/',
                ).substringAfterLast('\\')
                .filter { !it.isISOControl() }
                .trim()
                .take(200)
                .ifEmpty { "rechnung" }
        storage.put(key, content, contentType)
        receipts.insert(receiptId, account, name, contentType, content.size.toLong(), key, link.userId)
        receipts.markReceived(receiptId)
        jobs.enqueue(ProcessReceiptJob.TYPE, ProcessReceiptJob.Payload(receiptId), accountId = account)

        val billing =
            if (invoice.periodFrom != null && invoice.periodTo != null && !invoice.periodTo.isBefore(invoice.periodFrom)) {
                DateRange(invoice.periodFrom, invoice.periodTo).takeIf { it.overlaps(period.range) }
            } else {
                null
            }
        val costId = UUID.randomUUID()
        costs.insert(
            costId,
            account,
            period.id,
            CostData(
                category = suggester.suggest(supplier) ?: CostCategory.SONSTIGE,
                description =
                    listOfNotNull(
                        supplier,
                        invoice.invoiceNumber?.trim()?.takeIf { it.isNotEmpty() },
                    ).joinToString(" ").take(200),
                supplier = supplier,
                costDate = invoice.issueDate,
                amount = invoice.grossAmount,
                passableAmount = invoice.grossAmount,
                labourAmount = BigDecimal.ZERO,
                labourType = null,
                billedFrom = billing?.start,
                billedTo = billing?.endInclusive,
                // No key: the landlord reviews the draft; until then it blocks finalising (BR-09).
                key = null,
                receiptId = receiptId,
            ),
            source = "ERIKA",
        )
        repository.seeSupplier(account, supplier)
        events.publishEvent(CostChanged(account, link.userId, costId, "received-from-erika"))
        return costId
    }

    private fun link(authorization: String): Pair<UUID, UUID> {
        val token =
            authorization
                .trim()
                .takeIf { it.startsWith("Bearer ", ignoreCase = true) }
                ?.substring(7)
                ?.trim() ?: throw unauthorized()
        return repository.linkOfToken(Secrets.hash(token)) ?: throw unauthorized()
    }

    private fun unauthorized() = NelaException("ERIKA_LINK_INVALID", HttpStatus.UNAUTHORIZED, "No active link for this token.")

    private fun invalidCode() = NelaException("ERIKA_CODE_INVALID", HttpStatus.BAD_REQUEST, "The code is invalid, expired or already used.")
}

/** Random tokens and their hashes; only hashes are stored. */
internal object Secrets {
    private val random = SecureRandom()

    fun token(): String = ByteArray(32).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    fun hash(token: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(token.toByteArray())
}

data class ErikaCodeRow(
    val userId: UUID,
    val defaultPropertyId: UUID,
    val redirectUri: String,
    val expiresAt: OffsetDateTime,
    val usedAt: OffsetDateTime?,
)

@Repository
class ErikaRepository(
    private val jdbc: JdbcClient,
) {
    fun active(): ErikaLinkRow? =
        jdbc
            .sql("SELECT * FROM erika_link WHERE revoked_at IS NULL")
            .query { rs, _ ->
                ErikaLinkRow(
                    rs.getObject("id", UUID::class.java),
                    rs.getObject("user_id", UUID::class.java),
                    rs.getObject("default_property_id", UUID::class.java),
                    rs.getInt("version"),
                    rs.getObject("created_at", OffsetDateTime::class.java),
                    rs.getObject("last_used_at", OffsetDateTime::class.java),
                )
            }.optional()
            .orElse(null)

    fun insertCode(
        hash: ByteArray,
        accountId: UUID,
        userId: UUID,
        propertyId: UUID,
        redirectUri: String,
        expiresAt: OffsetDateTime,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO erika_link_code (code_hash, account_id, user_id, default_property_id, redirect_uri, expires_at)
                VALUES (:h, :a, :u, :p, :r, :e)
                """.trimIndent(),
            ).param("h", hash)
            .param("a", accountId)
            .param("u", userId)
            .param("p", propertyId)
            .param("r", redirectUri)
            .param("e", expiresAt)
            .update()
    }

    fun accountOfCode(hash: ByteArray): UUID? =
        jdbc
            .sql("SELECT erika_link_code_by_hash(:h)")
            .param("h", hash)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    fun code(hash: ByteArray): ErikaCodeRow? =
        jdbc
            .sql("SELECT * FROM erika_link_code WHERE code_hash = :h")
            .param("h", hash)
            .query { rs, _ ->
                ErikaCodeRow(
                    rs.getObject("user_id", UUID::class.java),
                    rs.getObject("default_property_id", UUID::class.java),
                    rs.getString("redirect_uri"),
                    rs.getObject("expires_at", OffsetDateTime::class.java),
                    rs.getObject("used_at", OffsetDateTime::class.java),
                )
            }.optional()
            .orElse(null)

    fun useCode(hash: ByteArray) {
        jdbc.sql("UPDATE erika_link_code SET used_at = now() WHERE code_hash = :h").param("h", hash).update()
    }

    fun insertLink(
        id: UUID,
        accountId: UUID,
        userId: UUID,
        tokenHash: ByteArray,
        propertyId: UUID,
    ) {
        jdbc
            .sql("INSERT INTO erika_link (id, account_id, user_id, token_hash, default_property_id) VALUES (:id, :a, :u, :t, :p)")
            .param("id", id)
            .param("a", accountId)
            .param("u", userId)
            .param("t", tokenHash)
            .param("p", propertyId)
            .update()
    }

    fun linkOfToken(hash: ByteArray): Pair<UUID, UUID>? =
        jdbc
            .sql("SELECT id, account_id FROM erika_link_by_token(:h)")
            .param("h", hash)
            .query { rs, _ -> rs.getObject(1, UUID::class.java) to rs.getObject(2, UUID::class.java) }
            .optional()
            .orElse(null)

    fun revoke(id: UUID) {
        jdbc.sql("UPDATE erika_link SET revoked_at = now() WHERE id = :id AND revoked_at IS NULL").param("id", id).update()
    }

    fun touch(id: UUID) {
        jdbc.sql("UPDATE erika_link SET last_used_at = now() WHERE id = :id").param("id", id).update()
    }

    fun updateDefault(
        id: UUID,
        version: Int,
        propertyId: UUID,
    ): Boolean =
        jdbc
            .sql(
                "UPDATE erika_link SET default_property_id = :p, version = version + 1 WHERE id = :id AND version = :v AND revoked_at IS NULL",
            ).param("id", id)
            .param("v", version)
            .param("p", propertyId)
            .update() == 1

    fun suppliers(): List<ErikaSupplierRow> =
        jdbc
            .sql("SELECT supplier, property_id FROM erika_supplier ORDER BY supplier")
            .query { rs, _ -> ErikaSupplierRow(rs.getString(1), rs.getObject(2, UUID::class.java)) }
            .list()

    fun supplierProperty(supplier: String): UUID? =
        jdbc
            .sql("SELECT property_id FROM erika_supplier WHERE supplier = :s")
            .param("s", supplier)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    fun seeSupplier(
        accountId: UUID,
        supplier: String,
    ) {
        jdbc
            .sql("INSERT INTO erika_supplier (account_id, supplier) VALUES (:a, :s) ON CONFLICT DO NOTHING")
            .param("a", accountId)
            .param("s", supplier)
            .update()
    }

    fun setSupplierProperty(
        supplier: String,
        propertyId: UUID?,
    ) {
        jdbc
            .sql("UPDATE erika_supplier SET property_id = :p WHERE supplier = :s")
            .param("s", supplier)
            .param("p", propertyId)
            .update()
    }
}
