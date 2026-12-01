package de.nela.costs.web

import de.nela.contract.api.CostsApi
import de.nela.contract.api.ReceiptsApi
import de.nela.contract.model.AllocationKey
import de.nela.contract.model.Cost
import de.nela.contract.model.CostCategory
import de.nela.contract.model.CostCategoryInfo
import de.nela.contract.model.CostHint
import de.nela.contract.model.CostInput
import de.nela.contract.model.CostSource
import de.nela.contract.model.KeyType
import de.nela.contract.model.LabourType
import de.nela.contract.model.Problem
import de.nela.contract.model.Receipt
import de.nela.contract.model.ReceiptPrefill
import de.nela.contract.model.ReceiptState
import de.nela.contract.model.ReceiptUpload
import de.nela.contract.model.ReceiptUploadRequest
import de.nela.costs.CostData
import de.nela.costs.CostView
import de.nela.costs.CostsService
import de.nela.costs.KeyData
import de.nela.costs.ReceiptRow
import de.nela.costs.ReceiptsService
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.Idempotency
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.net.URI
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class CostsController(
    private val costs: CostsService,
    private val idempotency: Idempotency,
) : CostsApi {
    override fun listCostCategories(periodId: UUID): ResponseEntity<List<CostCategoryInfo>> =
        ResponseEntity.ok(
            costs.categories(periodId).map {
                CostCategoryInfo(
                    category = CostCategory.forValue(it.category.name),
                    label = it.label,
                    explanation = it.explanation,
                    passable = it.passable,
                    betrKvNumber = it.category.betrKvNumber,
                )
            },
        )

    override fun listCosts(periodId: UUID): ResponseEntity<List<Cost>> = ResponseEntity.ok(costs.list(periodId).map { it.api() })

    override fun createCost(
        idempotencyKey: String,
        periodId: UUID,
        costInput: CostInput,
    ): ResponseEntity<Cost> {
        val id =
            idempotency.once(NelaPrincipal.current().accountId, idempotencyKey, "createCost") {
                costs.create(periodId, costInput.domain())
            }
        val created = costs.get(id.resourceId)
        return ResponseEntity.status(HttpStatus.CREATED).eTag(Etags.of(created.row.version)).body(created.api())
    }

    override fun getCost(costId: UUID): ResponseEntity<Cost> {
        val cost = costs.get(costId)
        return ResponseEntity.ok().eTag(Etags.of(cost.row.version)).body(cost.api())
    }

    override fun updateCost(
        ifMatch: String,
        costId: UUID,
        costInput: CostInput,
    ): ResponseEntity<Cost> {
        val cost = costs.update(costId, Etags.required(ifMatch), costInput.domain())
        return ResponseEntity.ok().eTag(Etags.of(cost.row.version)).body(cost.api())
    }

    override fun deleteCost(costId: UUID): ResponseEntity<Unit> {
        costs.delete(costId)
        return ResponseEntity.noContent().build()
    }

    private fun CostInput.domain() =
        CostData(
            category =
                de.nela.calc.model.CostCategory
                    .valueOf(category.value),
            description = description,
            supplier = supplier,
            costDate = costDate,
            amount = BigDecimal(amount),
            passableAmount = BigDecimal(passableAmount),
            labourAmount = BigDecimal(labourAmount),
            labourType =
                labourType?.let {
                    de.nela.calc.model.LabourType
                        .valueOf(it.value)
                },
            billedFrom = billedFrom,
            billedTo = billedTo,
            key =
                key?.let {
                    KeyData(
                        type =
                            de.nela.calc.model.KeyType
                                .valueOf(it.type.value),
                        name = it.name,
                        values = it.propertyValues?.mapValues { v -> BigDecimal(v.value) },
                        meterType =
                            it.meterType?.let { m ->
                                de.nela.calc.model.MeterType
                                    .valueOf(m.value)
                            },
                    )
                },
            receiptId = receiptId,
        )

    override fun confirmCost(
        ifMatch: String,
        costId: UUID,
    ): ResponseEntity<Cost> {
        val view = costs.confirm(costId, Etags.required(ifMatch))
        return ResponseEntity.ok().eTag(Etags.of(view.row.version)).body(view.api())
    }

    private fun CostView.api(): Cost {
        val d = row.data
        return Cost(
            category = CostCategory.forValue(d.category.name),
            description = d.description,
            amount = d.amount.money(),
            passableAmount = d.passableAmount.money(),
            labourAmount = d.labourAmount.money(),
            key =
                d.key?.let {
                    AllocationKey(
                        type = KeyType.forValue(it.type.name),
                        name = it.name,
                        propertyValues = it.values?.mapValues { v -> v.value.stripTrailingZeros().toPlainString() },
                        meterType =
                            it.meterType?.let { m ->
                                de.nela.contract.model.MeterType
                                    .forValue(m.name)
                            },
                    )
                },
            id = row.id,
            periodId = row.periodId,
            source = CostSource.forValue(row.source),
            version = row.version,
            hints = hints.map { CostHint(it.code, it.rule, it.message) },
            draft = row.draft,
            supplier = d.supplier,
            costDate = d.costDate,
            labourType = d.labourType?.let { LabourType.forValue(it.name) },
            billedFrom = d.billedFrom,
            billedTo = d.billedTo,
            receiptId = d.receiptId,
        )
    }
}

@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class ReceiptsController(
    private val receipts: ReceiptsService,
    private val idempotency: Idempotency,
) : ReceiptsApi {
    override fun startReceiptUpload(
        idempotencyKey: String,
        receiptUploadRequest: ReceiptUploadRequest,
    ): ResponseEntity<ReceiptUpload> {
        val principal = NelaPrincipal.current()
        var started: de.nela.costs.StartedUpload? = null
        val result =
            idempotency.once(principal.accountId, idempotencyKey, "startReceiptUpload") {
                receipts
                    .start(receiptUploadRequest.fileName, receiptUploadRequest.propertySize, receiptUploadRequest.contentType.value)
                    .also { started = it }
                    .receipt.id
            }
        // A repeated request gets the same receipt; a new link is cheap and the old one may have expired.
        val upload = started ?: receipts.resign(result.resourceId)
        return ResponseEntity.status(HttpStatus.CREATED).body(
            ReceiptUpload(
                receipt = upload.receipt.api(),
                uploadUrl = upload.presigned.url,
                uploadHeaders = upload.presigned.headers,
                expiresAt = OffsetDateTime.ofInstant(upload.presigned.expiresAt, ZoneOffset.UTC),
            ),
        )
    }

    override fun getReceipt(receiptId: UUID): ResponseEntity<Receipt> = ResponseEntity.ok(receipts.get(receiptId).api())

    override fun completeReceiptUpload(receiptId: UUID): ResponseEntity<Receipt> = ResponseEntity.ok(receipts.complete(receiptId).api())

    override fun downloadReceipt(receiptId: UUID): ResponseEntity<Problem> =
        ResponseEntity.status(HttpStatus.SEE_OTHER).location(URI.create(receipts.downloadUrl(receiptId))).build()

    private fun ReceiptRow.api() =
        Receipt(
            id = id,
            fileName = fileName,
            mediaType = mediaType,
            propertySize = size,
            state = ReceiptState.forValue(state.name),
            reason = reason,
            duplicateOf = duplicateOf,
            prefill =
                prefill?.let {
                    ReceiptPrefill(
                        format = it.format,
                        supplier = it.supplier,
                        invoiceNumber = it.invoiceNumber,
                        issueDate = it.issueDate,
                        amount = it.amount?.money(),
                        billedFrom = it.billedFrom,
                        billedTo = it.billedTo,
                        suggestedCategory = it.suggestedCategory?.let { c -> CostCategory.forValue(c.name) },
                    )
                },
        )
}

private fun BigDecimal.money(): String = setScale(2).toPlainString()
