package de.nela.properties

import de.nela.calc.model.MeterType
import de.nela.platform.audit.AuditableEvent
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.LocalDate
import java.util.UUID

data class MeterData(
    /** Null for a building meter (e.g. the heat meter for hot water, § 9 HeizkostenV). */
    val unitId: UUID?,
    val type: MeterType,
    val label: String,
)

data class MeterRow(
    val id: UUID,
    val propertyId: UUID,
    val data: MeterData,
    val version: Int,
)

data class ReadingRow(
    val meterId: UUID,
    val readOn: LocalDate,
    val value: BigDecimal,
    val version: Int,
)

data class MeterWithReadings(
    val meter: MeterRow,
    val readings: List<ReadingRow>,
)

/** A meter or reading changed (audited without values). */
data class MeterChanged(
    override val accountId: UUID,
    override val actorId: UUID,
    val meterId: UUID,
    val change: String,
) : AuditableEvent {
    override val action = "properties.meter.$change"
    override val details get() = mapOf("meter" to meterId.toString())
}

/** Published interface for the periods module: a property's meters with all their readings (PT-05). */
interface MeterDirectory {
    fun metersOf(propertyId: UUID): List<MeterWithReadings>
}

/**
 * Meters and readings (PT-05, Release 1.1). Readings belong to the meter, not to a period: the reading
 * at the end of one period starts the next. Values are never logged.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class MetersService(
    private val repository: MeterRepository,
    private val properties: PropertyRepository,
    private val events: ApplicationEventPublisher,
) : MeterDirectory {
    fun list(propertyId: UUID): List<MeterRow> {
        properties.find(propertyId) ?: throw notFound("PROPERTY")
        return repository.forProperty(propertyId)
    }

    fun get(id: UUID): MeterRow = repository.find(id) ?: throw notFound("METER")

    fun create(
        propertyId: UUID,
        data: MeterData,
    ): UUID {
        properties.find(propertyId) ?: throw notFound("PROPERTY")
        val clean = validate(propertyId, data)
        val id = UUID.randomUUID()
        repository.insert(id, NelaPrincipal.current().accountId, propertyId, clean)
        publish(id, "created")
        return id
    }

    fun update(
        id: UUID,
        version: Int,
        data: MeterData,
    ): MeterRow {
        val current = get(id)
        val clean = validate(current.propertyId, data)
        if (!repository.update(id, version, clean)) throw Etags.conflict()
        publish(id, "changed")
        return get(id)
    }

    fun delete(id: UUID) {
        get(id)
        repository.delete(id)
        publish(id, "deleted")
    }

    fun saveReading(
        meterId: UUID,
        readOn: LocalDate,
        version: Int,
        value: BigDecimal,
    ): ReadingRow {
        get(meterId)
        if (value.signum() < 0) invalid("METER_READING_INVALID", "A meter reading can't be negative.")
        val saved =
            if (version == 0) {
                repository.insertReading(NelaPrincipal.current().accountId, meterId, readOn, value)
            } else {
                repository.updateReading(meterId, readOn, version, value)
            }
        if (!saved) throw Etags.conflict()
        publish(meterId, "reading-saved")
        return repository.reading(meterId, readOn)!!
    }

    fun deleteReading(
        meterId: UUID,
        readOn: LocalDate,
    ) {
        get(meterId)
        repository.deleteReading(meterId, readOn)
        publish(meterId, "reading-deleted")
    }

    override fun metersOf(propertyId: UUID): List<MeterWithReadings> {
        val readings = repository.readingsOfProperty(propertyId).groupBy { it.meterId }
        return repository.forProperty(propertyId).map { MeterWithReadings(it, readings[it.id].orEmpty()) }
    }

    private fun validate(
        propertyId: UUID,
        data: MeterData,
    ): MeterData {
        val label = data.label.trim()
        if (label.isEmpty()) invalid("METER_LABEL_REQUIRED", "Please name the meter, e.g. its room or number.")
        if (data.unitId != null && properties.unit(data.unitId)?.propertyId != propertyId) {
            invalid("METER_UNKNOWN_UNIT", "The unit isn't part of this property.")
        }
        return data.copy(label = label)
    }

    private fun publish(
        id: UUID,
        change: String,
    ) {
        val principal = NelaPrincipal.current()
        events.publishEvent(MeterChanged(principal.accountId, principal.userId, id, change))
    }

    private fun invalid(
        code: String,
        detail: String,
    ): Nothing = throw NelaException(code, HttpStatus.BAD_REQUEST, detail)
}

@Repository
class MeterRepository(
    private val jdbc: JdbcClient,
) {
    fun forProperty(propertyId: UUID): List<MeterRow> =
        jdbc
            .sql(
                """
                SELECT m.* FROM meter m LEFT JOIN unit u ON u.id = m.unit_id
                 WHERE m.property_id = :p ORDER BY (m.unit_id IS NOT NULL), u.created_at, m.label, m.id
                """.trimIndent(),
            ).param("p", propertyId)
            .query { rs, _ -> meter(rs) }
            .list()

    fun find(id: UUID): MeterRow? =
        jdbc
            .sql("SELECT * FROM meter WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> meter(rs) }
            .optional()
            .orElse(null)

    fun insert(
        id: UUID,
        accountId: UUID,
        propertyId: UUID,
        d: MeterData,
    ) {
        jdbc
            .sql("INSERT INTO meter (id, account_id, property_id, unit_id, type, label) VALUES (:id, :a, :p, :u, :type, :label)")
            .param("id", id)
            .param("a", accountId)
            .param("p", propertyId)
            .param("u", d.unitId)
            .param("type", d.type.name)
            .param("label", d.label)
            .update()
    }

    fun update(
        id: UUID,
        version: Int,
        d: MeterData,
    ): Boolean =
        jdbc
            .sql("UPDATE meter SET unit_id = :u, type = :type, label = :label, version = version + 1 WHERE id = :id AND version = :v")
            .param("id", id)
            .param("v", version)
            .param("u", d.unitId)
            .param("type", d.type.name)
            .param("label", d.label)
            .update() == 1

    fun delete(id: UUID) {
        jdbc.sql("DELETE FROM meter WHERE id = :id").param("id", id).update()
    }

    fun readingsOfProperty(propertyId: UUID): List<ReadingRow> =
        jdbc
            .sql(
                "SELECT r.* FROM meter_reading r JOIN meter m ON m.id = r.meter_id WHERE m.property_id = :p ORDER BY r.meter_id, r.read_on",
            ).param("p", propertyId)
            .query { rs, _ -> reading(rs) }
            .list()

    fun reading(
        meterId: UUID,
        readOn: LocalDate,
    ): ReadingRow? =
        jdbc
            .sql("SELECT * FROM meter_reading WHERE meter_id = :m AND read_on = :d")
            .param("m", meterId)
            .param("d", readOn)
            .query { rs, _ -> reading(rs) }
            .optional()
            .orElse(null)

    fun insertReading(
        accountId: UUID,
        meterId: UUID,
        readOn: LocalDate,
        value: BigDecimal,
    ): Boolean =
        jdbc
            .sql(
                """
                INSERT INTO meter_reading (account_id, meter_id, read_on, value) VALUES (:a, :m, :d, :v)
                ON CONFLICT (meter_id, read_on) DO NOTHING
                """.trimIndent(),
            ).param("a", accountId)
            .param("m", meterId)
            .param("d", readOn)
            .param("v", value)
            .update() == 1

    fun updateReading(
        meterId: UUID,
        readOn: LocalDate,
        version: Int,
        value: BigDecimal,
    ): Boolean =
        jdbc
            .sql(
                """
                UPDATE meter_reading SET value = :v, version = version + 1, updated_at = now()
                 WHERE meter_id = :m AND read_on = :d AND version = :version
                """.trimIndent(),
            ).param("m", meterId)
            .param("d", readOn)
            .param("version", version)
            .param("v", value)
            .update() == 1

    fun deleteReading(
        meterId: UUID,
        readOn: LocalDate,
    ) {
        jdbc
            .sql("DELETE FROM meter_reading WHERE meter_id = :m AND read_on = :d")
            .param("m", meterId)
            .param("d", readOn)
            .update()
    }

    private fun meter(rs: ResultSet) =
        MeterRow(
            id = rs.getObject("id", UUID::class.java),
            propertyId = rs.getObject("property_id", UUID::class.java),
            data =
                MeterData(
                    unitId = rs.getObject("unit_id", UUID::class.java),
                    type = MeterType.valueOf(rs.getString("type")),
                    label = rs.getString("label"),
                ),
            version = rs.getInt("version"),
        )

    private fun reading(rs: ResultSet) =
        ReadingRow(
            meterId = rs.getObject("meter_id", UUID::class.java),
            readOn = rs.getObject("read_on", LocalDate::class.java),
            value = rs.getBigDecimal("value").stripTrailingZeros().let { if (it.scale() < 0) it.setScale(0) else it },
            version = rs.getInt("version"),
        )
}
