package de.nela.costs.web

import de.nela.contract.api.ErikaApi
import de.nela.contract.api.ErikaInternalApi
import de.nela.contract.model.ErikaAuthorization
import de.nela.contract.model.ErikaCodeExchange
import de.nela.contract.model.ErikaCostPush
import de.nela.contract.model.ErikaCostReceipt
import de.nela.contract.model.ErikaLink
import de.nela.contract.model.ErikaLinkSettings
import de.nela.contract.model.ErikaSupplier
import de.nela.contract.model.ErikaToken
import de.nela.contract.model.RedirectUrl
import de.nela.costs.ErikaIntakeService
import de.nela.costs.ErikaInvoiceData
import de.nela.costs.ErikaLinkService
import de.nela.costs.ErikaLinkView
import de.nela.costs.ErikaSupplierRow
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.web.Etags
import de.nela.platform.web.NelaException
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.util.Base64

@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class ErikaController(
    private val links: ErikaLinkService,
) : ErikaApi {
    override fun getErikaLink(): ResponseEntity<ErikaLink> =
        links.get().let {
            ResponseEntity.ok().eTag(Etags.of(it.link?.version ?: 0)).body(it.api())
        }

    override fun authorizeErika(erikaAuthorization: ErikaAuthorization): ResponseEntity<RedirectUrl> =
        ResponseEntity.ok(
            RedirectUrl(links.authorize(erikaAuthorization.redirectUri, erikaAuthorization.state, erikaAuthorization.defaultPropertyId)),
        )

    override fun updateErikaLink(
        ifMatch: String,
        erikaLinkSettings: ErikaLinkSettings,
    ): ResponseEntity<ErikaLink> {
        val view =
            links.update(
                Etags.required(ifMatch),
                erikaLinkSettings.defaultPropertyId,
                erikaLinkSettings.suppliers.map { ErikaSupplierRow(it.supplier, it.propertyId) },
            )
        return ResponseEntity.ok().eTag(Etags.of(view.link?.version ?: 0)).body(view.api())
    }

    override fun unlinkErika(): ResponseEntity<Unit> {
        links.unlink()
        return ResponseEntity.noContent().build()
    }

    private fun ErikaLinkView.api() =
        ErikaLink(
            linked = link != null,
            suppliers = suppliers.map { ErikaSupplier(it.supplier, it.propertyId) },
            version = link?.version ?: 0,
            linkedAt = link?.createdAt,
            lastUsedAt = link?.lastUsedAt,
            defaultPropertyId = link?.defaultPropertyId,
        )
}

/** Served only on the internal port, which requires ERIKA's client certificate (ADR 0012). */
@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class ErikaInternalController(
    private val intake: ErikaIntakeService,
) : ErikaInternalApi {
    override fun exchangeErikaCode(erikaCodeExchange: ErikaCodeExchange): ResponseEntity<ErikaToken> {
        val (token, label) = intake.exchange(erikaCodeExchange.code, erikaCodeExchange.redirectUri)
        return ResponseEntity.ok(ErikaToken(token, label))
    }

    override fun revokeErikaLinkFromErika(authorization: String): ResponseEntity<Unit> {
        intake.revoke(authorization)
        return ResponseEntity.noContent().build()
    }

    override fun receiveErikaCost(
        authorization: String,
        idempotencyKey: String,
        erikaCostPush: ErikaCostPush,
    ): ResponseEntity<ErikaCostReceipt> {
        val bytes =
            try {
                Base64.getMimeDecoder().decode(erikaCostPush.contentBase64)
            } catch (e: IllegalArgumentException) {
                throw NelaException("CONTENT_INVALID", HttpStatus.BAD_REQUEST, "The file is not valid Base64.")
            }
        val i = erikaCostPush.invoice
        val result =
            intake.push(
                authorization,
                idempotencyKey,
                erikaCostPush.fileName,
                erikaCostPush.contentType.value,
                bytes,
                ErikaInvoiceData(i.supplier, i.invoiceNumber, i.issueDate, BigDecimal(i.grossAmount), i.periodFrom, i.periodTo),
            )
        return ResponseEntity
            .status(
                HttpStatus.CREATED,
            ).body(ErikaCostReceipt(result.costId, result.receiptId, result.periodId, result.propertyId))
    }
}
