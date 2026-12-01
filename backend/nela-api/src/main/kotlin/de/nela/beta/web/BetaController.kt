package de.nela.beta.web

import de.nela.beta.BetaProperties
import de.nela.beta.ComparisonData
import de.nela.beta.ComparisonLine
import de.nela.beta.ComparisonService
import de.nela.beta.FeedbackData
import de.nela.beta.FeedbackService
import de.nela.contract.api.BetaApi
import de.nela.contract.model.BetaStatus
import de.nela.contract.model.ComparisonInput
import de.nela.contract.model.ComparisonRow
import de.nela.contract.model.ComparisonStatus
import de.nela.contract.model.FeedbackInput
import de.nela.periods.CalculationView
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.Idempotency
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.util.UUID

@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class BetaController(
    private val props: BetaProperties,
    private val comparisons: ComparisonService,
    private val feedback: FeedbackService,
    private val idempotency: Idempotency,
) : BetaApi {
    override fun getBetaStatus(): ResponseEntity<BetaStatus> = ResponseEntity.ok(BetaStatus(props.enabled))

    override fun getComparison(periodId: UUID): ResponseEntity<List<ComparisonRow>> =
        ResponseEntity.ok(
            comparisons.list(periodId).map {
                it.api()
            },
        )

    override fun saveComparison(
        ifMatch: String,
        periodId: UUID,
        tenancyId: UUID,
        comparisonInput: ComparisonInput,
    ): ResponseEntity<ComparisonRow> {
        val line =
            comparisons.save(
                periodId,
                tenancyId,
                Etags.required(ifMatch),
                ComparisonData(
                    comparisonInput.originalTotal?.let(::BigDecimal),
                    comparisonInput.originalBalance?.let(::BigDecimal),
                    comparisonInput.explanation,
                ),
            )
        return ResponseEntity.ok().eTag(Etags.of(line.stored?.version ?: 0)).body(line.api())
    }

    override fun sendFeedback(
        idempotencyKey: String,
        feedbackInput: FeedbackInput,
    ): ResponseEntity<Unit> {
        val f = feedbackInput
        idempotency.once(NelaPrincipal.current().accountId, idempotencyKey, "sendFeedback") {
            feedback.send(FeedbackData(f.topic.value, f.message, f.page, f.priceOpinion?.let(::BigDecimal), f.traceAppendixWanted))
        }
        return ResponseEntity.status(HttpStatus.CREATED).build()
    }

    private fun ComparisonLine.api() =
        ComparisonRow(
            tenancyId = tenancyId,
            unitName = unitName,
            tenantNames = tenantNames,
            nelaTotal = CalculationView.money(nelaTotal),
            nelaBalance = CalculationView.money(nelaBalance),
            status = ComparisonStatus.forValue(status.name),
            version = stored?.version ?: 0,
            originalTotal = stored?.data?.originalTotal?.let(CalculationView::money),
            originalBalance = stored?.data?.originalBalance?.let(CalculationView::money),
            totalDifference = totalDifference?.let(CalculationView::money),
            balanceDifference = balanceDifference?.let(CalculationView::money),
            explanation = stored?.data?.explanation,
        )
}
