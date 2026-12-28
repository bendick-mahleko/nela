package de.nela.costs

import de.nela.platform.csv.GermanCsv
import org.apache.pdfbox.Loader
import org.apache.pdfbox.cos.COSName
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.common.PDStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.util.zip.CRC32
import javax.imageio.ImageIO
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** CE-08 (Release 2): amount and date suggested from a paper receipt's text. */
class OcrTest {
    @Test
    fun `the total line wins over other amounts, the invoice date over other dates`() {
        val text =
            """
            Schornsteinfegermeister Muster
            Lieferdatum 02.01.2028
            Rechnungsdatum: 15.01.2028
            Kehren 1x            45,00 €
            Abgasmessung         38,50 €
            Netto                83,50 €
            MwSt 19 %            15,87 €
            Gesamtbetrag         99,37 €
            Bitte zahlen Sie bis 31.01.2028
            """.trimIndent()
        assertEquals(ReceiptSuggestion(BigDecimal("99.37"), LocalDate.of(2028, 1, 15)), ReceiptTextParser.parse(text))
    }

    @Test
    fun `OCR noise - thousands with spaces, two-digit years, no total word`() {
        assertEquals(listOf(BigDecimal("1234.56")), ReceiptTextParser.amounts("Zu zahlen: 1 234,56 EUR"))
        assertEquals(listOf(LocalDate.of(2028, 3, 7)), ReceiptTextParser.dates("vom 7.3.28"))
        val noTotal = ReceiptTextParser.parse("Beleg 12.02.2028\nWasser 120,00 €\nAbwasser 80,50 €\nArtikel 4711")
        assertEquals(BigDecimal("120.00"), noTotal.amount)
        assertEquals(LocalDate.of(2028, 2, 12), noTotal.date)
        assertEquals(ReceiptSuggestion(null, null), ReceiptTextParser.parse("kein Betrag, 31.02.2028 ist kein Datum"))
    }

    @Test
    fun `a PDF text layer needs no OCR, and switched off nothing is suggested`() {
        val pdf = pdf("Stadtwerke Beispiel", "Rechnungsdatum 20.01.2028", "Rechnungsbetrag 1.290,00 EUR")
        assertEquals(
            ReceiptSuggestion(BigDecimal("1290.00"), LocalDate.of(2028, 1, 20)),
            ReceiptText(enabled = true, command = "no-such-tesseract").suggest("application/pdf", pdf),
        )
        assertNull(ReceiptText(enabled = false, command = "tesseract").suggest("application/pdf", pdf))
        assertNull(ReceiptText(enabled = true, command = "no-such-tesseract").suggest("image/png", byteArrayOf(1, 2, 3)))
    }

    @Test
    fun `a PDF whose compressed streams inflate beyond the limit is refused before any text is read`() {
        val pdf = pdf("Stadtwerke Beispiel", "Rechnungsdatum 20.01.2028", "Rechnungsbetrag 1.290,00 EUR")
        assertNull(ReceiptText(enabled = true, command = "no-such-tesseract", maxDecodedBytes = 50).suggest("application/pdf", pdf))
        val bomb =
            PDDocument().use { doc ->
                val page = PDPage()
                doc.addPage(page)
                page.setContents(PDStream(doc, ByteArray(8 * 1024 * 1024) { ' '.code.toByte() }.inputStream(), COSName.FLATE_DECODE))
                ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
            }
        assertTrue(bomb.size < 100_000, "8 MB of spaces compress to a few kilobytes")
        Loader.loadPDF(bomb).use { doc ->
            assertFalse(ReceiptText.inflatesWithin(doc, 1024L * 1024))
            assertTrue(ReceiptText.inflatesWithin(doc, 16L * 1024 * 1024))
        }
    }

    @Test
    fun `net and tax lines never count as the total`() {
        val text = "Summe netto 83,50 €\nMwSt 19 % 15,87 €\nEndsumme 99,37 €"
        assertEquals(BigDecimal("99.37"), ReceiptTextParser.parse(text).amount)
        assertEquals(BigDecimal("99.37"), ReceiptTextParser.parse("Summe netto 83,50 €\nRechnungssumme 99,37 €").amount)
        assertEquals(BigDecimal("99.37"), ReceiptTextParser.parse("Gesamtbetrag inkl. 19 % MwSt.: 99,37 €").amount)
        assertEquals(BigDecimal("99.37"), ReceiptTextParser.parse("Netto 83,50 MwSt 15,87 Brutto 99,37 €").amount)
        // Without a total word the largest euro amount wins, but never a net or tax amount.
        assertEquals(BigDecimal("45.00"), ReceiptTextParser.parse("Kehren 45,00 €\nZwischensumme netto 83,50 €").amount)
    }

    @Test
    fun `a quantity before a price is not read as thousands`() {
        val text = "Wartung 1 189,50 189,50 €\nPos 2 120,00 €"
        assertEquals(BigDecimal("189.50"), ReceiptTextParser.parse(text).amount)
        assertEquals(listOf(BigDecimal("1189.50"), BigDecimal("189.50")), ReceiptTextParser.amounts("1 189,50 189,50"))
        assertEquals(listOf(BigDecimal("189.50"), BigDecimal("189.50")), ReceiptTextParser.amounts("1 189,50 189,50", spaceGroups = false))
        // On a total line OCR's spaces still group thousands.
        assertEquals(BigDecimal("1234.56"), ReceiptTextParser.parse("Wasser 1 200,00 €\nZu zahlen: 1 234,56 EUR").amount)
    }

    @Test
    fun `a scanned page is rendered at no more than 25 megapixels`() {
        assertEquals(300f, ReceiptText.renderDpi(595f, 842f)) // A4
        val a0 = ReceiptText.renderDpi(2384f, 3370f)!! // A0: lowered, still readable
        assertTrue(a0 in 100f..300f && (2384 / 72.0 * a0) * (3370 / 72.0 * a0) <= ReceiptText.MAX_PIXELS * 1.001)
        assertNull(ReceiptText.renderDpi(14400f, 14400f)) // 5 × 5 m: too coarse to read, not rendered
        assertNull(ReceiptText.renderDpi(0f, 842f))
        // A huge page without text gives no suggestion and doesn't exhaust memory.
        val huge =
            PDDocument().use { doc ->
                doc.addPage(PDPage(PDRectangle(14400f, 14400f)))
                ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
            }
        assertNull(ReceiptText(enabled = true, command = "no-such-tesseract").suggest("application/pdf", huge))
    }

    @Test
    fun `OCR reads a photo through Tesseract, but not one with huge dimensions`(
        @TempDir dir: Path,
    ) {
        val tesseract =
            fakeTesseract(
                dir,
                unix = "printf 'Rechnungsdatum 05.03.2028\\nGesamtbetrag 12,34 EUR\\n'",
                windows = "echo Rechnungsdatum 05.03.2028\r\necho Gesamtbetrag 12,34 EUR",
            )
        val ocr = ReceiptText(enabled = true, command = tesseract)
        assertEquals(ReceiptSuggestion(BigDecimal("12.34"), LocalDate.of(2028, 3, 5)), ocr.suggest("image/png", png(10, 10)))
        assertNull(ocr.suggest("image/png", pngHeader(20_000, 20_000))) // 400 MP: never handed to Tesseract
    }

    @Test
    fun `a Tesseract that hangs is stopped after the timeout`(
        @TempDir dir: Path,
    ) {
        val tesseract = fakeTesseract(dir, unix = "sleep 30", windows = "ping -n 30 127.0.0.1 >nul")
        val started = System.nanoTime()
        assertNull(ReceiptText(enabled = true, command = tesseract, timeoutSeconds = 1).suggest("image/png", png(10, 10)))
        val seconds = (System.nanoTime() - started) / 1e9
        assertTrue(seconds < 15, "OCR took $seconds s")
    }

    @Test
    fun `German CSV values`() {
        assertEquals(LocalDate.of(2027, 12, 31), GermanCsv.date("31.12.2027"))
        assertEquals(LocalDate.of(2027, 12, 31), GermanCsv.date("2027-12-31"))
        assertNull(GermanCsv.date("31.13.2027"))
        assertEquals(BigDecimal("1234.50"), GermanCsv.amount("1.234,5"))
        assertNull(GermanCsv.amount("-5,00"))
        assertEquals(listOf("a;b", "c"), GermanCsv.split("\"a;b\";c"))
    }

    @Test
    fun `CSV cells that Excel would run as formulas stay text, numbers stay numbers`() {
        assertEquals("\"'=HYPERLINK(\"\"https://x\"\";\"\"Details\"\")\"", GermanCsv.cell("=HYPERLINK(\"https://x\";\"Details\")"))
        assertEquals("'@SUM(A1)", GermanCsv.cell("@SUM(A1)"))
        assertEquals("'+49 30 1234", GermanCsv.cell("+49 30 1234"))
        assertEquals("'-Hausmeister", GermanCsv.cell("-Hausmeister"))
        assertEquals("-150,00", GermanCsv.cell("-150,00"))
        assertEquals("1.290,00", GermanCsv.cell("1.290,00"))
        assertEquals("Wasser", GermanCsv.cell("Wasser"))
        // A template that comes back reads as it was written.
        assertEquals(listOf("=Garten", "-150,00", "'Zitat"), GermanCsv.split("${GermanCsv.cell("=Garten")};-150,00;'Zitat"))
    }

    @Test
    fun `a quoted CSV cell may span lines, as Excel writes Alt+Enter`() {
        val csv = "\uFEFFWohnung;Anschrift\r\nWE 1;\"Neue Str. 1\r\n04103 Leipzig\"\r\n\r\nWE 2;\"Er sagte \"\"hallo\"\"\"\r\n"
        assertEquals(
            listOf(
                1 to listOf("Wohnung", "Anschrift"),
                2 to listOf("WE 1", "Neue Str. 1\n04103 Leipzig"),
                5 to listOf("WE 2", "Er sagte \"hallo\""),
            ),
            GermanCsv.lines(csv),
        )
        val address = "Neue Str. 1\n04103 Leipzig"
        assertEquals(listOf(1 to listOf("WE 1", address)), GermanCsv.lines("WE 1;" + GermanCsv.quote(address)))
        // An unclosed quote runs to the end instead of splitting the file into odd rows.
        assertEquals(listOf(1 to listOf("WE 1", "Neue Str. 1\nWE 2;x")), GermanCsv.lines("WE 1;\"Neue Str. 1\nWE 2;x"))
    }

    private val windows = System.getProperty("os.name").startsWith("Windows")

    /** A stand-in for `tesseract <image> stdout -l deu`. */
    private fun fakeTesseract(
        dir: Path,
        unix: String,
        windows: String,
    ): String =
        if (this.windows) {
            dir.resolve("tesseract.cmd").also { Files.writeString(it, "@echo off\r\n$windows\r\n") }.toString()
        } else {
            dir
                .resolve(
                    "tesseract",
                ).also { Files.writeString(it, "#!/bin/sh\n$unix\n") }
                .also { it.toFile().setExecutable(true) }
                .toString()
        }

    private fun png(
        width: Int,
        height: Int,
    ): ByteArray =
        ByteArrayOutputStream()
            .also {
                ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_BYTE_GRAY), "png", it)
            }.toByteArray()

    /** Signature and header chunk of a PNG claiming [width] × [height]; enough for the header check. */
    private fun pngHeader(
        width: Int,
        height: Int,
    ): ByteArray {
        val ihdr =
            ByteBuffer
                .allocate(17)
                .put("IHDR".toByteArray())
                .putInt(width)
                .putInt(height)
                .put(byteArrayOf(8, 0, 0, 0, 0))
                .array()
        val crc = CRC32().apply { update(ihdr) }.value.toInt()
        return ByteBuffer
            .allocate(8 + 4 + 17 + 4)
            .put(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
            .putInt(13)
            .put(ihdr)
            .putInt(crc)
            .array()
    }

    private fun pdf(vararg lines: String): ByteArray =
        PDDocument().use { doc ->
            val page = PDPage()
            doc.addPage(page)
            PDPageContentStream(doc, page).use { s ->
                s.beginText()
                s.setFont(PDType1Font(Standard14Fonts.FontName.HELVETICA), 12f)
                s.newLineAtOffset(72f, 700f)
                lines.forEach {
                    s.showText(it)
                    s.newLineAtOffset(0f, -16f)
                }
                s.endText()
            }
            ByteArrayOutputStream().also { doc.save(it) }.toByteArray()
        }
}
