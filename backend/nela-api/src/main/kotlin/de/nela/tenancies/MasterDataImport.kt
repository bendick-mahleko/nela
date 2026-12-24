package de.nela.tenancies

import de.nela.platform.csv.GermanCsv
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import de.nela.properties.PropertyDirectory
import de.nela.properties.UnitData
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID

data class ImportLineError(
    val line: Int,
    val code: String,
)

data class ImportedUnit(
    val name: String,
    val floor: String?,
    val livingArea: BigDecimal,
    val occupants: Int,
    /** Already in the property: tenancies are added to it, its figures stay. */
    val existingId: UUID?,
)

data class ImportedTenancy(
    val line: Int,
    val unitName: String,
    val data: TenancyData,
)

data class MasterDataImportResult(
    val units: List<ImportedUnit>,
    val tenancies: List<ImportedTenancy>,
    val errors: List<ImportLineError>,
)

/**
 * PT-06: units and tenants from NELA's CSV template, one line per tenancy (a line without a tenant is
 * a unit only). Units are matched by name with the property's existing units. The preview saves
 * nothing; the import creates everything in the request's transaction, or nothing if any line fails.
 * Tenant names, emails and addresses are never logged.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class MasterDataImportService(
    private val properties: PropertyDirectory,
    private val tenancies: TenanciesService,
) {
    fun template(propertyId: UUID): String {
        properties.findProperty(propertyId) ?: throw notFound("PROPERTY")
        return buildString {
            append(GermanCsv.BOM).append(HEADER.joinToString(";")).append("\r\n")
            properties.unitsOf(propertyId).forEach { u ->
                append(
                    listOf(
                        GermanCsv.quote(u.data.name),
                        GermanCsv.quote(u.data.floor.orEmpty()),
                        GermanCsv.germanAmount(u.data.livingArea),
                        u.data.occupants.toString(),
                    ).joinToString(";"),
                ).append(";".repeat(HEADER.size - 4)).append("\r\n")
            }
        }
    }

    fun preview(
        propertyId: UUID,
        csv: String,
    ): MasterDataImportResult {
        properties.findProperty(propertyId) ?: throw notFound("PROPERTY")
        return read(propertyId, csv)
    }

    fun import(
        propertyId: UUID,
        csv: String,
    ): MasterDataImportResult {
        val result = preview(propertyId, csv)
        if (result.errors.isNotEmpty()) {
            throw NelaException("IMPORT_INVALID", HttpStatus.BAD_REQUEST, "Some lines can't be read; nothing was imported.")
                .apply { body.setProperty("errors", result.errors.map { mapOf("line" to it.line, "code" to it.code) }) }
        }
        val ids =
            result.units.associate { u ->
                u.name.lowercase() to
                    (u.existingId ?: properties.addUnit(propertyId, UnitData(u.name, u.floor, u.livingArea, u.occupants, null, emptyMap())))
            }
        result.tenancies.forEach { tenancies.create(ids.getValue(it.unitName.lowercase()), it.data) }
        return result
    }

    private fun read(
        propertyId: UUID,
        csv: String,
    ): MasterDataImportResult {
        val existing =
            properties.unitsOf(propertyId).associateBy {
                it.data.name
                    .trim()
                    .lowercase()
            }
        val units = LinkedHashMap<String, ImportedUnit>()
        val result = mutableListOf<ImportedTenancy>()
        val errors = mutableListOf<ImportLineError>()
        val lines = GermanCsv.lines(csv)
        if (lines.size >
            MAX_LINES
        ) {
            return MasterDataImportResult(emptyList(), emptyList(), listOf(ImportLineError(MAX_LINES + 1, "TOO_MANY_LINES")))
        }

        lines.forEach { (number, cells) ->
            val c = { i: Int -> cells.getOrNull(i)?.trim().orEmpty() }
            if (c(0).equals(HEADER[0], ignoreCase = true)) return@forEach
            if (cells.all { it.isBlank() }) return@forEach

            fun error(code: String) {
                errors += ImportLineError(number, code)
            }
            val name = c(0)
            if (name.isEmpty() || name.length > 80) return@forEach error("UNIT_NAME_REQUIRED")

            // The unit: from the line's figures, an earlier line, or the property.
            val key = name.lowercase()
            val area = c(2).takeIf { it.isNotEmpty() }?.let { GermanCsv.amount(it) }
            val persons = c(3).takeIf { it.isNotEmpty() }?.toIntOrNull()
            if (c(2).isNotEmpty() && (area == null || area.signum() <= 0)) return@forEach error("INVALID_AREA")
            if (c(3).isNotEmpty() && (persons == null || persons !in 0..30)) return@forEach error("INVALID_OCCUPANTS")
            val known =
                units[key] ?: existing[key]?.let { ImportedUnit(it.data.name, it.data.floor, it.data.livingArea, it.data.occupants, it.id) }
            if (known == null) {
                if (area == null) return@forEach error("INVALID_AREA")
                units[key] = ImportedUnit(name, c(1).takeIf { it.isNotEmpty() }?.take(40), area, persons ?: 1, null)
            } else {
                if ((area != null && area.compareTo(known.livingArea) != 0) || (persons != null && persons != known.occupants)) {
                    return@forEach error("UNIT_CONFLICT")
                }
                units.putIfAbsent(key, known)
            }

            // The tenancy, if the line names a tenant.
            if (c(4).isEmpty()) {
                if ((5..10).any { c(it).isNotEmpty() }) error("TENANT_NAME_REQUIRED")
                return@forEach
            }
            val names = c(4).split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (names.size > 6 || names.any { it.length > 120 }) return@forEach error("TENANT_NAME_INVALID")
            val start = GermanCsv.date(c(5)) ?: return@forEach error("INVALID_DATE")
            val end = if (c(6).isEmpty()) null else GermanCsv.date(c(6)) ?: return@forEach error("INVALID_DATE")
            if (end != null && end.isBefore(start)) return@forEach error("TENANCY_ENDS_BEFORE_START")
            val operating =
                if (c(7).isEmpty()) {
                    BigDecimal.ZERO.setScale(2)
                } else {
                    GermanCsv.amount(c(7))
                        ?: return@forEach error("INVALID_AMOUNT")
                }
            val heating =
                if (c(8).isEmpty()) {
                    BigDecimal.ZERO.setScale(2)
                } else {
                    GermanCsv.amount(c(8))
                        ?: return@forEach error("INVALID_AMOUNT")
                }
            val email = c(9).takeIf { it.isNotEmpty() }
            if (email != null && (!EMAIL.matches(email) || email.length > 254)) return@forEach error("INVALID_EMAIL")
            val address = c(10).takeIf { it.isNotEmpty() }?.take(300)
            val unitName = units.getValue(key).name
            val clash =
                result.any {
                    it.unitName.equals(
                        unitName,
                        ignoreCase = true,
                    ) && overlaps(it.data.startDate, it.data.endDate, start, end)
                } ||
                    existing[key]?.let { u ->
                        tenancies.tenanciesOf(u.id).any { overlaps(it.data.startDate, it.data.endDate, start, end) }
                    } == true
            if (clash) return@forEach error("TENANCY_OVERLAP")
            result +=
                ImportedTenancy(
                    number,
                    unitName,
                    TenancyData(names, address, email, start, end, null, listOf(PrepaymentData(start, operating, heating)), null),
                )
        }
        // Units without a tenant line that already exist need no action: leave them out of the result.
        val used = result.map { it.unitName.lowercase() }.toSet()
        val shown = units.filter { (k, u) -> u.existingId == null || k in used }.values.toList()
        return MasterDataImportResult(shown, result, errors.sortedBy { it.line })
    }

    private fun overlaps(
        aStart: LocalDate,
        aEnd: LocalDate?,
        bStart: LocalDate,
        bEnd: LocalDate?,
    ) = !aStart.isAfter(bEnd ?: LocalDate.MAX) && !bStart.isAfter(aEnd ?: LocalDate.MAX)

    companion object {
        val HEADER =
            listOf(
                "Wohnung",
                "Etage",
                "Wohnfläche (m²)",
                "Personen",
                "Mieter (mehrere mit Komma)",
                "Einzug",
                "Auszug",
                "Vorauszahlung Betriebskosten (€/Monat)",
                "Vorauszahlung Heizung (€/Monat)",
                "E-Mail",
                "Anschrift für die Abrechnung",
            )
        const val MAX_LINES = 400
        private val EMAIL = Regex("^[^@\\s]+@[^@\\s]+\\.[^@\\s]+$")
    }
}
