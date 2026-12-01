package de.nela.properties.web

import de.nela.contract.api.PropertiesApi
import de.nela.contract.model.AreaCheck
import de.nela.contract.model.AreaCheckStatus
import de.nela.contract.model.EnergySource
import de.nela.contract.model.HeatingType
import de.nela.contract.model.Meter
import de.nela.contract.model.MeterInput
import de.nela.contract.model.MeterReading
import de.nela.contract.model.MeterReadingInput
import de.nela.contract.model.MeterType
import de.nela.contract.model.Property
import de.nela.contract.model.PropertyInput
import de.nela.contract.model.RentalUnit
import de.nela.contract.model.RentalUnitInput
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.Idempotency
import de.nela.properties.MeterData
import de.nela.properties.MeterRow
import de.nela.properties.MetersService
import de.nela.properties.PropertiesService
import de.nela.properties.PropertyData
import de.nela.properties.PropertyRow
import de.nela.properties.ReadingRow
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
    private val meters: MetersService,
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

    override fun listMeters(propertyId: UUID): ResponseEntity<List<Meter>> = ResponseEntity.ok(meters.list(propertyId).map { it.api() })

    override fun createMeter(
        idempotencyKey: String,
        propertyId: UUID,
        meterInput: MeterInput,
    ): ResponseEntity<Meter> {
        val id =
            idempotency.once(NelaPrincipal.current().accountId, idempotencyKey, "createMeter") {
                meters.create(propertyId, meterInput.domain())
            }
        val created = meters.get(id.resourceId)
        return ResponseEntity.status(HttpStatus.CREATED).eTag(Etags.of(created.version)).body(created.api())
    }

    override fun updateMeter(
        ifMatch: String,
        meterId: UUID,
        meterInput: MeterInput,
    ): ResponseEntity<Meter> {
        val meter = meters.update(meterId, Etags.required(ifMatch), meterInput.domain())
        return ResponseEntity.ok().eTag(Etags.of(meter.version)).body(meter.api())
    }

    override fun deleteMeter(meterId: UUID): ResponseEntity<Unit> {
        meters.delete(meterId)
        return ResponseEntity.noContent().build()
    }

    override fun saveMeterReading(
        ifMatch: String,
        meterId: UUID,
        readOn: java.time.LocalDate,
        meterReadingInput: MeterReadingInput,
    ): ResponseEntity<MeterReading> {
        val reading = meters.saveReading(meterId, readOn, Etags.required(ifMatch), BigDecimal(meterReadingInput.value))
        return ResponseEntity.ok().eTag(Etags.of(reading.version)).body(reading.api())
    }

    override fun deleteMeterReading(
        meterId: UUID,
        readOn: java.time.LocalDate,
    ): ResponseEntity<Unit> {
        meters.deleteReading(meterId, readOn)
        return ResponseEntity.noContent().build()
    }

    private fun MeterInput.domain() =
        MeterData(
            unitId,
            de.nela.calc.model.MeterType
                .valueOf(type.value),
            label,
        )

    private fun MeterRow.api() =
        Meter(
            type = MeterType.forValue(data.type.name),
            label = data.label,
            id = id,
            propertyId = propertyId,
            version = version,
            unitId = data.unitId,
        )

    private fun ReadingRow.api() = MeterReading(readOn, value.toPlainString(), version)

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
