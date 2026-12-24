package de.nela.platform.csv

import java.math.BigDecimal
import java.time.LocalDate

/**
 * CSV as German Excel writes it: semicolons (or tabs), double quotes, decimal commas, dates as
 * 31.12.2027, UTF-8 with a byte-order mark. Shared by the heating import (CA-04) and the import of
 * units and tenants (PT-06).
 */
object GermanCsv {
    /** Excel opens UTF-8 CSV files correctly only with a byte-order mark. */
    const val BOM = '\uFEFF'

    /** The lines of [text] without the BOM, numbered from 1, blank lines left out. */
    fun lines(text: String): List<Pair<Int, List<String>>> =
        text
            .removePrefix(BOM.toString())
            .lines()
            .mapIndexedNotNull { i, raw -> if (raw.isBlank()) null else (i + 1) to split(raw) }

    /** "1.234,56", "1234,56", "1234.56" or "1234"; at most [places] decimal places, never negative. */
    fun amount(
        text: String,
        places: Int = 2,
    ): BigDecimal? {
        val t =
            text
                .trim()
                .removeSuffix("€")
                .trim()
                .replace(" ", "")
        val decimals = "\\d{1,$places}"
        val normal =
            when {
                Regex("^(\\d{1,3}(\\.\\d{3})+|\\d+),$decimals$").matches(t) -> t.replace(".", "").replace(',', '.')
                Regex("^\\d+(\\.$decimals)?$").matches(t) -> t
                THOUSANDS.matches(t) -> t.replace(".", "")
                else -> return null
            }
        return BigDecimal(normal).setScale(places)
    }

    /** "31.12.2027", "31.12.27" (20xx) or ISO "2027-12-31"; null if it isn't a real date. */
    fun date(text: String): LocalDate? {
        val t = text.trim()
        return try {
            GERMAN_DATE.matchEntire(t)?.let { m ->
                val (d, mo, y) = m.destructured
                LocalDate.of(if (y.length == 2) 2000 + y.toInt() else y.toInt(), mo.toInt(), d.toInt())
            } ?: if (ISO_DATE.matches(t)) LocalDate.parse(t) else null
        } catch (e: java.time.DateTimeException) {
            null
        }
    }

    fun germanDate(date: LocalDate): String = "%02d.%02d.%04d".format(java.util.Locale.ROOT, date.dayOfMonth, date.monthValue, date.year)

    fun germanAmount(value: BigDecimal): String = value.toPlainString().replace('.', ',')

    /** Splits one line at semicolons (or tabs), honouring double quotes. */
    fun split(line: String): List<String> {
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

    fun quote(value: String): String =
        if (value.any {
                it == ';' || it == '"' || it == '\n'
            }
        ) {
            "\"" + value.replace("\"", "\"\"") + "\""
        } else {
            value
        }

    private val THOUSANDS = Regex("^\\d{1,3}(\\.\\d{3})+$")
    private val GERMAN_DATE = Regex("^(\\d{1,2})\\.(\\d{1,2})\\.(\\d{2}|\\d{4})$")
    private val ISO_DATE = Regex("^\\d{4}-\\d{2}-\\d{2}$")
}
