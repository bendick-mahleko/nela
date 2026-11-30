package de.nela.properties.web

import de.nela.contract.api.PropertiesApi
import de.nela.contract.model.AreaCheck
import de.nela.contract.model.AreaCheckStatus
import de.nela.contract.model.EnergySource
import de.nela.contract.model.HeatingType
import de.nela.contract.model.Property
import de.nela.contract.model.PropertyInput
import de.nela.contract.model.RentalUnit
import de.nela.contract.model.RentalUnitInput
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.Idempotency
import de.nela.properties.PropertiesService
import de.nela.properties.PropertyData
import de.nela.properties.PropertyRow
import de.nela.properties.UnitData
import de.nela.properties.UnitRow
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.annotation.RestController
import java.math.BigDecimal
import java.util.UUID

@RestController
@Profile(RuntimeInstance.PROFILE_API)
internal class PropertiesController(
    private val properties: PropertiesService,
    private val idempotency: Idempotency,
) : PropertiesApi {
    override fun listProperties(): ResponseEntity<List<Property>> = ResponseEntity.ok(properties.list().map { it.api() })

    override fun createProperty(
        idempotencyKey: String,
        propertyInput: PropertyInput,
    ): ResponseEntity<Property> {
        val id =
            idempotency.once(
                NelaPrincipal.current().accountId,
                idempotencyKey,
                "createProperty",
            ) { properties.create(propertyInput.domain()) }
        val created = properties.get(id.resourceId)
        return ResponseEntity.status(HttpStatus.CREATED).eTag(Etags.of(created.version)).body(created.api())
    }

    override fun getProperty(propertyId: UUID): ResponseEntity<Property> {
        val property = properties.get(propertyId)
        return ResponseEntity.ok().eTag(Etags.of(property.version)).body(property.api())
    }

    override fun updateProperty(
        ifMatch: String,
        propertyId: UUID,
        propertyInput: PropertyInput,
    ): ResponseEntity<Property> {
        val property = properties.update(propertyId, Etags.required(ifMatch), propertyInput.domain())
        return ResponseEntity.ok().eTag(Etags.of(property.version)).body(property.api())
    }

    override fun deleteProperty(propertyId: UUID): ResponseEntity<Unit> {
        properties.delete(propertyId)
        return ResponseEntity.noContent().build()
    }

    override fun listUnits(propertyId: UUID): ResponseEntity<List<RentalUnit>> =
        ResponseEntity.ok(
            properties.units(propertyId).map {
                it.api()
            },
        )

    override fun createUnit(
        idempotencyKey: String,
        propertyId: UUID,
        rentalUnitInput: RentalUnitInput,
    ): ResponseEntity<RentalUnit> {
        val id =
            idempotency.once(NelaPrincipal.current().accountId, idempotencyKey, "createUnit") {
                properties.createUnit(propertyId, rentalUnitInput.domain())
            }
        val created = properties.unit(id.resourceId)
        return ResponseEntity.status(HttpStatus.CREATED).eTag(Etags.of(created.version)).body(created.api())
    }

    override fun updateUnit(
        ifMatch: String,
        unitId: UUID,
        rentalUnitInput: RentalUnitInput,
    ): ResponseEntity<RentalUnit> {
        val unit = properties.updateUnit(unitId, Etags.required(ifMatch), rentalUnitInput.domain())
        return ResponseEntity.ok().eTag(Etags.of(unit.version)).body(unit.api())
    }

    override fun deleteUnit(unitId: UUID): ResponseEntity<Unit> {
        properties.deleteUnit(unitId)
        return ResponseEntity.noContent().build()
    }

    private fun PropertyInput.domain() =
        PropertyData(street, postalCode, city, BigDecimal(totalLivingArea), heatingType?.value, energySource?.value, heatingInstalledOn)

    private fun RentalUnitInput.domain() =
        UnitData(
            name,
            floor,
            BigDecimal(livingArea),
            occupants,
            ownershipShare?.let(::BigDecimal),
            customKeys.orEmpty().mapValues {
                BigDecimal(it.value)
            },
        )

    private fun PropertyRow.api() =
        Property(
            street = data.street,
            postalCode = data.postalCode,
            city = data.city,
            totalLivingArea = data.totalLivingArea.setScale(2).toPlainString(),
            id = id,
            version = version,
            unitCount = unitCount,
            areaCheck =
                AreaCheck(
                    unitsLivingArea = unitsLivingArea.toPlainString(),
                    difference = areaDifference.setScale(2).toPlainString(),
                    status = if (areaDifference.signum() == 0) AreaCheckStatus.OK else AreaCheckStatus.MISMATCH,
                ),
            heatingType = data.heatingType?.let(HeatingType::forValue),
            energySource = data.energySource?.let(EnergySource::forValue),
            heatingInstalledOn = data.heatingInstalledOn,
        )

    private fun UnitRow.api() =
        RentalUnit(
            name = data.name,
            livingArea = data.livingArea.setScale(2).toPlainString(),
            occupants = data.occupants,
            id = id,
            propertyId = propertyId,
            version = version,
            floor = data.floor,
            ownershipShare = data.ownershipShare?.stripTrailingZeros()?.toPlainString(),
            customKeys = data.customKeys.mapValues { it.value.stripTrailingZeros().toPlainString() }.takeIf { it.isNotEmpty() },
        )
}
