package de.nela.billing

// Checkout, portal and event handling follow ERIKA de/erika/billing/Billing.kt and StripeEvents.kt
// (ADR 0002), reduced to one annual licence per account.

import de.nela.identity.AccountClosureRequested
import de.nela.platform.audit.AuditableEvent
import de.nela.platform.jobs.JobContext
import de.nela.platform.jobs.JobHandler
import de.nela.platform.jobs.JobQueue
import de.nela.platform.mail.MailProperties
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.tenancy.TenantContext
import de.nela.platform.web.NelaException
import de.nela.properties.PropertyDirectory
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.context.event.EventListener
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

private val BERLIN: ZoneId = ZoneId.of("Europe/Berlin")

data class BillingAccount(
    val accountId: UUID,
    val customerId: String?,
    val subscriptionId: String?,
    val status: String?,
    val priceId: String?,
    val quantity: Int?,
    val licenceUntil: LocalDate?,
    val cancelAtPeriodEnd: Boolean,
    val lastEventAt: OffsetDateTime?,
)

data class BillingState(
    val enabled: Boolean,
    val licensed: Boolean,
    val account: BillingAccount?,
    val priceModel: PriceModel,
    val quantity: Int,
)

/** AC-02: a licence was bought, renewed or ended (audited). */
data class LicenceChanged(
    override val accountId: UUID,
    val status: String,
    val licenceUntil: LocalDate?,
    val stripeEventId: String,
) : AuditableEvent {
    override val actorId: UUID? = null
    override val action = "billing.licence.changed"
    override val details get() = mapOf("status" to status, "until" to licenceUntil.toString(), "event" to stripeEventId)
}

/** Price test (Stage 11): a landlord opened Stripe Checkout for this price model (audited, counted in the beta report). */
data class CheckoutStarted(
    override val accountId: UUID,
    override val actorId: UUID,
    val priceModel: PriceModel,
    val quantity: Int,
) : AuditableEvent {
    override val action = "billing.checkout.started"
    override val details get() = mapOf("priceModel" to priceModel.name, "quantity" to quantity.toString())
}

/**
 * Published interface for the statements module: may this account finalise? Calculating is always
 * free; finalising and with it the final PDFs need a licence (AC-02). With billing off, everything is open.
 */
interface Licences {
    /** Throws LICENCE_REQUIRED (402) unless the current account holds a licence. */
    fun requireLicence()
}

@Component
class LicenceRules(
    private val props: BillingProperties,
    private val repository: BillingRepository,
    private val clock: Clock,
) : Licences {
    /**
     * Licensed while paid up: Stripe's `active` or `trialing`, or a beta licence. `past_due`, `unpaid`,
     * `incomplete` and the like lock finalising although the period end is still ahead, so a failed SEPA
     * debit doesn't unlock a whole year (security review, Dec 2026).
     */
    fun licensed(account: BillingAccount?): Boolean {
        if (!props.enabled) return true
        val until = account?.licenceUntil ?: return false
        return account.status in PAID_UP && !until.isBefore(LocalDate.now(clock.withZone(BERLIN)))
    }

    private companion object {
        val PAID_UP = setOf("active", "trialing", "beta")
    }

    override fun requireLicence() {
        if (!licensed(repository.find())) {
            throw NelaException("LICENCE_REQUIRED", HttpStatus.PAYMENT_REQUIRED, "Finalising needs a licence. Calculating stays free.")
        }
    }
}

@Service
@Profile(RuntimeInstance.PROFILE_API)
class BillingService(
    private val props: BillingProperties,
    private val repository: BillingRepository,
    private val rules: LicenceRules,
    private val stripe: StripeClient,
    private val properties: PropertyDirectory,
    private val mail: MailProperties,
    private val events: ApplicationEventPublisher,
    @param:org.springframework.beans.factory.annotation.Value("\${nela.beta.enabled:false}") private val betaEnabled: Boolean,
) {
    fun state(): BillingState {
        val account = repository.find()
        return BillingState(props.enabled, rules.licensed(account), account, props.priceModel, quantity())
    }

    /** Stripe Checkout for the annual licence: cards and SEPA direct debit, PayPal if activated. */
    fun checkout(idempotencyKey: String): String {
        requireEnabled()
        val principal = NelaPrincipal.current()
        val price = if (props.priceModel == PriceModel.FLAT) props.priceFlat else props.pricePerUnit
        if (price.isBlank()) throw NelaException("BILLING_NOT_CONFIGURED", HttpStatus.SERVICE_UNAVAILABLE, "Payments are not set up yet.")
        if (rules.licensed(repository.find())) throw NelaException("LICENCE_ACTIVE", HttpStatus.CONFLICT, "The licence is already active.")
        val customer = customer(principal.accountId)
        val methods = listOfNotNull("card", "sepa_debit", if (props.paypal) "paypal" else null)
        val params =
            buildMap {
                put("mode", "subscription")
                put("customer", customer)
                put("line_items[0][price]", price)
                put("line_items[0][quantity]", quantity().toString())
                methods.forEachIndexed { i, m -> put("payment_method_types[$i]", m) }
                put("locale", "de")
                put("success_url", "${mail.webBaseUrl}/abrechnung/versand?lizenz=erfolg")
                put("cancel_url", "${mail.webBaseUrl}/abrechnung/versand?lizenz=abgebrochen")
                put("subscription_data[metadata][account_id]", principal.accountId.toString())
                put("client_reference_id", principal.accountId.toString())
            }
        val session = stripe.createCheckoutSession(params, "checkout-${principal.accountId}-$idempotencyKey")
        events.publishEvent(CheckoutStarted(principal.accountId, principal.userId, props.priceModel, quantity()))
        return session.path("url").asString()
    }

    /**
     * Stage 11: a beta landlord redeems a code for a free licence (codes from
     * infra/beta/create-beta-code.sh). Only while the beta tools are on; a code works as often as its
     * max_uses allow. An existing longer licence is kept.
     */
    fun redeemBeta(code: String): BillingState {
        if (!betaEnabled) throw NelaException("BETA_DISABLED", HttpStatus.NOT_FOUND, "Not found.")
        val normal = code.uppercase().filter { it.isLetterOrDigit() }
        val until =
            repository.redeemBetaCode(
                java.security.MessageDigest
                    .getInstance("SHA-256")
                    .digest(normal.toByteArray()),
            )
                ?: throw NelaException("BETA_CODE_INVALID", HttpStatus.BAD_REQUEST, "The code is unknown or already used.")
        val principal = NelaPrincipal.current()
        val current = repository.find()
        val keep = current?.licenceUntil?.takeIf { it.isAfter(until) && current.status != "canceled" }
        repository.applyBeta(principal.accountId, keep ?: until)
        events.publishEvent(LicenceChanged(principal.accountId, "beta", keep ?: until, "beta-code"))
        return state()
    }

    fun portal(): String {
        requireEnabled()
        val customer =
            repository.find()?.customerId
                ?: throw NelaException("NO_LICENCE_YET", HttpStatus.CONFLICT, "There is no licence to manage yet.")
        val session =
            stripe.createPortalSession(
                mapOf("customer" to customer, "return_url" to "${mail.webBaseUrl}/abrechnung/versand", "locale" to "de"),
                "portal-$customer-${UUID.randomUUID()}",
            )
        return session.path("url").asString()
    }

    private fun quantity(): Int = if (props.priceModel == PriceModel.PER_UNIT) properties.unitCount().coerceAtLeast(1) else 1

    private fun customer(accountId: UUID): String {
        repository.find()?.customerId?.let { return it }
        val created =
            stripe.createCustomer(
                mapOf("metadata[account_id]" to accountId.toString(), "preferred_locales[0]" to "de"),
                "customer-$accountId",
            )
        val id = created.path("id").asString()
        repository.saveCustomer(accountId, id)
        return id
    }

    private fun requireEnabled() {
        if (!props.enabled) {
            throw NelaException(
                "BILLING_DISABLED",
                HttpStatus.CONFLICT,
                "Payments are switched off; everything is unlocked.",
            )
        }
    }
}

/** Receiving side of the webhook: checks the signature, stores the event once and queues it. */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class StripeWebhook(
    private val props: BillingProperties,
    private val events: StripeEventRepository,
    private val jobs: JobQueue,
    private val json: JsonMapper,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val tx = TransactionTemplate(transactionManager)

    fun receive(
        payload: String,
        signature: String?,
    ) {
        if (!StripeSignature(props.stripeWebhookSecret, clock).isValid(signature, payload)) {
            throw NelaException("SIGNATURE_INVALID", HttpStatus.UNAUTHORIZED, "Invalid signature.")
        }
        val event = json.readTree(payload)
        val id = event.path("id").asString()
        if (id.isBlank()) throw NelaException("EVENT_INVALID", HttpStatus.BAD_REQUEST, "No event id.")
        tx.executeWithoutResult {
            if (events.insert(id, event.path("type").asString(), Instant.ofEpochSecond(event.path("created").asLong()), payload)) {
                jobs.enqueue(ProcessStripeEventJob.TYPE, ProcessStripeEventJob.Payload(id), maxAttempts = 10)
            }
        }
    }
}

/**
 * Applies one Stripe event in the worker. Idempotent: a processed event is skipped and an older
 * subscription event never overwrites a newer one. The licence runs until the end of the paid period.
 */
@Component
class ProcessStripeEventJob(
    private val stored: StripeEventRepository,
    private val accounts: BillingRepository,
    private val tenant: TenantContext,
    private val json: JsonMapper,
    private val events: ApplicationEventPublisher,
) : JobHandler<ProcessStripeEventJob.Payload> {
    private val log = LoggerFactory.getLogger(javaClass)

    data class Payload(
        val eventId: String,
    )

    override val type = TYPE
    override val payloadType = Payload::class.java

    override fun handle(
        payload: Payload,
        context: JobContext,
    ) {
        val event = stored.find(payload.eventId) ?: return
        if (event.processed) return
        val obj = json.readTree(event.payload).path("data").path("object")
        when (event.type) {
            "customer.subscription.created", "customer.subscription.updated", "customer.subscription.deleted" -> subscription(event, obj)
            else -> log.debug("Stripe event {} of type {} ignored", event.id, event.type)
        }
        stored.markProcessed(event.id)
    }

    private fun accountOf(obj: JsonNode): UUID? {
        val byCustomer =
            obj
                .path("customer")
                .asString()
                .takeIf { it.isNotEmpty() }
                ?.let(accounts::accountForCustomer)
        val byMetadata =
            obj
                .path("metadata")
                .path("account_id")
                .asString()
                .let { runCatching { UUID.fromString(it) }.getOrNull() }
        if (byCustomer != null && byMetadata != null && byCustomer != byMetadata) {
            log.error("Stripe object {} names one account but its customer belongs to another; ignored", obj.path("id").asString())
            return null
        }
        return byCustomer ?: byMetadata
    }

    private fun subscription(
        event: StoredStripeEvent,
        sub: JsonNode,
    ) {
        val accountId = accountOf(sub) ?: return log.warn("Subscription event {} for an unknown customer ignored", event.id)
        tenant.enterAccount(accountId)
        val current = accounts.find()
        if (current?.lastEventAt != null && event.created.isBefore(current.lastEventAt.toInstant())) return
        val item = sub.path("items").path("data").path(0)
        val status = if (event.type == "customer.subscription.deleted") "canceled" else sub.path("status").asString()
        // Since API version 2025-03-31 the period is on the item; before, on the subscription.
        val periodEnd = epoch(item.path("current_period_end")) ?: epoch(sub.path("current_period_end"))
        val until = periodEnd?.atZone(BERLIN)?.toLocalDate()
        accounts.applySubscription(
            accountId,
            BillingAccount(
                accountId = accountId,
                customerId = sub.path("customer").asString().ifEmpty { null },
                subscriptionId = sub.path("id").asString().ifEmpty { null },
                status = status,
                priceId =
                    item
                        .path("price")
                        .path("id")
                        .asString()
                        .ifEmpty { null },
                quantity = item.path("quantity").takeIf { it.isNumber }?.asInt(),
                licenceUntil = until,
                cancelAtPeriodEnd = sub.path("cancel_at_period_end").asBoolean(),
                lastEventAt = event.created.atOffset(ZoneOffset.UTC),
            ),
        )
        if (current?.status != status ||
            current.licenceUntil != until
        ) {
            events.publishEvent(LicenceChanged(accountId, status, until, event.id))
        }
    }

    private fun epoch(node: JsonNode): Instant? = node.takeIf { it.isNumber }?.let { Instant.ofEpochSecond(it.asLong()) }

    companion object {
        const val TYPE = "billing.stripe-event"
    }
}

/** A closed account's subscription is cancelled at once, so nothing renews after deletion (as in ERIKA). */
@Component
class CancelOnClosure(
    private val repository: BillingRepository,
    private val jobs: JobQueue,
) {
    @EventListener
    fun on(event: AccountClosureRequested) {
        val subscription = repository.find()?.subscriptionId ?: return
        jobs.enqueue(CancelSubscriptionJob.TYPE, CancelSubscriptionJob.Payload(subscription), accountId = event.accountId, maxAttempts = 10)
    }
}

@Component
class CancelSubscriptionJob(
    private val stripe: StripeClient,
) : JobHandler<CancelSubscriptionJob.Payload> {
    data class Payload(
        val subscriptionId: String,
    )

    override val type = TYPE
    override val payloadType = Payload::class.java

    override fun handle(
        payload: Payload,
        context: JobContext,
    ) = stripe.cancelSubscription(payload.subscriptionId)

    companion object {
        const val TYPE = "billing.cancel-subscription"
    }
}

data class StoredStripeEvent(
    val id: String,
    val type: String,
    val created: Instant,
    val payload: String,
    val processed: Boolean,
)

@Repository
class StripeEventRepository(
    private val jdbc: JdbcClient,
) {
    /** False if the event is already stored (Stripe delivers at least once). */
    fun insert(
        id: String,
        type: String,
        created: Instant,
        payload: String,
    ): Boolean =
        jdbc
            .sql(
                "INSERT INTO stripe_event (id, type, created, payload) VALUES (:id, :type, :created, CAST(:payload AS jsonb)) ON CONFLICT DO NOTHING",
            ).param("id", id)
            .param("type", type)
            .param("created", created.atOffset(ZoneOffset.UTC))
            .param("payload", payload)
            .update() == 1

    fun find(id: String): StoredStripeEvent? =
        jdbc
            .sql("SELECT * FROM stripe_event WHERE id = :id")
            .param("id", id)
            .query { rs, _ ->
                StoredStripeEvent(
                    rs.getString("id"),
                    rs.getString("type"),
                    rs.getObject("created", OffsetDateTime::class.java).toInstant(),
                    rs.getString("payload"),
                    rs.getBoolean("processed"),
                )
            }.optional()
            .orElse(null)

    fun markProcessed(id: String) {
        jdbc.sql("UPDATE stripe_event SET processed = true WHERE id = :id").param("id", id).update()
    }
}

@Repository
class BillingRepository(
    private val jdbc: JdbcClient,
) {
    /** The current account's billing row (RLS), if any. */
    fun find(): BillingAccount? =
        jdbc
            .sql("SELECT * FROM billing_account")
            .query { rs, _ -> row(rs) }
            .optional()
            .orElse(null)

    fun accountForCustomer(customerId: String): UUID? =
        jdbc
            .sql("SELECT billing_account_by_customer(:c)")
            .param("c", customerId)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    fun saveCustomer(
        accountId: UUID,
        customerId: String,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO billing_account (account_id, stripe_customer_id) VALUES (:a, :c)
                ON CONFLICT (account_id) DO UPDATE SET stripe_customer_id = EXCLUDED.stripe_customer_id, updated_at = now()
                """.trimIndent(),
            ).param("a", accountId)
            .param("c", customerId)
            .update()
    }

    fun applySubscription(
        accountId: UUID,
        b: BillingAccount,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO billing_account (account_id, stripe_customer_id, subscription_id, subscription_status, price_id, quantity,
                                             licence_until, cancel_at_period_end, last_event_at)
                VALUES (:a, :c, :s, :status, :price, :q, :until, :cancel, :at)
                ON CONFLICT (account_id) DO UPDATE SET
                    stripe_customer_id = coalesce(EXCLUDED.stripe_customer_id, billing_account.stripe_customer_id),
                    subscription_id = EXCLUDED.subscription_id, subscription_status = EXCLUDED.subscription_status,
                    price_id = EXCLUDED.price_id, quantity = EXCLUDED.quantity, licence_until = EXCLUDED.licence_until,
                    cancel_at_period_end = EXCLUDED.cancel_at_period_end, last_event_at = EXCLUDED.last_event_at, updated_at = now()
                """.trimIndent(),
            ).param("a", accountId)
            .param("c", b.customerId)
            .param("s", b.subscriptionId)
            .param("status", b.status)
            .param("price", b.priceId)
            .param("q", b.quantity)
            .param("until", b.licenceUntil)
            .param("cancel", b.cancelAtPeriodEnd)
            .param("at", b.lastEventAt)
            .update()
    }

    /** Uses a beta code once (SECURITY DEFINER); null if unknown or used up. */
    fun redeemBetaCode(hash: ByteArray): LocalDate? =
        jdbc
            .sql("SELECT beta_code_redeem(:h)")
            .param("h", hash)
            .query(LocalDate::class.java)
            .optional()
            .orElse(null)

    fun applyBeta(
        accountId: UUID,
        until: LocalDate,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO billing_account (account_id, subscription_status, licence_until) VALUES (:a, 'beta', :until)
                ON CONFLICT (account_id) DO UPDATE SET subscription_status = 'beta', licence_until = EXCLUDED.licence_until, updated_at = now()
                """.trimIndent(),
            ).param("a", accountId)
            .param("until", until)
            .update()
    }

    private fun row(rs: ResultSet) =
        BillingAccount(
            accountId = rs.getObject("account_id", UUID::class.java),
            customerId = rs.getString("stripe_customer_id"),
            subscriptionId = rs.getString("subscription_id"),
            status = rs.getString("subscription_status"),
            priceId = rs.getString("price_id"),
            quantity = rs.getObject("quantity") as Int?,
            licenceUntil = rs.getObject("licence_until", LocalDate::class.java),
            cancelAtPeriodEnd = rs.getBoolean("cancel_at_period_end"),
            lastEventAt = rs.getObject("last_event_at", OffsetDateTime::class.java),
        )
}
