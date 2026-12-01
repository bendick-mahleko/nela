package de.nela.periods.web

import de.nela.calc.rules.TableRuleSet
import de.nela.contract.api.PeriodsApi
import de.nela.contract.model.Acknowledgement
import de.nela.contract.model.Calculation
import de.nela.contract.model.ConsumerInfo
import de.nela.contract.model.HeatingImport
import de.nela.contract.model.HeatingImportError
import de.nela.contract.model.HeatingResultEntry
import de.nela.contract.model.HeatingResults
import de.nela.contract.model.Period
import de.nela.contract.model.PeriodInput
import de.nela.contract.model.PeriodSettings
import de.nela.contract.model.PeriodState
import de.nela.contract.model.RuleSetInfo
import de.nela.periods.CalculationService
import de.nela.periods.CalculationView
import de.nela.periods.HeatingData
import de.nela.periods.HeatingLine
import de.nela.periods.HeatingService
import de.nela.periods.PeriodRow
import de.nela.periods.PeriodsService
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.Idempotency
import org.springframework.context.annotation.Profile
import org.springframework.http.ContentDisposition
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.nio.charset.StandardCharsets
import java.util.UUID

@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class PeriodsController(
    private val periods: PeriodsService,
    private val calculation: CalculationService,
    private val heating: HeatingService,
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
        val created = periods.get(id.resourceId)
        return ResponseEntity.status(HttpStatus.CREATED).eTag(Etags.of(created.version)).body(created.api())
    }

    override fun startNextPeriod(
        idempotencyKey: String,
        periodId: UUID,
    ): ResponseEntity<Period> {
        val id = idempotency.once(NelaPrincipal.current().accountId, idempotencyKey, "startNextPeriod") { periods.startNext(periodId) }
        val created = periods.get(id.resourceId)
        return ResponseEntity.status(HttpStatus.CREATED).eTag(Etags.of(created.version)).body(created.api())
    }

    override fun getPeriod(periodId: UUID): ResponseEntity<Period> =
        periods.get(periodId).let {
            ResponseEntity.ok().eTag(Etags.of(it.version)).body(it.api())
        }

    override fun updatePeriodSettings(
        ifMatch: String,
        periodId: UUID,
        periodSettings: PeriodSettings,
    ): ResponseEntity<Period> {
        val updated =
            periods.updateSettings(
                periodId,
                Etags.required(ifMatch),
                de.nela.periods.PeriodSettings(
                    co2Cost = periodSettings.co2Cost?.let(::BigDecimal),
                    co2EmissionsKg = periodSettings.co2EmissionsKg?.let(::BigDecimal),
                    surchargePercent = BigDecimal(periodSettings.surchargePercent),
                ),
            )
        return ResponseEntity.ok().eTag(Etags.of(updated.version)).body(updated.api())
    }

    override fun listConsumers(periodId: UUID): ResponseEntity<List<ConsumerInfo>> =
        ResponseEntity.ok(
            calculation.consumers(periodId).map {
                ConsumerInfo(
                    consumer = it.consumer,
                    unitId = it.unit.id,
                    unitName = it.unit.data.name,
                    from = it.range.start,
                    to = it.range.endInclusive,
                    tenancyId = it.tenancy?.id,
                    tenantNames = it.tenancy?.data?.tenantNames,
                )
            },
        )

    override fun getHeating(periodId: UUID): ResponseEntity<HeatingResults> {
        val (period, data) = heating.get(periodId)
        return ResponseEntity.ok().eTag(Etags.of(period.version)).body(data.api())
    }

    override fun saveHeating(
        ifMatch: String,
        periodId: UUID,
        heatingResults: HeatingResults,
    ): ResponseEntity<HeatingResults> {
        val data =
            HeatingData(
                heatingResults.provider,
                heatingResults.results.map { HeatingLine(it.unitId, it.tenancyId, BigDecimal(it.heating), BigDecimal(it.hotWater)) },
            )
        val (period, saved) = heating.save(periodId, Etags.required(ifMatch), data)
        return ResponseEntity.ok().eTag(Etags.of(period.version)).body(saved.api())
    }

    override fun heatingTemplate(periodId: UUID): ResponseEntity<String> =
        ResponseEntity
            .ok()
            .contentType(MediaType("text", "csv", StandardCharsets.UTF_8))
            .header(
                HttpHeaders.CONTENT_DISPOSITION,
                ContentDisposition
                    .attachment()
                    .filename("heizkosten-vorlage.csv")
                    .build()
                    .toString(),
            ).body(heating.template(periodId))

    override fun importHeating(
        periodId: UUID,
        body: String,
    ): ResponseEntity<HeatingImport> {
        val result = heating.import(periodId, body)
        return ResponseEntity.ok(
            HeatingImport(
                results = result.lines.map { it.api() },
                errors = result.errors.map { HeatingImportError(it.line, it.code) },
                provider = result.provider,
            ),
        )
    }

    override fun getCalculation(periodId: UUID): ResponseEntity<Calculation> =
        ResponseEntity.ok(CalculationView.api(calculation.calculate(periodId)))

    override fun acknowledgeHint(
        periodId: UUID,
        acknowledgement: Acknowledgement,
    ): ResponseEntity<Unit> {
        calculation.acknowledge(periodId, acknowledgement.code, acknowledgement.subject)
        return ResponseEntity.noContent().build()
    }

    override fun withdrawAcknowledgement(
        code: String,
        periodId: UUID,
        subject: String?,
    ): ResponseEntity<Unit> {
        calculation.withdraw(periodId, code, subject)
        return ResponseEntity.noContent().build()
    }

    private fun HeatingData.api() = HeatingResults(results = lines.map { it.api() }, provider = provider)

    private fun HeatingLine.api() = HeatingResultEntry(unitId, CalculationView.money(heating), CalculationView.money(hotWater), tenancyId)

    private fun PeriodRow.api() =
        Period(
            id = id,
            propertyId = propertyId,
            dateFrom = range.start,
            dateTo = range.endInclusive,
            state = PeriodState.forValue(state.name),
            ruleSetVersion = ruleSetVersion,
            statementDue = statementDue,
            version = version,
            surchargePercent = CalculationView.money(settings.surchargePercent),
            co2Cost = settings.co2Cost?.let(CalculationView::money),
            co2EmissionsKg = settings.co2EmissionsKg?.let(CalculationView::money),
            keyDefaults =
                keyDefaults.takeIf { it.isNotEmpty() }?.mapValues { (_, k) ->
                    de.nela.contract.model.AllocationKey(
                        de.nela.contract.model.KeyType
                            .forValue(k.type),
                        k.name,
                    )
                },
        )
}
