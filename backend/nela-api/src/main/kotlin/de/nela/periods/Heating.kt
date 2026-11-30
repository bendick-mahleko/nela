package de.nela.periods

import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.web.Etags
import de.nela.platform.web.NelaException
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import java.math.BigDecimal
import java.util.UUID

/** One line of a metering service's results (CA-04): a unit, or one tenancy when the meters were read at the change. */
data class HeatingLine(
    val unitId: UUID,
    val tenancyId: UUID?,
    val heating: BigDecimal,
    val hotWater: BigDecimal,
)

data class HeatingData(
    val provider: String?,
    val lines: List<HeatingLine>,
)

data class ImportError(
    val line: Int,
    val code: String,
)

data class HeatingImportResult(
    val provider: String?,
    val lines: List<HeatingLine>,
    val errors: List<ImportError>,
)

/**
 * Heating results from ista, Techem, Brunata or any other metering service (CA-04): typed in, or
 * read from NELA's CSV template. Saving replaces all lines and bumps the period's version.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class HeatingService(
    private val periods: PeriodsService,
    private val periodRepository: PeriodRepository,
    private val calculation: CalculationService,
    private val repository: HeatingRepository,
    private val events: ApplicationEventPublisher,
) {
    fun get(periodId: UUID): Pair<PeriodRow, HeatingData> {
        val period = periods.get(periodId)
        return period to HeatingData(period.heatingProvider, repository.forPeriod(periodId))
    }

    fun save(
        periodId: UUID,
        version: Int,
        data: HeatingData,
    ): Pair<PeriodRow, HeatingData> {
        periods.editable(periodId)
        val context = calculation.context(periodId)
        data.lines.forEach { line ->
            if (context.units.none { it.id == line.unitId }) {
                invalid(
                    "HEATING_UNKNOWN_UNIT",
                    "A line names a unit that isn't part of this property.",
                )
            }
            if (line.tenancyId != null && context.tenancies.none { it.id == line.tenancyId && it.unitId == line.unitId }) {
                invalid("HEATING_UNKNOWN_TENANCY", "A line names a tenancy that isn't in this unit during the period.")
            }
        }
        if (data.lines
                .map { it.unitId to it.tenancyId }
                .toSet()
                .size != data.lines.size
        ) {
            invalid("HEATING_DUPLICATE_LINE", "Each unit or tenancy can appear only once.")
        }
        val provider = data.provider?.trim()?.takeIf { it.isNotEmpty() }
        if (!periodRepository.touchHeating(periodId, version, provider)) throw Etags.conflict()
        repository.replace(periodId, NelaPrincipal.current().accountId, data.lines)
        val principal = NelaPrincipal.current()
        events.publishEvent(PeriodChanged(principal.accountId, principal.userId, periodId, "heating-saved"))
        return get(periodId)
    }

    /** One line per unit, ready for the figures from the metering service's statement. */
    fun template(periodId: UUID): String {
        val context = calculation.context(periodId)
        return HeatingCsv.template(context.units.map { it.data.name })
    }

    /** Reads a filled-in template; saves nothing. */
    fun import(
        periodId: UUID,
        csv: String,
    ): HeatingImportResult {
        val context = calculation.context(periodId)
        val parsed = HeatingCsv.parse(csv)
        val errors = parsed.errors.toMutableList()
        val lines = mutableListOf<HeatingLine>()
        parsed.rows.forEach { row ->
            val unit =
                context.units.firstOrNull {
                    it.data.name
                        .trim()
                        .equals(row.unit, ignoreCase = true)
                }
            if (unit == null) {
                errors += ImportError(row.line, "UNKNOWN_UNIT")
                return@forEach
            }
            val tenancy =
                row.tenant?.let { name ->
                    context.tenancies
                        .filter { it.unitId == unit.id }
                        .firstOrNull { t ->
                            t.data.tenantNames.any { it.trim().equals(name, ignoreCase = true) } ||
                                t.data.tenantNames
                                    .joinToString(", ")
                                    .equals(name, ignoreCase = true)
                        }
                        ?: run {
                            errors += ImportError(row.line, "UNKNOWN_TENANT")
                            return@forEach
                        }
                }
            if (lines.any { it.unitId == unit.id && it.tenancyId == tenancy?.id }) {
                errors += ImportError(row.line, "DUPLICATE_LINE")
                return@forEach
            }
            lines += HeatingLine(unit.id, tenancy?.id, row.heating, row.hotWater)
        }
        return HeatingImportResult(parsed.provider, lines, errors.sortedBy { it.line })
    }

    private fun invalid(
        code: String,
        detail: String,
    ): Nothing = throw NelaException(code, HttpStatus.BAD_REQUEST, detail)
}

/**
 * NELA's CSV template for heating results: semicolon-separated, German decimal commas, as Excel
 * writes it in Germany. A first line "Messdienst;<name>" is optional.
 */
object HeatingCsv {
    /** Excel opens UTF-8 CSV files correctly only with a byte-order mark. */
    const val BOM = '\uFEFF'

    const val HEADER = "Einheit;Mieter (nur bei Ablesung zum Mieterwechsel);Heizkosten;Warmwasserkosten"

    data class Row(
        val line: Int,
        val unit: String,
        val tenant: String?,
        val heating: BigDecimal,
        val hotWater: BigDecimal,
    )

    data class Parsed(
        val provider: String?,
        val rows: List<Row>,
        val errors: List<ImportError>,
    )

    fun template(unitNames: List<String>): String =
        buildString {
            append(BOM)
            append("Messdienst;\r\n")
            append(HEADER).append("\r\n")
            unitNames.forEach { append(quote(it)).append(";;;\r\n") }
        }

    fun parse(text: String): Parsed {
        var provider: String? = null
        val rows = mutableListOf<Row>()
        val errors = mutableListOf<ImportError>()
        text.removePrefix(BOM.toString()).lines().forEachIndexed { index, raw ->
            val number = index + 1
            if (raw.isBlank()) return@forEachIndexed
            val cells = split(raw)
            val first = cells.first().trim()
            when {
                first.equals("Messdienst", ignoreCase = true) -> {
                    provider = cells.getOrNull(1)?.trim()?.takeIf { it.isNotEmpty() }
                }

                first.equals("Einheit", ignoreCase = true) -> {
                    Unit
                }

                cells.size < 3 -> {
                    errors += ImportError(number, "MISSING_COLUMNS")
                }

                cells.drop(2).all { it.isBlank() } -> {
                    Unit // a template line nobody filled in
                }

                else -> {
                    val heating = amount(cells[2])
                    val hotWater = if (cells.getOrNull(3).isNullOrBlank()) BigDecimal.ZERO else amount(cells[3])
                    if (heating == null || hotWater == null || first.isEmpty()) {
                        errors += ImportError(number, if (first.isEmpty()) "UNKNOWN_UNIT" else "INVALID_AMOUNT")
                    } else {
                        rows += Row(number, first, cells[1].trim().takeIf { it.isNotEmpty() }, heating, hotWater)
                    }
                }
            }
        }
        return Parsed(provider, rows, errors)
    }

    /** "1.234,56", "1234,56", "1234.56" or "1234"; at most two decimal places, never negative. */
    internal fun amount(text: String): BigDecimal? {
        val t =
            text
                .trim()
                .removeSuffix("€")
                .trim()
                .replace(" ", "")
        val normal =
            when {
                GERMAN.matches(t) -> t.replace(".", "").replace(',', '.')
                PLAIN.matches(t) -> t
                THOUSANDS.matches(t) -> t.replace(".", "")
                else -> return null
            }
        return BigDecimal(normal).setScale(2)
    }

    private val GERMAN = Regex("^(\\d{1,3}(\\.\\d{3})+|\\d+),\\d{1,2}$")
    private val PLAIN = Regex("^\\d+(\\.\\d{1,2})?$")
    private val THOUSANDS = Regex("^\\d{1,3}(\\.\\d{3})+$")

    /** Splits one line at semicolons (or tabs), honouring double quotes. */
    internal fun split(line: String): List<String> {
        val separator = if (';' in line || '\t' !in line) ';' else '\t'
        val cells = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < line.length) {
            val c = line[i]
            when {
                c == '"' && quoted && line.getOrNull(i + 1) == '"' -> {
                    cell.append('"')
                    i++
                }

                c == '"' -> {
                    quoted = !quoted
                }

                c == separator && !quoted -> {
                    cells += cell.toString()
                    cell.clear()
                }

                else -> {
                    cell.append(c)
                }
            }
            i++
        }
        cells += cell.toString()
        return cells
    }

    private fun quote(value: String): String =
        if (value.any { it == ';' || it == '"' }) "\"" + value.replace("\"", "\"\"") + "\"" else value
}

@Repository
class HeatingRepository(
    private val jdbc: JdbcClient,
) {
    fun forPeriod(periodId: UUID): List<HeatingLine> =
        jdbc
            .sql("SELECT unit_id, tenancy_id, heating, hot_water FROM heating_result WHERE period_id = :p ORDER BY position")
            .param("p", periodId)
            .query { rs, _ ->
                HeatingLine(
                    rs.getObject("unit_id", UUID::class.java),
                    rs.getObject("tenancy_id", UUID::class.java),
                    rs.getBigDecimal("heating"),
                    rs.getBigDecimal("hot_water"),
                )
            }.list()

    fun replace(
        periodId: UUID,
        accountId: UUID,
        lines: List<HeatingLine>,
    ) {
        jdbc.sql("DELETE FROM heating_result WHERE period_id = :p").param("p", periodId).update()
        lines.forEachIndexed { position, line ->
            jdbc
                .sql(
                    """
                    INSERT INTO heating_result (account_id, period_id, unit_id, tenancy_id, heating, hot_water, position)
                    VALUES (:a, :p, :u, :t, :h, :w, :pos)
                    """.trimIndent(),
                ).param("a", accountId)
                .param("p", periodId)
                .param("u", line.unitId)
                .param("t", line.tenancyId)
                .param("h", line.heating)
                .param("w", line.hotWater)
                .param("pos", position)
                .update()
        }
    }
}
