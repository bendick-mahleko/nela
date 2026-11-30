package de.nela.periods.web

import de.nela.calc.rules.TableRuleSet
import de.nela.contract.api.PeriodsApi
import de.nela.contract.model.Period
import de.nela.contract.model.PeriodInput
import de.nela.contract.model.PeriodState
import de.nela.contract.model.RuleSetInfo
import de.nela.periods.PeriodRow
import de.nela.periods.PeriodsService
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Idempotency
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.util.UUID

@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class PeriodsController(
    private val periods: PeriodsService,
    private val idempotency: Idempotency,
) : PeriodsApi {
    override fun listRuleSets(): ResponseEntity<List<RuleSetInfo>> =
        ResponseEntity.ok(
            periods.ruleSets().map {
                RuleSetInfo(
                    version = it.version,
                    periodsEndingFrom = it.periodsEnding.start,
                    periodsEndingTo = it.periodsEnding.endInclusive,
                    reviewStatus = (it as? TableRuleSet)?.reviewStatus ?: "",
                )
            },
        )

    override fun listPeriods(propertyId: UUID): ResponseEntity<List<Period>> = ResponseEntity.ok(periods.list(propertyId).map { it.api() })

    override fun createPeriod(
        idempotencyKey: String,
        propertyId: UUID,
        periodInput: PeriodInput,
    ): ResponseEntity<Period> {
        val id =
            idempotency.once(NelaPrincipal.current().accountId, idempotencyKey, "createPeriod") {
                periods.create(propertyId, periodInput.dateFrom, periodInput.dateTo)
            }
        return ResponseEntity.status(HttpStatus.CREATED).body(periods.get(id.resourceId).api())
    }

    override fun getPeriod(periodId: UUID): ResponseEntity<Period> = ResponseEntity.ok(periods.get(periodId).api())

    private fun PeriodRow.api() =
        Period(
            id = id,
            propertyId = propertyId,
            dateFrom = range.start,
            dateTo = range.endInclusive,
            state = PeriodState.forValue(state.name),
            ruleSetVersion = ruleSetVersion,
            statementDue = statementDue,
        )
}
