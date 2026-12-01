package de.nela.billing.web

import de.nela.billing.BillingService
import de.nela.billing.StripeWebhook
import de.nela.contract.api.BillingApi
import de.nela.contract.model.BillingState
import de.nela.contract.model.PriceModel
import de.nela.contract.model.RedirectUrl
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.web.WebhookBodyCachingFilter
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController

@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class BillingController(
    private val billing: BillingService,
    private val webhook: StripeWebhook,
) : BillingApi {
    override fun getBilling(): ResponseEntity<BillingState> {
        val s = billing.state()
        return ResponseEntity.ok(
            BillingState(
                enabled = s.enabled,
                licensed = s.licensed,
                priceModel = PriceModel.forValue(s.priceModel.name),
                quantity = s.quantity,
                licenceUntil = s.account?.licenceUntil,
                status = s.account?.status,
                cancelAtPeriodEnd = s.account?.cancelAtPeriodEnd,
            ),
        )
    }

    override fun startCheckout(idempotencyKey: String): ResponseEntity<RedirectUrl> =
        ResponseEntity.status(HttpStatus.CREATED).body(RedirectUrl(billing.checkout(idempotencyKey)))

    override fun redeemBetaCode(betaCodeRedemption: de.nela.contract.model.BetaCodeRedemption): ResponseEntity<BillingState> {
        billing.redeemBeta(betaCodeRedemption.code)
        return getBilling()
    }

    override fun openBillingPortal(): ResponseEntity<RedirectUrl> = ResponseEntity.ok(RedirectUrl(billing.portal()))

    override fun stripeWebhook(
        stripeSignature: String,
        requestBody: Map<String, Any>,
    ): ResponseEntity<Unit> {
        webhook.receive(String(WebhookBodyCachingFilter.body(), Charsets.UTF_8), stripeSignature)
        return ResponseEntity.noContent().build()
    }
}
