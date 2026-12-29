package de.nela.statements.web

import de.nela.contract.api.StatementsApi
import de.nela.contract.model.DeliveryInfo
import de.nela.contract.model.MailEvent
import de.nela.contract.model.Period
import de.nela.contract.model.PeriodState
import de.nela.contract.model.Problem
import de.nela.contract.model.StatementDocument
import de.nela.contract.model.StatementDocumentKind
import de.nela.contract.model.StatementSettings
import de.nela.contract.model.StatementSettingsView
import de.nela.contract.model.StatementVersion
import de.nela.contract.model.StatementVersionKind
import de.nela.contract.model.TenantStatementInfo
import de.nela.periods.CalculationView
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.Idempotency
import de.nela.statements.DeliveryChannel
import de.nela.statements.DeliveryRow
import de.nela.statements.DeliveryService
import de.nela.statements.MailWebhookService
import de.nela.statements.Sender
import de.nela.statements.StatementSettingsService
import de.nela.statements.StatementsService
import de.nela.statements.VersionDetails
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.context.request.RequestContextHolder
import org.springframework.web.context.request.ServletRequestAttributes
import org.springframework.web.util.ContentCachingRequestWrapper
import org.springframework.web.util.WebUtils
import java.net.URI
import java.util.UUID

@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class StatementsController(
    private val receiptPacks: de.nela.statements.ReceiptPackService,
    private val statements: StatementsService,
    private val settings: StatementSettingsService,
    private val deliveries: DeliveryService,
    private val webhook: MailWebhookService,
    private val idempotency: Idempotency,
    private val objections: de.nela.statements.ObjectionService,
    private val objectionRepository: de.nela.statements.ObjectionRepository,
    private val statementRepository: de.nela.statements.StatementRepository,
) : StatementsApi {
    override fun saveObjection(
        ifMatch: String,
        tenantStatementId: java.util.UUID,
        objectionInput: de.nela.contract.model.ObjectionInput,
    ): ResponseEntity<de.nela.contract.model.Objection> {
        val (row, late) =
            objections.save(
                tenantStatementId,
                Etags.required(ifMatch),
                de.nela.statements.ObjectionData(
                    objectionInput.receivedOn,
                    de.nela.statements.ObjectionOutcome
                        .valueOf(objectionInput.outcome.value),
                    objectionInput.note,
                ),
            )
        return ResponseEntity.ok().eTag(Etags.of(row.version)).body(row.api(late))
    }

    private fun de.nela.statements.ObjectionRow.api(late: Boolean) =
        de.nela.contract.model.Objection(
            receivedOn = data.receivedOn,
            outcome =
                de.nela.contract.model.ObjectionOutcome
                    .forValue(data.outcome.name),
            late = late,
            version = version,
            note = data.note,
        )

    override fun getStatementSettings(): ResponseEntity<StatementSettingsView> =
        settings.get().let {
            ResponseEntity.ok().eTag(Etags.of(it.version)).body(it.api())
        }

    override fun saveStatementSettings(
        ifMatch: String,
        statementSettings: StatementSettings,
    ): ResponseEntity<StatementSettingsView> {
        val s = statementSettings
        val saved =
            settings.save(
                Etags.required(ifMatch),
                Sender(s.senderName, s.street, s.postalCode, s.city, s.email, s.phone, s.iban, s.accountHolder, s.bankName),
                s.traceAppendix,
            )
        return ResponseEntity.ok().eTag(Etags.of(saved.version)).body(saved.api())
    }

    override fun finalisePeriod(
        idempotencyKey: String,
        periodId: UUID,
    ): ResponseEntity<StatementVersion> {
        val id = idempotency.once(NelaPrincipal.current().accountId, idempotencyKey, "finalisePeriod") { statements.finalise(periodId) }
        return ResponseEntity.status(HttpStatus.CREATED).body(statements.get(id.resourceId).api(withCalculation = true))
    }

    override fun reopenPeriod(periodId: UUID): ResponseEntity<Period> {
        val p = statements.reopen(periodId)
        return ResponseEntity.ok(
            Period(
                id = p.id,
                propertyId = p.propertyId,
                dateFrom = p.range.start,
                dateTo = p.range.endInclusive,
                state = PeriodState.forValue(p.state.name),
                ruleSetVersion = p.ruleSetVersion,
                statementDue = p.statementDue,
                version = p.version,
                surchargePercent = CalculationView.money(p.settings.surchargePercent),
                co2Cost = p.settings.co2Cost?.let(CalculationView::money),
                co2EmissionsKg = p.settings.co2EmissionsKg?.let(CalculationView::money),
            ),
        )
    }

    override fun listStatementVersions(periodId: UUID): ResponseEntity<List<StatementVersion>> =
        ResponseEntity.ok(
            statements.list(periodId).map {
                it.api(withCalculation = false)
            },
        )

    override fun getStatementVersion(versionId: UUID): ResponseEntity<StatementVersion> =
        ResponseEntity.ok(statements.get(versionId).api(withCalculation = true))

    override fun downloadStatementDocument(
        versionId: UUID,
        documentId: UUID,
    ): ResponseEntity<Problem> =
        ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(statements.downloadUrl(versionId, documentId))).build()

    override fun downloadReceiptPack(
        versionId: UUID,
        tenantStatementId: UUID,
    ): ResponseEntity<org.springframework.core.io.Resource> {
        val pack = receiptPacks.build(versionId, tenantStatementId)
        return ResponseEntity
            .ok()
            .contentType(
                org.springframework.http.MediaType
                    .parseMediaType("application/zip"),
            ).header(
                org.springframework.http.HttpHeaders.CONTENT_DISPOSITION,
                org.springframework.http.ContentDisposition
                    .attachment()
                    .filename(pack.fileName, Charsets.UTF_8)
                    .build()
                    .toString(),
            ).body(
                // Streams the temporary file and deletes it once sent.
                object : org.springframework.core.io.InputStreamResource(pack.open()) {
                    override fun contentLength() = pack.size
                },
            )
    }

    override fun deliverStatement(
        idempotencyKey: String,
        versionId: UUID,
        deliveryRequest: de.nela.contract.model.DeliveryRequest,
    ): ResponseEntity<DeliveryInfo> {
        val r = deliveryRequest
        var row: DeliveryRow? = null
        idempotency.once(NelaPrincipal.current().accountId, idempotencyKey, "deliverStatement") {
            row = deliveries.deliver(versionId, r.tenantStatementId, DeliveryChannel.valueOf(r.channel.value), r.deliveredOn)
            r.tenantStatementId
        }
        val result = row ?: statements.get(versionId).deliveries.getValue(r.tenantStatementId)
        return ResponseEntity.status(HttpStatus.CREATED).body(result.api())
    }

    override fun mailWebhook(
        xNelaSignature: String,
        mailEvent: MailEvent,
    ): ResponseEntity<Unit> {
        val request = (RequestContextHolder.currentRequestAttributes() as ServletRequestAttributes).request
        val body = WebUtils.getNativeRequest(request, ContentCachingRequestWrapper::class.java)?.contentAsByteArray ?: ByteArray(0)
        webhook.receive(body, xNelaSignature, mailEvent.messageId, mailEvent.event == MailEvent.Event.DELIVERED, mailEvent.occurredAt)
        return ResponseEntity.noContent().build()
    }

    private fun de.nela.statements.StatementSettings.api() =
        StatementSettingsView(
            senderName = sender.name,
            street = sender.street,
            postalCode = sender.postalCode,
            city = sender.city,
            traceAppendix = traceAppendix,
            version = version,
            complete = sender.complete,
            email = sender.email,
            phone = sender.phone,
            iban = sender.iban,
            accountHolder = sender.accountHolder,
            bankName = sender.bankName,
        )

    private fun VersionDetails.api(withCalculation: Boolean) =
        StatementVersion(
            id = version.id,
            periodId = version.periodId,
            number = version.number,
            kind = if (version.correction) StatementVersionKind.CORRECTION else StatementVersionKind.ORIGINAL,
            finalisedAt = version.finalisedAt,
            ruleSetVersion = version.ruleSetVersion,
            engineVersion = version.engineVersion,
            templateVersion = version.templateVersion,
            contentHash = version.contentHash,
            documentsReady = documentsReady,
            documents =
                documents.map {
                    StatementDocument(it.id, StatementDocumentKind.forValue(it.kind.name), it.fileName, it.size, it.tenantStatementId)
                },
            tenants =
                tenants.map {
                    val delivered =
                        de.nela.statements.Delivered
                            .dayOf(statementRepository.deliveriesOf(it.id))
                    val until = delivered?.let(de.nela.calc.deadlines.Deadlines::objectionUntil)
                    val objection = objectionRepository.find(it.id)
                    TenantStatementInfo(
                        id = it.id,
                        tenancyId = it.tenancyId,
                        unitName = it.unitName,
                        tenantNames = it.tenantNames,
                        balance = CalculationView.money(it.balance),
                        email = it.email,
                        delivery = deliveries[it.id]?.api(),
                        objectionUntil = until,
                        objection = objection?.api(until != null && objection.data.receivedOn.isAfter(until)),
                    )
                },
            calculation = if (withCalculation) statements.view(version) else null,
        )

    private fun DeliveryRow.api() =
        DeliveryInfo(
            tenantStatementId,
            de.nela.contract.model.DeliveryChannel
                .forValue(channel.name),
            de.nela.contract.model.DeliveryStatus
                .forValue(status.name),
            occurredOn,
        )
}
