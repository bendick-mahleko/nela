package de.nela.tenancies.web

import de.nela.contract.api.TenanciesApi
import de.nela.contract.model.CostCategory
import de.nela.contract.model.Prepayment
import de.nela.contract.model.Tenancy
import de.nela.contract.model.TenancyInput
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.Idempotency
import de.nela.tenancies.PrepaymentData
import de.nela.tenancies.TenanciesService
import de.nela.tenancies.TenancyData
import de.nela.tenancies.TenancyRow
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.util.UUID

@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class TenanciesController(
    private val tenancies: TenanciesService,
    private val idempotency: Idempotency,
    private val clock: java.time.Clock,
) : TenanciesApi {
    override fun listTenancies(unitId: UUID): ResponseEntity<List<Tenancy>> = ResponseEntity.ok(tenancies.list(unitId).map { it.api() })

    override fun createTenancy(
        idempotencyKey: String,
        unitId: UUID,
        tenancyInput: TenancyInput,
    ): ResponseEntity<Tenancy> {
        val id =
            idempotency.once(NelaPrincipal.current().accountId, idempotencyKey, "createTenancy") {
                tenancies.create(unitId, tenancyInput.domain())
            }
        val created = tenancies.get(id.resourceId)
        return ResponseEntity.status(HttpStatus.CREATED).eTag(Etags.of(created.version)).body(created.api())
    }

    override fun getTenancy(tenancyId: UUID): ResponseEntity<Tenancy> {
        val tenancy = tenancies.get(tenancyId)
        return ResponseEntity.ok().eTag(Etags.of(tenancy.version)).body(tenancy.api())
    }

    override fun updateTenancy(
        ifMatch: String,
        tenancyId: UUID,
        tenancyInput: TenancyInput,
    ): ResponseEntity<Tenancy> {
        val tenancy = tenancies.update(tenancyId, Etags.required(ifMatch), tenancyInput.domain())
        return ResponseEntity.ok().eTag(Etags.of(tenancy.version)).body(tenancy.api())
    }

    override fun anonymiseTenancy(tenancyId: UUID): ResponseEntity<Tenancy> {
        val tenancy = tenancies.anonymise(tenancyId, java.time.LocalDate.now(clock.withZone(java.time.ZoneId.of("Europe/Berlin"))))
        return ResponseEntity.ok().eTag(Etags.of(tenancy.version)).body(tenancy.api())
    }

    override fun deleteTenancy(tenancyId: UUID): ResponseEntity<Unit> {
        tenancies.delete(tenancyId)
        return ResponseEntity.noContent().build()
    }

    private fun TenancyInput.domain() =
        TenancyData(
            tenantNames = tenantNames,
            correspondenceAddress = correspondenceAddress,
            email = email,
            startDate = startDate,
            endDate = endDate,
            occupants = occupants,
            prepayments = prepayments.map { PrepaymentData(it.validFrom, BigDecimal(it.operatingCosts), BigDecimal(it.heating)) },
            agreedItems = agreedItems?.map { it.value }?.toSet(),
        )

    private fun TenancyRow.api() =
        Tenancy(
            tenantNames = data.tenantNames,
            startDate = data.startDate,
            prepayments =
                data.prepayments.map {
                    Prepayment(it.validFrom, it.operatingCosts.setScale(2).toPlainString(), it.heating.setScale(2).toPlainString())
                },
            id = id,
            unitId = unitId,
            version = version,
            correspondenceAddress = data.correspondenceAddress,
            email = data.email,
            endDate = data.endDate,
            occupants = data.occupants,
            agreedItems = data.agreedItems?.sorted()?.map { CostCategory.forValue(it) },
        )
}
