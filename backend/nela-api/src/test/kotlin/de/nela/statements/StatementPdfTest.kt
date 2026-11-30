package de.nela.statements

import de.nela.calc.StatementEngine
import de.nela.calc.model.AllocationKey
import de.nela.calc.model.Co2Input
import de.nela.calc.model.Cost
import de.nela.calc.model.CostCategory
import de.nela.calc.model.CostId
import de.nela.calc.model.HeatingInput
import de.nela.calc.model.HeatingResult
import de.nela.calc.model.LabourType
import de.nela.calc.model.PeriodInput
import de.nela.calc.model.Prepayment
import de.nela.calc.model.Property
import de.nela.calc.model.RentalUnit
import de.nela.calc.model.SuggestionOptions
import de.nela.calc.model.Tenancy
import de.nela.calc.model.TenancyId
import de.nela.calc.model.UnitId
import de.nela.calc.rules.NelaRuleSets
import de.nela.calc.time.DateRange
import de.nela.contract.model.Calculation
import de.nela.periods.CalculationService
import de.nela.periods.CalculationView
import de.nela.periods.DraftCalculation
import de.nela.periods.PeriodContext
import de.nela.periods.PeriodRow
import de.nela.periods.PeriodState
import de.nela.periods.PostalAddress
import de.nela.properties.UnitData
import de.nela.properties.UnitRow
import de.nela.tenancies.PrepaymentData
import de.nela.tenancies.TenancyData
import de.nela.tenancies.TenancyRow
import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.junit.jupiter.api.Test
import org.verapdf.gf.foundry.VeraGreenfieldFoundryProvider
import org.verapdf.pdfa.Foundries
import org.verapdf.pdfa.flavours.PDFAFlavour
import org.verapdf.pdfa.results.TestAssertion
import java.io.ByteArrayInputStream
import java.math.BigDecimal
import java.nio.file.Files
import java.nio.file.Path
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Build plan Stage 7 PDF tests: PDF/A-2b checked with veraPDF, the mandatory content of a statement
 * (BR-09, OD-01 to OD-03, CA-08), a text layout snapshot, and a 10-unit set in under 5 s (NF-08).
 * The rendered samples go to build/statement-samples for the lawyer's template review.
 */
class StatementPdfTest {
    private val update = System.getProperty("nela.updateSnapshots") == "true"
    private val snapshots: Path = Path.of("src/test/resources/statement-snapshots")

    @Test
    fun `tenant, landlord and print documents are PDF-A-2b`() {
        val set = StatementFixtures.documents(units = 3)
        for ((name, pdf) in listOf(
            "tenant" to StatementPdf.tenant(set.tenants.first()),
            "landlord" to StatementPdf.landlord(set.landlord),
            "bundle" to StatementPdf.bundle(set.tenants),
        )) {
            val failures = pdfa(pdf)
            assertTrue(failures.isEmpty(), "$name is not PDF/A-2b: $failures")
        }
    }

    @Test
    fun `a tenant's statement has every mandatory item`() {
        val set = StatementFixtures.documents(units = 3)
        val doc = set.tenants.first { it.statement.labour.isNotEmpty() && it.statement.suggestion != null }
        val text = text(StatementPdf.tenant(doc))
        val s = doc.statement

        // Cover letter (OD-02): result, payment or refund, objection period, receipts.
        assertContains(text, "Betriebskostenabrechnung für den Zeitraum 01.01.2027 bis 31.12.2027")
        assertContains(text, if (BigDecimal(s.balance.amount).signum() > 0) "Nachzahlung von" else "Guthaben von")
        assertContains(text, "§ 556 Abs. 3 Satz 5 BGB")
        assertContains(text, "Belege")
        assertContains(text, "DE89 3704 0044 0532 0130 00".takeIf { BigDecimal(s.balance.amount).signum() > 0 } ?: "Guthaben")

        // The statement (BR-09): period, every item with total, key, total and own key units, share.
        assertContains(text, "Abrechnungszeitraum: 01.01.2027 bis 31.12.2027 (365 Tage)")
        s.lines.forEach { l ->
            assertContains(text, l.description)
            assertContains(text, StatementPdf.euro(l.itemTotal))
            assertContains(text, StatementPdf.euro(l.share.amount))
            assertContains(text, "Verteilung nach ${l.keyLabel}")
        }
        assertContains(text, "Gesamt 210 m² × 365 Tage")
        assertContains(text, "Heiz- und Warmwasserkosten laut Messdienst Beispiel")
        assertContains(text, "CO2-Kosten")
        assertContains(text, "Abzüglich Ihrer Vorauszahlungen")
        assertContains(text, StatementPdf.euro(s.prepayments.amount))
        assertContains(text, StatementPdf.euro(BigDecimal(s.balance.amount).abs()))

        // § 35a list (OD-03) and the prepayment letter (CA-08).
        assertContains(text, "Aufstellung nach § 35a EStG")
        assertContains(text, "Haushaltsnahe Dienstleistung")
        assertContains(text, "Anpassung der monatlichen Vorauszahlungen")
        assertContains(text, StatementPdf.euro(s.suggestion!!.suggestedOperatingCosts))

        // Every page: versions and the SHA-256 of the frozen version.
        assertContains(text, "Regelwerk 2027.1.0")
        assertContains(text.replace(Regex("\\s+"), " "), "SHA-256 ${doc.header.contentHash}")
    }

    @Test
    fun `the calculation steps are added only when the setting is on`() {
        val set = StatementFixtures.documents(units = 3)
        val doc = set.tenants.first()
        assertTrue("Anhang: Rechenweg" !in text(StatementPdf.tenant(doc)))
        val withTrace = text(StatementPdf.tenant(doc.copy(traceAppendix = true)))
        assertContains(withTrace, "Anhang: Rechenweg")
        assertContains(withTrace, "Tage")
    }

    @Test
    fun `the landlord summary adds up to the tenants' statements plus the landlord's share (OD-05)`() {
        val set = StatementFixtures.documents(units = 3)
        val view = set.landlord.view
        val tenants = view.statements.fold(BigDecimal.ZERO) { a, s -> a + BigDecimal(s.totalCosts) }
        val l = view.landlord
        assertEquals(BigDecimal(l.recoveredFromTenants), tenants)
        assertEquals(BigDecimal(l.totalCosts), tenants + BigDecimal(l.landlordShare))

        val text = text(StatementPdf.landlord(set.landlord))
        assertContains(text, StatementPdf.euro(l.totalCosts))
        assertContains(text, StatementPdf.euro(l.landlordShare))
        val csv = LandlordCsv.render(set.landlord)
        assertTrue(csv.startsWith(Char(0xFEFF).toString()))
        assertContains(csv, "Gesamtkosten;${l.totalCosts.replace('.', ',')}")
        assertContains(csv, "Ihr Anteil;${l.landlordShare.replace('.', ',')}")
    }

    @Test
    fun `the layout matches its snapshot`() {
        val set = StatementFixtures.documents(units = 3)
        val samples = Path.of("build/statement-samples").also { Files.createDirectories(it) }
        val rendered =
            mapOf(
                "mieter-1" to StatementPdf.tenant(set.tenants[0]),
                "mieter-2-korrektur" to
                    StatementPdf.tenant(
                        set.tenants[1].copy(
                            header = set.tenants[1].header.copy(correction = true, number = 2, previousDate = LocalDate.of(2028, 3, 1)),
                        ),
                    ),
                "vermieter" to StatementPdf.landlord(set.landlord),
            )
        rendered.forEach { (name, pdf) ->
            Files.write(samples.resolve("$name.pdf"), pdf)
            val file = snapshots.resolve("$name.txt")
            val layout = text(pdf).replace("\r\n", "\n")
            if (update || !Files.exists(file)) {
                Files.createDirectories(snapshots)
                Files.writeString(file, layout)
                if (!update) fail("$name: snapshot was missing and has been written; review and commit it")
            } else {
                assertEquals(Files.readString(file).replace("\r\n", "\n"), layout, "$name: layout differs from its snapshot")
            }
        }
        Files.write(samples.resolve("vermieter.csv"), LandlordCsv.render(set.landlord).toByteArray())
    }

    @Test
    fun `a 10-unit set renders in under 5 seconds (NF-08)`() {
        val set = StatementFixtures.documents(units = 10)
        StatementPdf.tenant(set.tenants.first()) // warm up fonts and classes
        val start = System.nanoTime()
        set.tenants.forEach { StatementPdf.tenant(it) }
        StatementPdf.landlord(set.landlord)
        StatementPdf.bundle(set.tenants)
        val seconds = (System.nanoTime() - start) / 1e9
        assertTrue(seconds < 5.0, "10-unit set took $seconds s")
    }

    private fun assertContains(
        text: String,
        expected: String,
    ) = assertTrue(expected in text, "missing \"$expected\" in:\n$text")

    companion object {
        init {
            VeraGreenfieldFoundryProvider.initialise()
        }

        fun text(pdf: ByteArray): String = Loader.loadPDF(pdf).use { PDFTextStripper().apply { sortByPosition = true }.getText(it) }

        fun pdfa(pdf: ByteArray): List<String> =
            Foundries.defaultInstance().use { foundry ->
                foundry.createParser(ByteArrayInputStream(pdf), PDFAFlavour.PDFA_2_B).use { parser ->
                    foundry
                        .createValidator(PDFAFlavour.PDFA_2_B, false)
                        .validate(parser)
                        .testAssertions
                        .filter { it.status == TestAssertion.Status.FAILED }
                        .map { "${it.ruleId.clause}-${it.ruleId.testNumber}: ${it.message}" }
                        .distinct()
                }
            }
    }
}

/** A statement version built from a hand-made house, the way the render job sees it. */
object StatementFixtures {
    data class Set(
        val tenants: List<TenantDocument>,
        val landlord: LandlordDocument,
        val view: Calculation,
    )

    private val period = DateRange(LocalDate.of(2027, 1, 1), LocalDate.of(2027, 12, 31))

    fun documents(units: Int): Set {
        val draft = draft(units)
        val view = CalculationView.api(draft)
        val header =
            DocumentHeader(
                sender =
                    Sender(
                        "Erika Vermieterin",
                        "Lindenstraße 1",
                        "04109",
                        "Leipzig",
                        "erika@example.org",
                        "0341 123456",
                        "DE89370400440532013000",
                        null,
                        "Beispielbank",
                    ),
                property = PostalAddress("Lindenstraße 5", "04109", "Leipzig"),
                period = period,
                finalisedAt = OffsetDateTime.of(2028, 3, 15, 9, 30, 0, 0, ZoneOffset.UTC),
                number = 1,
                correction = false,
                previousDate = null,
                ruleSetVersion = view.ruleSetVersion,
                engineVersion = view.engineVersion,
                template = LetterTemplates.CURRENT,
                contentHash = CalculationService.sha256(draft.input.toString()),
            )
        val tenants =
            view.statements.mapIndexed { i, s ->
                val row =
                    TenantRow(
                        UUID.nameUUIDFromBytes("ts$i".toByteArray()),
                        UUID(0, 1),
                        s.tenancyId,
                        i,
                        s.unitName,
                        s.tenantNames,
                        if (i ==
                            0
                        ) {
                            "Postfach 12\n04001 Leipzig"
                        } else {
                            null
                        },
                        null,
                        BigDecimal(s.balance.amount),
                    )
                val tenancy = draft.input.tenancies.first { it.id.value == s.tenancyId.toString() }
                TenantDocument(
                    header,
                    row,
                    s,
                    traceAppendix = false,
                    vacancyInBuilding = true,
                    continues =
                        tenancy.end?.isAfter(period.endInclusive) ?: true,
                )
            }
        return Set(tenants, LandlordDocument(header, view, tenants.map { it.tenant }), view)
    }

    private fun id(name: String): UUID = UUID.nameUUIDFromBytes(name.toByteArray())

    private fun draft(count: Int): DraftCalculation {
        val propertyId = id("property")
        val areas = (1..count).map { BigDecimal(if (count == 3) listOf(72, 58, 80)[it - 1] else 50 + it * 3) }
        val total = areas.fold(BigDecimal.ZERO, BigDecimal::add)
        val unitRows =
            (1..count).map { n ->
                UnitRow(
                    id("unit$n"),
                    propertyId,
                    UnitData(
                        if (n ==
                            1
                        ) {
                            "Erdgeschoss"
                        } else {
                            "Wohnung $n"
                        },
                        null,
                        areas[n - 1],
                        2,
                        null,
                        emptyMap(),
                    ),
                    0,
                )
            }
        val tenancyRows =
            unitRows.flatMapIndexed { i, u ->
                fun t(
                    name: String,
                    start: LocalDate,
                    end: LocalDate?,
                ) = TenancyRow(
                    id("tenancy-$name"),
                    u.id,
                    TenancyData(
                        listOf(name),
                        null,
                        null,
                        start,
                        end,
                        null,
                        listOf(PrepaymentData(start, BigDecimal("150.00"), BigDecimal("90.00"))),
                        null,
                    ),
                    0,
                )
                if (i == 0) {
                    listOf(
                        t("Anna Erdmann", LocalDate.of(2024, 1, 1), LocalDate.of(2027, 4, 30)),
                        t("Dora Neu", LocalDate.of(2027, 6, 1), null),
                    )
                } else {
                    listOf(t("Mieter ${i + 1}", LocalDate.of(2023, 1, 1), null))
                }
            }
        val input =
            PeriodInput(
                property = Property(total, energySource = "ERDGAS"),
                units = unitRows.map { RentalUnit(UnitId(it.id.toString()), it.data.name, it.data.livingArea, 2) },
                tenancies =
                    tenancyRows.map {
                        Tenancy(
                            TenancyId(it.id.toString()),
                            UnitId(it.unitId.toString()),
                            it.data.tenantNames,
                            it.data.startDate,
                            it.data.endDate,
                            prepayments = it.data.prepayments.map { p -> Prepayment(p.validFrom, p.operatingCosts, p.heating) },
                        )
                    },
                costs =
                    listOf(
                        Cost(
                            CostId(id("c1").toString()),
                            CostCategory.GRUNDSTEUER,
                            "Grundsteuer",
                            total * BigDecimal(10),
                            key = AllocationKey.LivingArea,
                        ),
                        Cost(
                            CostId(id("c2").toString()),
                            CostCategory.WASSERVERSORGUNG,
                            "Wasser und Abwasser",
                            BigDecimal("1840.00"),
                            key = AllocationKey.Occupants,
                        ),
                        Cost(
                            CostId(id("c3").toString()),
                            CostCategory.HAUSWART,
                            "Hausmeister",
                            BigDecimal("1000.00"),
                            passableAmount = BigDecimal("700.00"),
                            labourAmount = BigDecimal("600.00"),
                            labourType = LabourType.HOUSEHOLD_SERVICES,
                            key = AllocationKey.LivingArea,
                        ),
                        Cost(
                            CostId(id("c4").toString()),
                            CostCategory.VERSICHERUNG,
                            "Gebäudeversicherung",
                            BigDecimal("730.00"),
                            billedFrom = LocalDate.of(2026, 7, 1),
                            billedTo = LocalDate.of(2027, 6, 30),
                            key = AllocationKey.Units,
                        ),
                    ),
                heating =
                    HeatingInput(
                        unitRows.map {
                            HeatingResult(UnitId(it.id.toString()), null, BigDecimal("1000.00"), BigDecimal("250.00"))
                        },
                        "Messdienst Beispiel",
                    ),
                co2 = Co2Input(BigDecimal("420.00"), total * BigDecimal(17)),
                period = period,
                suggestion = SuggestionOptions(BigDecimal("5")),
            )
        val periodRow = PeriodRow(id("period"), propertyId, period, "2027.1.0", PeriodState.FINAL)
        val result = StatementEngine.create().calculate(input, NelaRuleSets.all.byVersion("2027.1.0"))
        return DraftCalculation(PeriodContext(periodRow, unitRows, tenancyRows), input, CalculationService.hash(input, "2027.1.0"), result)
    }
}
