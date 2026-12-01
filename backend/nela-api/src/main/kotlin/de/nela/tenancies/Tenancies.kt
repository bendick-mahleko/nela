package de.nela.tenancies

import de.nela.platform.audit.AuditableEvent
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import de.nela.properties.UnitDirectory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.sql.ResultSet
import java.time.LocalDate
import java.util.UUID

data class PrepaymentData(
    val validFrom: LocalDate,
    val operatingCosts: BigDecimal,
    val heating: BigDecimal,
)

data class TenancyData(
    val tenantNames: List<String>,
    val correspondenceAddress: String?,
    val email: String?,
    val startDate: LocalDate,
    val endDate: LocalDate?,
    val occupants: Int?,
    val prepayments: List<PrepaymentData>,
    /** Cost categories (nela-calc CostCategory names) the lease allows; null = all (PT-04). */
    val agreedItems: Set<String>?,
)

data class TenancyRow(
    val id: UUID,
    val unitId: UUID,
    val data: TenancyData,
    val version: Int,
)

/** Design §3: published when a tenancy is created, changed or deleted (audited; periods react later). */
data class TenancyChanged(
    override val accountId: UUID,
    override val actorId: UUID,
    val tenancyId: UUID,
    val change: String,
) : AuditableEvent {
    override val action = "tenancies.tenancy.$change"
    override val details get() = mapOf("tenancy" to tenancyId.toString())
}

/** Published interface for the periods module: the tenancies of a unit of the current account. */
interface TenancyDirectory {
    /** The unit's tenancies by start date, with their prepayments (RLS scopes the query). */
    fun tenanciesOf(unitId: UUID): List<TenancyRow>
}

/** Tenancies, prepayments and agreed cost items (PT-03, PT-04). Runs in the request's tenant transaction. */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class TenanciesService(
    private val repository: TenancyRepository,
    private val units: UnitDirectory,
    private val events: ApplicationEventPublisher,
) : TenancyDirectory {
    override fun tenanciesOf(unitId: UUID): List<TenancyRow> = repository.forUnit(unitId)

    fun list(unitId: UUID): List<TenancyRow> {
        units.find(unitId) ?: throw notFound("UNIT")
        return repository.forUnit(unitId)
    }

    fun get(id: UUID): TenancyRow = repository.find(id) ?: throw notFound("TENANCY")

    fun create(
        unitId: UUID,
        data: TenancyData,
    ): UUID {
        units.find(unitId) ?: throw notFound("UNIT")
        validate(data)
        checkOverlap(unitId, data, ignore = null)
        val id = UUID.randomUUID()
        guardOverlap { repository.insert(id, NelaPrincipal.current().accountId, unitId, data) }
        publish(id, "created")
        return id
    }

    fun update(
        id: UUID,
        version: Int,
        data: TenancyData,
    ): TenancyRow {
        val current = get(id)
        validate(data)
        checkOverlap(current.unitId, data, ignore = id)
        guardOverlap { if (!repository.update(id, version, NelaPrincipal.current().accountId, data)) throw Etags.conflict() }
        publish(id, "changed")
        return get(id)
    }

    fun delete(id: UUID) {
        get(id)
        repository.delete(id)
        publish(id, "deleted")
    }

    /**
     * AC-03 helper for the landlord's GDPR duties: removes names, address and email of an ended tenancy.
     * Finalised statements keep theirs, as the landlord must keep them for the retention period.
     */
    fun anonymise(
        id: UUID,
        today: java.time.LocalDate,
    ): TenancyRow {
        val tenancy = get(id)
        val end = tenancy.data.endDate
        if (end == null || !end.isBefore(today)) {
            throw NelaException("TENANCY_RUNNING", HttpStatus.CONFLICT, "Only an ended tenancy can be anonymised.")
        }
        repository.anonymise(id)
        publish(id, "anonymised")
        return get(id)
    }

    private fun validate(data: TenancyData) {
        if (data.tenantNames.none { it.isNotBlank() }) invalid("TENANT_NAME_REQUIRED", "Please enter at least one tenant name.")
        if (data.endDate != null &&
            data.endDate.isBefore(data.startDate)
        ) {
            invalid("TENANCY_ENDS_BEFORE_START", "The tenancy can't end before it starts.")
        }
        if (data.prepayments
                .map { it.validFrom }
                .toSet()
                .size != data.prepayments.size
        ) {
            invalid("PREPAYMENT_DATES_DUPLICATE", "Two prepayment entries can't start on the same day.")
        }
        val unknown = data.agreedItems.orEmpty() - KNOWN_CATEGORIES
        if (unknown.isNotEmpty()) invalid("UNKNOWN_COST_CATEGORY", "Unknown cost categories: ${unknown.sorted()}")
    }

    /** PT-03: tenancies in one unit may follow each other but never overlap (also a DB constraint). */
    private fun checkOverlap(
        unitId: UUID,
        data: TenancyData,
        ignore: UUID?,
    ) {
        val clash =
            repository.forUnit(unitId).firstOrNull { other ->
                other.id != ignore &&
                    !data.startDate.isAfter(other.data.endDate ?: LocalDate.MAX) &&
                    !other.data.startDate.isAfter(data.endDate ?: LocalDate.MAX)
            }
        if (clash != null) {
            throw NelaException(
                "TENANCY_OVERLAP",
                HttpStatus.CONFLICT,
                "This tenancy overlaps with the tenancy of ${clash.data.tenantNames.first()} (from ${clash.data.startDate}).",
            )
        }
    }

    /** A concurrent request can still slip past the check above; the exclusion constraint catches it. */
    private fun guardOverlap(block: () -> Unit) {
        try {
            block()
        } catch (e: DataIntegrityViolationException) {
            if (e.message?.contains("tenancy_no_overlap") == true) {
                throw NelaException("TENANCY_OVERLAP", HttpStatus.CONFLICT, "This tenancy overlaps with another tenancy of the unit.")
            }
            throw e
        }
    }

    private fun publish(
        id: UUID,
        change: String,
    ) {
        val principal = NelaPrincipal.current()
        events.publishEvent(TenancyChanged(principal.accountId, principal.userId, id, change))
    }

    private fun invalid(
        code: String,
        detail: String,
    ): Nothing = throw NelaException(code, HttpStatus.BAD_REQUEST, detail)

    companion object {
        /** The engine's categories are the source of truth for agreed items. */
        val KNOWN_CATEGORIES: Set<String> =
            de.nela.calc.model.CostCategory.entries
                .map { it.name }
                .toSet()
    }
}

@Repository
class TenancyRepository(
    private val jdbc: JdbcClient,
) {
    /** A unit has at most a handful of tenancies, so one query per tenancy is fine. */
    fun forUnit(unitId: UUID): List<TenancyRow> =
        jdbc
            .sql("SELECT id FROM tenancy WHERE unit_id = :u ORDER BY start_date, id")
            .param("u", unitId)
            .query(UUID::class.java)
            .list()
            .mapNotNull { id -> id?.let(::find) }

    fun find(id: UUID): TenancyRow? {
        val prepayments =
            jdbc
                .sql("SELECT valid_from, operating_costs, heating FROM prepayment WHERE tenancy_id = :id ORDER BY valid_from")
                .param("id", id)
                .query {
                    rs,
                    _,
                    ->
                    PrepaymentData(
                        rs.getObject("valid_from", LocalDate::class.java),
                        rs.getBigDecimal("operating_costs"),
                        rs.getBigDecimal("heating"),
                    )
                }.list()
        return jdbc
            .sql("SELECT * FROM tenancy WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> row(rs, prepayments) }
            .optional()
            .orElse(null)
    }

    fun insert(
        id: UUID,
        accountId: UUID,
        unitId: UUID,
        d: TenancyData,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO tenancy (id, account_id, unit_id, tenant_names, correspondence_address, email, start_date, end_date, occupants, agreed_items)
                VALUES (:id, :account, :unit, :names, :address, :email, :start, :end, :occupants, :agreed)
                """.trimIndent(),
            ).param("id", id)
            .param("account", accountId)
            .param("unit", unitId)
            .params(params(d))
            .update()
        replacePrepayments(id, accountId, d.prepayments)
    }

    fun update(
        id: UUID,
        version: Int,
        accountId: UUID,
        d: TenancyData,
    ): Boolean {
        val updated =
            jdbc
                .sql(
                    """
                    UPDATE tenancy SET tenant_names = :names, correspondence_address = :address, email = :email,
                           start_date = :start, end_date = :end, occupants = :occupants, agreed_items = :agreed,
                           version = version + 1, updated_at = now()
                     WHERE id = :id AND version = :version
                    """.trimIndent(),
                ).param("id", id)
                .param("version", version)
                .params(params(d))
                .update() == 1
        if (updated) replacePrepayments(id, accountId, d.prepayments)
        return updated
    }

    fun delete(id: UUID) {
        jdbc.sql("DELETE FROM tenancy WHERE id = :id").param("id", id).update()
    }

    fun anonymise(id: UUID) {
        jdbc
            .sql(
                "UPDATE tenancy SET tenant_names = ARRAY['Ehemalige Mieter'], correspondence_address = NULL, email = NULL, " +
                    "version = version + 1, updated_at = now() WHERE id = :id",
            ).param("id", id)
            .update()
    }

    private fun replacePrepayments(
        tenancyId: UUID,
        accountId: UUID,
        prepayments: List<PrepaymentData>,
    ) {
        jdbc.sql("DELETE FROM prepayment WHERE tenancy_id = :t").param("t", tenancyId).update()
        prepayments.forEach {
            jdbc
                .sql(
                    "INSERT INTO prepayment (account_id, tenancy_id, valid_from, operating_costs, heating) VALUES (:a, :t, :from, :op, :heat)",
                ).param("a", accountId)
                .param("t", tenancyId)
                .param("from", it.validFrom)
                .param("op", it.operatingCosts)
                .param("heat", it.heating)
                .update()
        }
    }

    private fun params(d: TenancyData) =
        mapOf(
            "names" to
                d.tenantNames
                    .map(String::trim)
                    .filter(String::isNotEmpty)
                    .toTypedArray(),
            "address" to d.correspondenceAddress?.trim()?.takeIf { it.isNotEmpty() },
            "email" to d.email?.trim()?.takeIf { it.isNotEmpty() },
            "start" to d.startDate,
            "end" to d.endDate,
            "occupants" to d.occupants,
            "agreed" to d.agreedItems?.sorted()?.toTypedArray(),
        )

    private fun row(
        rs: ResultSet,
        prepayments: List<PrepaymentData>,
    ): TenancyRow {
        @Suppress("UNCHECKED_CAST")
        val names = (rs.getArray("tenant_names").array as Array<String>).toList()

        @Suppress("UNCHECKED_CAST")
        val agreed = (rs.getArray("agreed_items")?.array as Array<String>?)?.toSet()
        return TenancyRow(
            id = rs.getObject("id", UUID::class.java),
            unitId = rs.getObject("unit_id", UUID::class.java),
            data =
                TenancyData(
                    tenantNames = names,
                    correspondenceAddress = rs.getString("correspondence_address"),
                    email = rs.getString("email"),
                    startDate = rs.getObject("start_date", LocalDate::class.java),
                    endDate = rs.getObject("end_date", LocalDate::class.java),
                    occupants = rs.getObject("occupants") as Int?,
                    prepayments = prepayments,
                    agreedItems = agreed,
                ),
            version = rs.getInt("version"),
        )
    }
}
