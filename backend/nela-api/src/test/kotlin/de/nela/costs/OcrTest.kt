package de.nela.costs

import de.nela.platform.csv.GermanCsv
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.font.PDType1Font
import org.apache.pdfbox.pdmodel.font.Standard14Fonts
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertNull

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
    fun `German CSV values`() {
        assertEquals(LocalDate.of(2027, 12, 31), GermanCsv.date("31.12.2027"))
        assertEquals(LocalDate.of(2027, 12, 31), GermanCsv.date("2027-12-31"))
        assertNull(GermanCsv.date("31.13.2027"))
        assertEquals(BigDecimal("1234.50"), GermanCsv.amount("1.234,5"))
        assertNull(GermanCsv.amount("-5,00"))
        assertEquals(listOf("a;b", "c"), GermanCsv.split("\"a;b\";c"))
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
