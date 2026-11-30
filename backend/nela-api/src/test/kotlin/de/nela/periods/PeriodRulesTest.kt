package de.nela.periods

import de.nela.calc.time.DateRange
import de.nela.contract.model.WarningTargetKind
import de.nela.periods.web.CalculationMapper
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Unit tests for the heating CSV, vacancy gaps and warning targets (Stage 6). */
class PeriodRulesTest {
    @Test
    fun `amounts are read the way German spreadsheets write them`() {
        assertEquals(BigDecimal("1234.56"), HeatingCsv.amount("1.234,56"))
        assertEquals(BigDecimal("1234.56"), HeatingCsv.amount("1234,56"))
        assertEquals(BigDecimal("1234.50"), HeatingCsv.amount("1234.5"))
        assertEquals(BigDecimal("1234.00"), HeatingCsv.amount("1.234"))
        assertEquals(BigDecimal("12.00"), HeatingCsv.amount(" 12 € "))
        assertNull(HeatingCsv.amount("-5,00"))
        assertNull(HeatingCsv.amount("1,234"))
        assertNull(HeatingCsv.amount("zwölf"))
    }

    @Test
    fun `cells are split at semicolons or tabs, honouring quotes`() {
        assertEquals(listOf("Erdgeschoss", "", "900,00", "300,00"), HeatingCsv.split("Erdgeschoss;;900,00;300,00"))
        assertEquals(listOf("Haus; links", "Meier \"jun.\"", "1"), HeatingCsv.split("\"Haus; links\";\"Meier \"\"jun.\"\"\";1"))
        assertEquals(listOf("EG", "", "1,00", "2,00"), HeatingCsv.split("EG\t\t1,00\t2,00"))
    }

    @Test
    fun `the template round-trips, and blank template lines are ignored`() {
        val template = HeatingCsv.template(listOf("Erdgeschoss", "Haus; links"))
        assertTrue(template.startsWith(HeatingCsv.BOM))
        val parsed = HeatingCsv.parse(template)
        assertEquals(emptyList(), parsed.rows)
        assertEquals(emptyList(), parsed.errors)
        assertNull(parsed.provider)

        val filled =
            template
                .replace(
                    "Erdgeschoss;;;",
                    "Erdgeschoss;;900,00;",
                ).replace("\"Haus; links\";;;", "\"Haus; links\";Meier;1,00;2,00")
        val rows =
            HeatingCsv.parse(filled.replace("Messdienst;", "Messdienst;Techem")).let {
                assertEquals("Techem", it.provider)
                it.rows
            }
        assertEquals(listOf("Erdgeschoss", "Haus; links"), rows.map { it.unit })
        assertEquals(listOf(null, "Meier"), rows.map { it.tenant })
        assertEquals(BigDecimal("0"), rows[0].hotWater.stripTrailingZeros())
    }

    @Test
    fun `lines with too few columns or bad amounts are reported with their line number`() {
        val parsed = HeatingCsv.parse("Einheit;Mieter;Heizkosten;Warmwasser\nEG\nOG;;viel;\n;;1,00;")
        assertEquals(listOf(2 to "MISSING_COLUMNS", 3 to "INVALID_AMOUNT", 4 to "UNKNOWN_UNIT"), parsed.errors.map { it.line to it.code })
    }

    @Test
    fun `vacancy gaps are the days without a tenancy`() {
        val year = DateRange(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 12, 31))

        fun r(
            a: String,
            b: String,
        ) = DateRange(LocalDate.parse(a), LocalDate.parse(b))
        assertEquals(listOf(year), CalculationService.gaps(year, emptyList()))
        assertEquals(emptyList(), CalculationService.gaps(year, listOf(year)))
        assertEquals(
            listOf(r("2027-01-01", "2027-03-31"), r("2027-07-01", "2027-07-31")),
            CalculationService.gaps(year, listOf(r("2027-08-01", "2027-12-31"), r("2027-04-01", "2027-06-30"))),
        )
    }

    @Test
    fun `warnings point at the record to fix`() {
        val id = UUID.randomUUID()
        assertEquals(WarningTargetKind.COST to id, CalculationMapper.target("COST_WITHOUT_KEY", "cost/$id"))
        assertEquals(WarningTargetKind.COST to id, CalculationMapper.target("CONSUMPTION_UNKNOWN_CONSUMER", "cost/$id/vacancy:x"))
        assertEquals(WarningTargetKind.HEATING to id, CalculationMapper.target("HEATING_SPLIT_WITHOUT_READING", "unit/$id"))
        assertEquals(WarningTargetKind.TENANCY to id, CalculationMapper.target("PREPAYMENTS_MISSING", "tenancy/$id"))
        assertEquals(WarningTargetKind.PROPERTY to null, CalculationMapper.target("AREA_MISMATCH", "property"))
        assertEquals(WarningTargetKind.CO2 to null, CalculationMapper.target("CO2_SPLIT_MISSING", "co2"))
        assertEquals(null to null, CalculationMapper.target("X", null))
    }

    @Test
    fun `money has two places and key values no trailing zeros`() {
        assertEquals("720.00", CalculationMapper.money(BigDecimal("720")))
        assertEquals("0.01", CalculationMapper.money(BigDecimal("0.005")))
        assertEquals("72", CalculationMapper.plain(BigDecimal("72.0000")))
        assertEquals("1000", CalculationMapper.plain(BigDecimal("1E+3")))
        assertEquals("0.2", CalculationMapper.plain(BigDecimal("0.2000")))
    }
}
