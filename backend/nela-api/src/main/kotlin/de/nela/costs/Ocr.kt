package de.nela.costs

import org.apache.pdfbox.Loader
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/** Amount and date suggested from a paper receipt (CE-08); the landlord checks both. */
data class ReceiptSuggestion(
    val amount: BigDecimal?,
    val date: LocalDate?,
)

/**
 * CE-08: finds the total and the invoice date in the text of a German receipt. Lines naming a total
 * ("Gesamtbetrag", "zu zahlen", "Summe" …) win over the largest euro amount; lines naming the invoice
 * date win over the first date. Pure, so it is tested without OCR.
 */
object ReceiptTextParser {
    fun parse(text: String): ReceiptSuggestion {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return ReceiptSuggestion(amount(lines), date(lines))
    }

    private fun amount(lines: List<String>): BigDecimal? {
        TOTAL_WORDS.forEach { word ->
            lines.lastOrNull { word.containsMatchIn(it) && amounts(it).isNotEmpty() }?.let { return amounts(it).last() }
        }
        return lines.filter { EURO.containsMatchIn(it) }.flatMap { amounts(it) }.maxOrNull()
    }

    private fun date(lines: List<String>): LocalDate? {
        DATE_WORDS.forEach { word ->
            lines.firstOrNull { word.containsMatchIn(it) && dates(it).isNotEmpty() }?.let { return dates(it).first() }
        }
        return lines.asSequence().flatMap { dates(it) }.firstOrNull()
    }

    /** "1.234,56", "1234,56" or "1 234,56" (OCR inserts spaces), always with two decimals. */
    internal fun amounts(line: String): List<BigDecimal> =
        AMOUNT
            .findAll(line)
            .mapNotNull { m ->
                val normal = m.groupValues[1].replace(" ", "").replace(".", "") + "." + m.groupValues[2]
                normal.toBigDecimalOrNull()?.takeIf { it.signum() > 0 && it < MAX_AMOUNT }
            }.toList()

    internal fun dates(line: String): List<LocalDate> =
        DATE
            .findAll(line)
            .mapNotNull { m ->
                val (d, mo, y) = m.destructured
                val year = if (y.length == 2) 2000 + y.toInt() else y.toInt()
                runCatching { LocalDate.of(year, mo.toInt(), d.toInt()) }.getOrNull()?.takeIf { it.year in 2000..2100 }
            }.toList()

    private val TOTAL_WORDS =
        listOf(
            "rechnungsbetrag",
            "gesamtbetrag",
            "endbetrag",
            "zahlbetrag",
            "zu zahlen",
            "gesamtsumme",
            "bruttobetrag",
            "summe brutto",
            "brutto",
            "summe",
            "gesamt",
            "total",
        ).map { Regex("(?i)\\b$it\\b") }

    /** Most specific first; "Datum" only as a word of its own, so "Lieferdatum" doesn't count. */
    private val DATE_WORDS =
        listOf("rechnungsdatum", "belegdatum", "ausstellungsdatum", "datum der rechnung", "datum").map { Regex("(?i)(?<![a-zäöüß])$it\\b") }
    private val EURO = Regex("(?i)(€|eur\\b)")
    private val AMOUNT = Regex("(?<![\\d,.])(\\d{1,3}(?:[. ]\\d{3})+|\\d+),(\\d{2})(?![\\d])")
    private val DATE = Regex("(?<!\\d)(\\d{1,2})\\.(\\d{1,2})\\.(\\d{4}|\\d{2})(?!\\d)")
    private val MAX_AMOUNT = BigDecimal("1000000")
}

/**
 * The text of a stored receipt (worker only, CE-08): a PDF's own text layer, else OCR with Tesseract
 * (installed in the back-end image, runs on NELA's server: no receipt leaves it). Off unless
 * `nela.ocr.enabled`. The text is used only to suggest amount and date; it is never stored or logged.
 */
@Component
class ReceiptText(
    @param:Value("\${nela.ocr.enabled:false}") private val enabled: Boolean,
    @param:Value("\${nela.ocr.command:tesseract}") private val command: String,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun suggest(
        mediaType: String,
        bytes: ByteArray,
    ): ReceiptSuggestion? {
        if (!enabled) return null
        val text =
            try {
                when (mediaType) {
                    "application/pdf" -> pdfText(bytes)
                    "image/jpeg", "image/png" -> ocr(bytes)
                    else -> null
                }
            } catch (e: Exception) {
                log.info("No text read from a receipt ({})", e.javaClass.simpleName)
                null
            } ?: return null
        return ReceiptTextParser.parse(text).takeIf { it.amount != null || it.date != null }
    }

    /** The PDF's text layer; a scan without one is rendered (first page, 300 dpi) and read by OCR. */
    private fun pdfText(bytes: ByteArray): String? =
        Loader.loadPDF(bytes).use { doc ->
            val text = PDFTextStripper().apply { endPage = minOf(2, doc.numberOfPages) }.getText(doc)
            if (text.count { it.isLetterOrDigit() } >= MIN_TEXT) {
                text
            } else {
                val image = PDFRenderer(doc).renderImageWithDPI(0, 300f, ImageType.GRAY)
                ocr(ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray())
            }
        }

    /** `tesseract stdin stdout -l deu`, at most [TIMEOUT_SECONDS]. */
    private fun ocr(image: ByteArray): String? {
        val process = ProcessBuilder(command, "stdin", "stdout", "-l", "deu").redirectError(ProcessBuilder.Redirect.DISCARD).start()
        process.outputStream.use { it.write(image) }
        val output = process.inputStream.readAllBytes()
        if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return null
        }
        return if (process.exitValue() == 0) String(output, Charsets.UTF_8) else null
    }

    private companion object {
        const val MIN_TEXT = 30
        const val TIMEOUT_SECONDS = 60L
    }
}
