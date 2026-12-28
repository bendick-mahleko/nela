package de.nela.costs

import de.nela.calc.model.CostCategory
import de.nela.platform.scan.ClamAvScanner
import de.nela.platform.scan.ScanResult
import de.nela.platform.scan.VirusScanUnavailableException
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Unit tests for the receipt checks that need no containers. */
class ReceiptRulesTest {
    @Test
    fun `stored names carry the extension of the checked type and no hidden characters`() {
        assertEquals("Nebenkosten.xml", FileTypes.storedName("Nebenkosten.hta", "application/xml", "beleg"))
        assertEquals("rechnung.pdf", FileTypes.storedName("C:\\Temp\\rechnung.PDF", "application/pdf", "beleg"))
        assertEquals("scan.jpg", FileTypes.storedName("scan", "image/jpeg", "beleg"))
        assertEquals("Fotoexe.png", FileTypes.storedName("Foto\u202Eexe.png", "image/png", "beleg"))
        assertEquals("beleg.pdf", FileTypes.storedName("/.pdf", "application/pdf", "beleg"))
        assertEquals("a.b.pdf", FileTypes.storedName("a.b.exe", "application/pdf", "beleg"))
    }

    @Test
    fun `XML must be well-formed and without a DOCTYPE, HEIC must have a HEIF brand`() {
        assertFalse(FileTypes.matches("application/xml", "<HTA:APPLICATION/><script>x</script>".toByteArray()))
        assertFalse(FileTypes.matches("application/xml", "<?xml version=\"1.0\"?><!DOCTYPE a [<!ENTITY e \"x\">]><a>&e;</a>".toByteArray()))
        assertFalse(FileTypes.matches("application/xml", "<a>".toByteArray()))
        assertFalse(FileTypes.matches("image/heic", "\u0000\u0000\u0000\u0018ftypisom".toByteArray(Charsets.ISO_8859_1)))
    }

    @Test
    fun `file content must match the declared type`() {
        assertTrue(FileTypes.matches("application/pdf", "%PDF-1.7\n".toByteArray()))
        assertFalse(FileTypes.matches("application/pdf", "<?xml version".toByteArray()))
        assertTrue(FileTypes.matches("application/xml", "\uFEFF  <?xml version=\"1.0\"?><a/>".toByteArray()))
        assertTrue(FileTypes.matches("text/xml", "<Invoice/>".toByteArray()))
        assertFalse(FileTypes.matches("application/xml", "%PDF-".toByteArray()))
        assertTrue(FileTypes.matches("image/jpeg", byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertTrue(FileTypes.matches("image/webp", "RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)))
        assertTrue(FileTypes.matches("image/heic", "\u0000\u0000\u0000\u0018ftypheic".toByteArray(Charsets.ISO_8859_1)))
        assertFalse(FileTypes.matches("image/png", ByteArray(0)))
        assertFalse(FileTypes.matches("application/zip", "PK".toByteArray()))
    }

    @Test
    fun `supplier names suggest a category, waste water before water`() {
        assertEquals(CostCategory.ENTWAESSERUNG, CategorySuggester.byName("Kommunale Abwasser Leipzig"))
        assertEquals(CostCategory.WASSERVERSORGUNG, CategorySuggester.byName("Leipziger Wasserwerke GmbH"))
        assertEquals(CostCategory.SCHORNSTEINREINIGUNG, CategorySuggester.byName("Bezirksschornsteinfeger Meier"))
        assertEquals(CostCategory.STRASSENREINIGUNG_MUELL, CategorySuggester.byName("Stadtreinigung Leipzig"))
        assertEquals(CostCategory.VERSICHERUNG, CategorySuggester.byName("Gebäudeversicherung AG"))
        assertNull(CategorySuggester.byName("Müller & Söhne Elektro"))
        assertEquals(CostCategory.AUFZUG, CategorySuggester.byName("Lift Service Nord"))
        assertNull(CategorySuggester.byName("Liftinger Malerbetrieb"))
    }

    @Test
    fun `ClamAV replies are understood, anything else is an error, never clean`() {
        assertEquals(ScanResult.Clean, ClamAvScanner.parse("stream: OK"))
        assertEquals(ScanResult.Infected("Win.Test.EICAR_HDB-1"), ClamAvScanner.parse("stream: Win.Test.EICAR_HDB-1 FOUND"))
        assertFailsWith<VirusScanUnavailableException> { ClamAvScanner.parse("INSTREAM size limit exceeded. ERROR") }
        assertFailsWith<VirusScanUnavailableException> { ClamAvScanner.parse("") }
    }

    @Test
    fun `consumption keys name a tenancy or a vacancy`() {
        assertTrue(CostsService.CONSUMER.matches("6f1c2a52-8c55-4a0f-9a3e-2b8f4b1d9e10"))
        assertTrue(CostsService.CONSUMER.matches("vacancy:6f1c2a52-8c55-4a0f-9a3e-2b8f4b1d9e10"))
        assertFalse(CostsService.CONSUMER.matches("vacancy:abc"))
    }
}
