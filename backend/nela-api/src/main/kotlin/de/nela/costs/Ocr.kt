package de.nela.costs

import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSArray
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.cos.COSStream
import org.apache.pdfbox.io.MemoryUsageSetting
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.apache.pdfbox.text.PDFTextStripper
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigDecimal
import java.nio.file.Files
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import java.util.zip.InflaterInputStream
import javax.imageio.ImageIO
import kotlin.math.sqrt

/** Amount and date suggested from a paper receipt (CE-08); the landlord checks both. */
data class ReceiptSuggestion(
    val amount: BigDecimal?,
    val date: LocalDate?,
)

/**
 * CE-08: finds the total and the invoice date in the text of a German receipt. Lines naming a total
 * ("Gesamtbetrag", "zu zahlen", "Endsumme" …) win over the largest euro amount; net and tax lines
 * ("Summe netto", "MwSt 19 %") never count as the total. Lines naming the invoice date win over the
 * first date. Pure, so it is tested without OCR.
 */
object ReceiptTextParser {
    fun parse(text: String): ReceiptSuggestion {
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
        return ReceiptSuggestion(amount(lines), date(lines))
    }

    private fun amount(lines: List<String>): BigDecimal? {
        val candidates = lines.filterNot { isNetOrTax(it) }
        TOTAL_WORDS.forEach { word ->
            candidates.lastOrNull { word.containsMatchIn(it) && amounts(it).isNotEmpty() }?.let { return amounts(it).last() }
        }
        // Item lines often put a quantity before the price ("Wartung 1 189,50"), so here a space never groups thousands.
        return candidates.filter { EURO.containsMatchIn(it) }.flatMap { amounts(it, spaceGroups = false) }.maxOrNull()
    }

    private fun date(lines: List<String>): LocalDate? {
        DATE_WORDS.forEach { word ->
            lines.firstOrNull { word.containsMatchIn(it) && dates(it).isNotEmpty() }?.let { return dates(it).first() }
        }
        return lines.asSequence().flatMap { dates(it) }.firstOrNull()
    }

    /** A net amount or a tax line; "inkl. MwSt" or "brutto" on the same line make it a gross total again. */
    internal fun isNetOrTax(line: String): Boolean =
        (NET.containsMatchIn(line) || TAX.containsMatchIn(line)) && !GROSS.containsMatchIn(line)

    /**
     * "1.234,56", "1234,56" and, with [spaceGroups], "1 234,56" (OCR inserts spaces into totals), always
     * with two decimals.
     */
    internal fun amounts(
        line: String,
        spaceGroups: Boolean = true,
    ): List<BigDecimal> =
        (if (spaceGroups) AMOUNT else AMOUNT_NO_SPACES)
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
            "endsumme",
            "rechnungssumme",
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
    private val AMOUNT_NO_SPACES = Regex("(?<![\\d,.])(\\d{1,3}(?:\\.\\d{3})+|\\d+),(\\d{2})(?![\\d])")
    private val NET = Regex("(?i)netto|zzgl\\.?")
    private val TAX = Regex("(?i)\\b(mwst|ust|umsatzsteuer|mehrwertsteuer)\\b")
    private val GROSS = Regex("(?i)\\b(inkl|incl|einschl|brutto)")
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
    @param:Value("\${nela.ocr.timeout-seconds:60}") private val timeoutSeconds: Long = 60,
    @param:Value("\${nela.ocr.max-decoded-bytes:134217728}") private val maxDecodedBytes: Long = MAX_DECODED,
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
                    "image/jpeg", "image/png" -> if (imageFits(bytes)) ocr(bytes) else null
                    else -> null
                }
            } catch (e: Exception) {
                log.info("No text read from a receipt ({})", e.javaClass.simpleName)
                null
            } ?: return null
        return ReceiptTextParser.parse(text).takeIf { it.amount != null || it.date != null }
    }

    /**
     * The PDF's text layer; a scan without one has its first page rendered and read by OCR. The page is
     * rendered at 300 dpi but never above [MAX_PIXELS], and images larger than needed are subsampled, so a
     * crafted page or image size can't exhaust the worker's memory. PDFBox decodes a compressed stream into
     * memory in one piece, so a "zip bomb" PDF (20 MB of Flate data that inflates to gigabytes) is refused
     * before any text is read: all Flate streams together may inflate to at most [maxDecodedBytes]
     * (security review, Dec 2026).
     */
    private fun pdfText(bytes: ByteArray): String? =
        Loader.loadPDF(bytes, "", null, null, MemoryUsageSetting.setupMainMemoryOnly(MAX_PDF_MEMORY).streamCache).use { doc ->
            if (!inflatesWithin(doc, maxDecodedBytes)) {
                log.info("No text read from a receipt (compressed streams too large)")
                return null
            }
            val text = PDFTextStripper().apply { endPage = minOf(2, doc.numberOfPages) }.getText(doc)
            if (text.count { it.isLetterOrDigit() } >= MIN_TEXT) {
                text
            } else {
                val box = doc.getPage(0).cropBox
                val dpi = renderDpi(box.width, box.height) ?: return null
                val renderer = PDFRenderer(doc).apply { isSubsamplingAllowed = true }
                val image = renderer.renderImageWithDPI(0, dpi, ImageType.GRAY)
                ocr(ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray())
            }
        }

    /** Width and height from the image header (nothing is decoded); photos up to [MAX_IMAGE_PIXELS] go to OCR. */
    private fun imageFits(bytes: ByteArray): Boolean =
        (ImageIO.createImageInputStream(ByteArrayInputStream(bytes)) ?: return false).use { stream ->
            val reader = ImageIO.getImageReaders(stream).asSequence().firstOrNull() ?: return false
            try {
                reader.input = stream
                reader.getWidth(0).toDouble() * reader.getHeight(0) <= MAX_IMAGE_PIXELS
            } finally {
                reader.dispose()
            }
        }

    /**
     * `tesseract <image> stdout -l deu`, at most [timeoutSeconds]. Image and text go through temporary files
     * (deleted at once) rather than pipes, so a Tesseract that hangs can't block the worker: when the time
     * is up the process is killed and no suggestion is made.
     */
    private fun ocr(image: ByteArray): String? {
        val input = Files.createTempFile("nela-ocr-", ".img")
        val output = Files.createTempFile("nela-ocr-", ".txt")
        try {
            Files.write(input, image)
            val process =
                ProcessBuilder(command, input.toString(), "stdout", "-l", "deu")
                    .redirectInput(ProcessBuilder.Redirect.from(NULL_FILE))
                    .redirectOutput(output.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.descendants().forEach { it.destroyForcibly() }
                process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
                log.info("OCR stopped after {} s", timeoutSeconds)
                return null
            }
            return if (process.exitValue() == 0) String(Files.readAllBytes(output), Charsets.UTF_8) else null
        } finally {
            Files.deleteIfExists(input)
            Files.deleteIfExists(output)
        }
    }

    internal companion object {
        const val MIN_TEXT = 30
        const val MAX_DECODED: Long = 128L * 1024 * 1024
        const val MAX_PDF_MEMORY: Long = 256L * 1024 * 1024

        /**
         * Whether every Flate-compressed stream of [doc] together inflates to at most [limit] bytes. Reads the raw
         * streams through a counting inflater and keeps nothing, so the check itself needs only a small buffer.
         */
        fun inflatesWithin(
            doc: PDDocument,
            limit: Long,
        ): Boolean {
            val cos = doc.document
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            for (key in cos.xrefTable.keys.toList()) {
                val stream = cos.getObjectFromPool(key)?.`object` as? COSStream ?: continue
                val first =
                    when (val filters = stream.filters) {
                        is COSName -> filters
                        is COSArray -> filters.getObject(0) as? COSName
                        else -> null
                    }
                if (first != COSName.FLATE_DECODE && first != COSName.FLATE_DECODE_ABBREVIATION) continue
                InflaterInputStream(stream.createRawInputStream()).use { input ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > limit) return false
                    }
                }
            }
            return true
        }

        const val MAX_PIXELS = 25_000_000.0
        const val MAX_IMAGE_PIXELS = 100_000_000.0
        const val MIN_DPI = 100f
        private val NULL_FILE = File(if (System.getProperty("os.name").startsWith("Windows")) "NUL" else "/dev/null")

        /** 300 dpi, lowered so the page stays under [MAX_PIXELS]; null if that would be too coarse to read. */
        fun renderDpi(
            widthPt: Float,
            heightPt: Float,
        ): Float? {
            val inches = (widthPt / 72.0) * (heightPt / 72.0)
            if (inches <= 0) return null
            val dpi = minOf(300.0, sqrt(MAX_PIXELS / inches)).toFloat()
            return dpi.takeIf { it >= MIN_DPI }
        }
    }
}
