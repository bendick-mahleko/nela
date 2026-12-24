package de.nela.properties

import de.nela.platform.audit.AuditableEvent
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.LocalDate
import java.util.UUID

data class PropertyData(
    val street: String,
    val postalCode: String,
    val city: String,
    val totalLivingArea: BigDecimal,
    val heatingType: String?,
    val energySource: String?,
    val heatingInstalledOn: LocalDate?,
)

data class PropertyRow(
    val id: UUID,
    val data: PropertyData,
    val version: Int,
    val unitCount: Int,
    val unitsLivingArea: BigDecimal,
) {
    /** PT-02: the units' living areas should add up to the property's total. */
    val areaDifference: BigDecimal get() = unitsLivingArea - data.totalLivingArea
}

data class UnitData(
    val name: String,
    val floor: String?,
    val livingArea: BigDecimal,
    val occupants: Int,
    val ownershipShare: BigDecimal?,
    val customKeys: Map<String, BigDecimal>,
)

data class UnitRow(
    val id: UUID,
    val propertyId: UUID,
    val data: UnitData,
    val version: Int,
)

data class PropertyDeleted(
    override val accountId: UUID,
    override val actorId: UUID,
    val propertyId: UUID,
) : AuditableEvent {
    override val action = "properties.property.deleted"
    override val details get() = mapOf("property" to propertyId.toString())
}

data class UnitDeleted(
    override val accountId: UUID,
    override val actorId: UUID,
    val unitId: UUID,
) : AuditableEvent {
    override val action = "properties.unit.deleted"
    override val details get() = mapOf("unit" to unitId.toString())
}

/** Published interface for other modules (tenancies, periods): a unit of the current account. */
interface UnitDirectory {
    /** The unit if it exists in the current account (RLS), else null. */
    fun find(unitId: UUID): UnitRow?
}

/** Published interface for other modules (periods): a property of the current account. */
interface PropertyDirectory {
    /** The property if it exists in the current account (RLS), else null. */
    fun findProperty(propertyId: UUID): PropertyRow?

    /** The property's units, oldest first. */
    fun unitsOf(propertyId: UUID): List<UnitRow>

    /** All rental units of the current account (the quantity of the per-unit licence, AC-02). */
    fun unitCount(): Int

    /** Adds a unit to the property (the CSV import of units and tenants, PT-06); returns its id. */
    fun addUnit(
        propertyId: UUID,
        data: UnitData,
    ): UUID
}

/** Properties and units (PT-01, PT-02). Runs in the request's tenant transaction; RLS scopes every query. */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class PropertiesService(
    private val repository: PropertyRepository,
    private val events: ApplicationEventPublisher,
) : UnitDirectory,
    PropertyDirectory {
    fun list(): List<PropertyRow> = repository.list()

    fun get(id: UUID): PropertyRow = repository.find(id) ?: throw notFound("PROPERTY")

    fun create(data: PropertyData): UUID = UUID.randomUUID().also { repository.insertProperty(it, NelaPrincipal.current().accountId, data) }

    fun update(
        id: UUID,
        version: Int,
        data: PropertyData,
    ): PropertyRow {
        get(id)
        if (!repository.updateProperty(id, version, data)) throw Etags.conflict()
        return get(id)
    }

    fun delete(id: UUID) {
        val property = get(id)
        if (property.unitCount > 0) throw NelaException("PROPERTY_HAS_UNITS", HttpStatus.CONFLICT, "Delete the units first.")
        repository.deleteProperty(id)
        val principal = NelaPrincipal.current()
        events.publishEvent(PropertyDeleted(principal.accountId, principal.userId, id))
    }

    fun units(propertyId: UUID): List<UnitRow> {
        get(propertyId)
        return repository.units(propertyId)
    }

    fun createUnit(
        propertyId: UUID,
        data: UnitData,
    ): UUID {
        get(propertyId)
        return UUID.randomUUID().also { repository.insertUnit(it, NelaPrincipal.current().accountId, propertyId, data) }
    }

    override fun find(unitId: UUID): UnitRow? = repository.unit(unitId)

    override fun findProperty(propertyId: UUID): PropertyRow? = repository.find(propertyId)

    override fun unitsOf(propertyId: UUID): List<UnitRow> = repository.units(propertyId)

    override fun unitCount(): Int = repository.unitCount()

    override fun addUnit(
        propertyId: UUID,
        data: UnitData,
    ): UUID = createUnit(propertyId, data)

    fun unit(unitId: UUID): UnitRow = repository.unit(unitId) ?: throw notFound("UNIT")

    fun updateUnit(
        unitId: UUID,
        version: Int,
        data: UnitData,
    ): UnitRow {
        unit(unitId)
        if (!repository.updateUnit(unitId, version, data)) throw Etags.conflict()
        return unit(unitId)
    }

    fun deleteUnit(unitId: UUID) {
        unit(unitId)
        try {
            repository.deleteUnit(unitId)
        } catch (e: DataIntegrityViolationException) {
            throw NelaException("UNIT_HAS_TENANCIES", HttpStatus.CONFLICT, "Delete the unit's tenancies first.")
        }
        val principal = NelaPrincipal.current()
        events.publishEvent(UnitDeleted(principal.accountId, principal.userId, unitId))
    }
}

@Repository
class PropertyRepository(
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
) {
    private val select =
        """
        SELECT p.*, (SELECT count(*) FROM unit u WHERE u.property_id = p.id) AS unit_count,
               (SELECT COALESCE(sum(u.living_area), 0) FROM unit u WHERE u.property_id = p.id) AS units_area
          FROM property p
        """.trimIndent()

    fun list(): List<PropertyRow> = jdbc.sql("$select ORDER BY p.created_at, p.id").query { rs, _ -> property(rs) }.list()

    fun find(id: UUID): PropertyRow? =
        jdbc
            .sql("$select WHERE p.id = :id")
            .param("id", id)
            .query { rs, _ -> property(rs) }
            .optional()
            .orElse(null)

    fun insertProperty(
        id: UUID,
        accountId: UUID,
        d: PropertyData,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO property (id, account_id, street, postal_code, city, total_living_area, heating_type, energy_source, heating_installed_on)
                VALUES (:id, :account, :street, :zip, :city, :area, :heating, :energy, :installed)
                """.trimIndent(),
            ).param("id", id)
            .param("account", accountId)
            .params(propertyParams(d))
            .update()
    }

    fun updateProperty(
        id: UUID,
        version: Int,
        d: PropertyData,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE property SET street = :street, postal_code = :zip, city = :city, total_living_area = :area,
                       heating_type = :heating, energy_source = :energy, heating_installed_on = :installed,
                       version = version + 1, updated_at = now()
                 WHERE id = :id AND version = :version
                """.trimIndent(),
            ).param("id", id)
            .param("version", version)
            .params(propertyParams(d))
            .update() == 1

    fun deleteProperty(id: UUID) {
        jdbc.sql("DELETE FROM property WHERE id = :id").param("id", id).update()
    }

    fun unitCount(): Int = jdbc.sql("SELECT count(*) FROM unit").query(Int::class.java).single()

    fun units(propertyId: UUID): List<UnitRow> =
        jdbc
            .sql("SELECT * FROM unit WHERE property_id = :p ORDER BY position, created_at")
            .param("p", propertyId)
            .query { rs, _ -> unit(rs) }
            .list()

    fun unit(id: UUID): UnitRow? =
        jdbc
            .sql("SELECT * FROM unit WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> unit(rs) }
            .optional()
            .orElse(null)

    fun insertUnit(
        id: UUID,
        accountId: UUID,
        propertyId: UUID,
        d: UnitData,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO unit (id, account_id, property_id, position, name, floor, living_area, occupants, ownership_share, custom_keys)
                VALUES (:id, :account, :p, (SELECT COALESCE(max(position), 0) + 1 FROM unit WHERE property_id = :p),
                        :name, :floor, :area, :occupants, :share, CAST(:keys AS jsonb))
                """.trimIndent(),
            ).param("id", id)
            .param("account", accountId)
            .param("p", propertyId)
            .params(unitParams(d))
            .update()
    }

    fun updateUnit(
        id: UUID,
        version: Int,
        d: UnitData,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE unit SET name = :name, floor = :floor, living_area = :area, occupants = :occupants,
                       ownership_share = :share, custom_keys = CAST(:keys AS jsonb), version = version + 1, updated_at = now()
                 WHERE id = :id AND version = :version
                """.trimIndent(),
            ).param("id", id)
            .param("version", version)
            .params(unitParams(d))
            .update() == 1

    fun deleteUnit(id: UUID) {
        jdbc.sql("DELETE FROM unit WHERE id = :id").param("id", id).update()
    }

    private fun propertyParams(d: PropertyData) =
        mapOf(
            "street" to d.street.trim(),
            "zip" to d.postalCode,
            "city" to d.city.trim(),
            "area" to d.totalLivingArea,
            "heating" to d.heatingType,
            "energy" to d.energySource,
            "installed" to d.heatingInstalledOn,
        )

    private fun unitParams(d: UnitData) =
        mapOf(
            "name" to d.name.trim(),
            "floor" to d.floor?.trim()?.takeIf { it.isNotEmpty() },
            "area" to d.livingArea,
            "occupants" to d.occupants,
            "share" to d.ownershipShare,
            "keys" to json.writeValueAsString(d.customKeys.mapValues { it.value.toPlainString() }),
        )

    private fun property(rs: ResultSet) =
        PropertyRow(
            id = rs.getObject("id", UUID::class.java),
            data =
                PropertyData(
                    street = rs.getString("street"),
                    postalCode = rs.getString("postal_code"),
                    city = rs.getString("city"),
                    totalLivingArea = rs.getBigDecimal("total_living_area"),
                    heatingType = rs.getString("heating_type"),
                    energySource = rs.getString("energy_source"),
                    heatingInstalledOn = rs.getObject("heating_installed_on", LocalDate::class.java),
                ),
            version = rs.getInt("version"),
            unitCount = rs.getInt("unit_count"),
            unitsLivingArea = rs.getBigDecimal("units_area").setScale(2),
        )

    private fun unit(rs: ResultSet): UnitRow {
        @Suppress("UNCHECKED_CAST")
        val keys = json.readValue(rs.getString("custom_keys"), Map::class.java) as Map<String, String>
        return UnitRow(
            id = rs.getObject("id", UUID::class.java),
            propertyId = rs.getObject("property_id", UUID::class.java),
            data =
                UnitData(
                    name = rs.getString("name"),
                    floor = rs.getString("floor"),
                    livingArea = rs.getBigDecimal("living_area"),
                    occupants = rs.getInt("occupants"),
                    ownershipShare = rs.getBigDecimal("ownership_share"),
                    customKeys = keys.mapValues { BigDecimal(it.value) },
                ),
            version = rs.getInt("version"),
        )
    }
}
