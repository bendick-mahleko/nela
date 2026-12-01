package de.nela.statements

// Layout approach adapted from ERIKA de/erika/reports/ReportPdf.kt (PDFBox, worker-rendered, hash in
// every footer; ADR 0002). NELA adds PDF/A-2b: embedded fonts, XMP metadata and an sRGB output intent.

import de.nela.calc.time.DateRange
import de.nela.contract.model.Calculation
import de.nela.contract.model.CalculationStatement
import de.nela.periods.PostalAddress
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.PDPage
import org.apache.pdfbox.pdmodel.PDPageContentStream
import org.apache.pdfbox.pdmodel.common.PDMetadata
import org.apache.pdfbox.pdmodel.common.PDRectangle
import org.apache.pdfbox.pdmodel.font.PDType0Font
import org.apache.pdfbox.pdmodel.graphics.color.PDOutputIntent
import org.apache.xmpbox.XMPMetadata
import org.apache.xmpbox.xml.XmpSerializer
import java.awt.color.ColorSpace
import java.awt.color.ICC_Profile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/** What every document of a statement version shares. */
data class DocumentHeader(
    val sender: Sender,
    val property: PostalAddress,
    val period: DateRange,
    val finalisedAt: OffsetDateTime,
    val number: Int,
    val correction: Boolean,
    /** Date of the version this one corrects. */
    val previousDate: LocalDate?,
    val ruleSetVersion: String,
    val engineVersion: String,
    val template: LetterTemplates,
    val contentHash: String,
) {
    val propertyLine: String get() = "${property.street}, ${property.postalCode} ${property.city}"
}

/** One tenant's PDF: cover letter, statement, § 35a list, prepayment letter and optionally the calculation steps. */
data class TenantDocument(
    val header: DocumentHeader,
    val tenant: TenantRow,
    val statement: CalculationStatement,
    val traceAppendix: Boolean,
    val vacancyInBuilding: Boolean,
    /** The tenancy runs on after the period, so new prepayments apply (CA-08). */
    val continues: Boolean,
)

data class LandlordDocument(
    val header: DocumentHeader,
    val view: Calculation,
    val tenants: List<TenantRow>,
)

/**
 * Renders the statement PDFs (OD-01 to OD-03, OD-05, CA-08) as PDF/A-2b with PDFBox. Every page names
 * the rule-set, engine and template versions and the SHA-256 of the frozen statement version.
 */
object StatementPdf {
    private const val MARGIN = 56f
    private const val SIZE = 10f
    private const val LEADING = 14f
    private val zone = ZoneId.of("Europe/Berlin")

    fun tenant(doc: TenantDocument): ByteArray = render(doc.header, title(doc.header, doc.tenant.tenantNames)) { tenantSections(doc) }

    /** All tenants' documents in one file, for printing. */
    fun bundle(docs: List<TenantDocument>): ByteArray {
        val header = docs.first().header
        return render(header, header.template.text("statement.title") + " – Druckfassung") {
            docs.forEachIndexed { i, d ->
                if (i > 0) newPage()
                tenantSections(d)
            }
        }
    }

    fun landlord(doc: LandlordDocument): ByteArray =
        render(doc.header, doc.header.template.text("landlord.title")) { landlordSections(doc) }

    private fun title(
        h: DocumentHeader,
        names: List<String>,
    ) = "${h.template.text(if (h.correction) "statement.titleCorrection" else "statement.title")} – ${names.joinToString(", ")}"

    private fun render(
        header: DocumentHeader,
        title: String,
        body: Writer.() -> Unit,
    ): ByteArray =
        PDDocument().use { pdf ->
            val created =
                GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
                    timeInMillis =
                        header.finalisedAt.toInstant().toEpochMilli()
                }
            pdfa(pdf, title, created)
            Writer(pdf, header).apply {
                body()
                close()
            }
            ByteArrayOutputStream().also { pdf.save(it) }.toByteArray()
        }

    /** PDF/A-2b: XMP metadata matching the document information, and an sRGB output intent. */
    private fun pdfa(
        pdf: PDDocument,
        title: String,
        created: Calendar,
    ) {
        pdf.documentInformation.apply {
            this.title = title
            creator = "NELA"
            producer = "NELA (Apache PDFBox)"
            creationDate = created
            modificationDate = created
        }
        val xmp = XMPMetadata.createXMPMetadata()
        xmp.createAndAddDublinCoreSchema().apply {
            this.title = title
            addCreator("NELA")
        }
        xmp.createAndAddXMPBasicSchema().apply {
            createDate = created
            modifyDate = created
            creatorTool = "NELA"
        }
        xmp.createAndAddAdobePDFSchema().producer = "NELA (Apache PDFBox)"
        xmp.createAndAddPDFAIdentificationSchema().apply {
            part = 2
            conformance = "B"
        }
        val bytes = ByteArrayOutputStream().also { XmpSerializer().serialize(xmp, it, true) }.toByteArray()
        pdf.documentCatalog.metadata = PDMetadata(pdf).apply { importXMPMetadata(bytes) }
        // Accessibility basics (NF-09): document language and the title shown instead of the file name.
        pdf.documentCatalog.language = "de-DE"
        pdf.documentCatalog.viewerPreferences =
            org.apache.pdfbox.pdmodel.interactive.viewerpreferences
                .PDViewerPreferences(
                    org.apache.pdfbox.cos
                        .COSDictionary(),
                ).apply { setDisplayDocTitle(true) }
        val icc = ICC_Profile.getInstance(ColorSpace.CS_sRGB).data
        pdf.documentCatalog.addOutputIntent(
            PDOutputIntent(pdf, ByteArrayInputStream(icc)).apply {
                info = "sRGB IEC61966-2.1"
                outputCondition = "sRGB IEC61966-2.1"
                outputConditionIdentifier = "sRGB IEC61966-2.1"
                registryName = "http://www.color.org"
            },
        )
    }

    private fun Writer.tenantSections(d: TenantDocument) {
        val h = d.header
        val t = h.template
        val s = d.statement
        val balance = BigDecimal(s.balance.amount)
        val from = date(h.period.start)
        val to = date(h.period.endInclusive)
        val names = d.tenant.tenantNames.joinToString(", ")
        val hasLabour = s.labour.isNotEmpty()
        val newPrepayments = s.suggestion != null && d.continues

        // Cover letter (OD-02).
        small(h.sender.addressLine)
        gap(4f)
        d.tenant.tenantNames.forEach { line(it) }
        val address = d.tenant.address?.takeIf { it.isNotBlank() }
        if (address != null) {
            address.lines().filter { it.isNotBlank() }.forEach { line(it.trim()) }
        } else {
            line(d.tenant.unitName)
            line(h.property.street)
            line("${h.property.postalCode} ${h.property.city}")
        }
        gap(24f)
        right("${h.sender.city}, ${date(h.finalisedAt.atZoneSameInstant(zone).toLocalDate())}")
        gap(12f)
        line(t.text(if (h.correction) "letter.subjectCorrection" else "letter.subject", "from" to from, "to" to to), bold = true)
        gap(10f)
        paragraph(t.text("letter.salutation", "names" to names))
        paragraph(t.text("letter.intro", "unit" to d.tenant.unitName, "property" to h.propertyLine, "from" to from, "to" to to))
        if (h.correction && h.previousDate != null) paragraph(t.text("letter.correction", "previous" to date(h.previousDate)))
        when {
            balance.signum() > 0 -> {
                paragraph(t.text("letter.backPayment", "amount" to euro(balance)))
                h.sender.iban?.let { iban ->
                    paragraph(
                        t.text(
                            "letter.backPaymentAccount",
                            "holder" to (h.sender.accountHolder ?: h.sender.name),
                            "iban" to Iban.grouped(iban),
                            "bank" to (h.sender.bankName?.let { " ($it)" } ?: ""),
                            "year" to h.period.endInclusive.year,
                            "unit" to d.tenant.unitName,
                        ),
                    )
                }
            }

            balance.signum() < 0 -> {
                paragraph(t.text("letter.refund", "amount" to euro(balance.negate())))
            }

            else -> {
                paragraph(t.text("letter.even"))
            }
        }
        if (newPrepayments) paragraph(t.text("letter.prepayment"))
        paragraph(t.text("letter.receipts"))
        paragraph(t.text("letter.objection"))
        gap(6f)
        line(t.text("letter.closing"))
        gap(18f)
        line(h.sender.name)
        listOfNotNull(h.sender.phone, h.sender.email).takeIf { it.isNotEmpty() }?.let { small(it.joinToString(" · ")) }
        gap(10f)
        val extra =
            listOfNotNull(
                if (hasLabour) t.text("labour.title") else null,
                if (newPrepayments) t.text("prepayment.title") else null,
                if (d.traceAppendix) t.text("trace.title") else null,
            ).joinToString("") { ", $it" }
        small(t.text("letter.enclosures", "extra" to extra))

        // The statement (OD-01, BR-09).
        newPage()
        line(t.text(if (h.correction) "statement.titleCorrection" else "statement.title"), bold = true, size = 15f)
        gap(4f)
        line(t.text("statement.period", "from" to from, "to" to to, "days" to h.period.days))
        line(t.text("statement.property", "property" to h.propertyLine))
        line(t.text("statement.unit", "unit" to d.tenant.unitName))
        line(t.text("statement.tenants", "names" to names))
        line(t.text("statement.billed", "from" to date(s.billedFrom), "to" to date(s.billedTo), "days" to s.days))
        gap(8f)
        columns(listOf(t.text("statement.colItem"), t.text("statement.colTotal"), t.text("statement.colShare")), bold = true)
        rule()
        s.lines.forEach { l ->
            columns(listOf(l.description, euro(l.itemTotal), euro(l.share.amount)))
            val total =
                l.totalKeyValue?.let { t.text("statement.keyDays", "value" to number(it), "unit" to l.keyUnit, "days" to l.periodDays) }
                    ?: if (l.tenantDays != null) {
                        t.text("statement.keyUnitDays", "value" to number(l.totalKeyUnits), "unit" to l.keyUnit)
                    } else {
                        "${number(l.totalKeyUnits)} ${l.keyUnit}"
                    }
            val own =
                if (l.tenantDays != null) {
                    t.text("statement.keyDays", "value" to number(l.tenantKeyValue), "unit" to l.keyUnit, "days" to l.tenantDays)
                } else {
                    t.text("statement.keyTotalValue", "value" to number(l.tenantKeyValue), "unit" to l.keyUnit)
                }
            small(t.text("statement.keyLine", "key" to l.keyLabel, "total" to total, "own" to own), indent = 10f)
        }
        rule()
        columns(listOf(t.text("statement.operatingCosts"), "", euro(s.operatingCosts)), bold = true)
        s.heating?.let { heating ->
            gap(10f)
            val heizkostenV =
                heating.basis == de.nela.contract.model.CalculationHeating.Basis.HEIZKOSTENV && t.has("statement.heatingTitleSplit")
            if (heizkostenV) {
                line(t.text("statement.heatingTitleSplit"), bold = true)
            } else {
                line(t.text("statement.heatingTitle", "provider" to (heating.provider ?: t.text("statement.meteringService"))), bold = true)
            }
            columns(listOf(t.text("statement.heating"), "", euro(heating.heating)))
            columns(listOf(t.text("statement.hotWater"), "", euro(heating.hotWater)))
            s.co2?.let { co2 ->
                val percent = BigDecimal(co2.landlordFraction).multiply(BigDecimal(100)).setScale(0, RoundingMode.HALF_UP)
                columns(listOf(t.text("statement.co2", "model" to co2.model, "percent" to percent), "", "− " + euro(co2.relief.amount)))
            }
            columns(listOf(t.text("statement.heatingTotal"), "", euro(s.heatingCosts)), bold = true)
            if (heating.splitByDays) small(t.text("statement.splitByDays"))
            if (heizkostenV) {
                // BR-09: how the tenant's heating share was calculated (the engine's formula, with names).
                heating.total.formula
                    ?.split("; ")
                    ?.forEach { small(it, indent = 10f) }
                small(t.text("statement.heatingSplitNote"))
            }
        }
        gap(10f)
        rule()
        columns(listOf(t.text("statement.total"), "", euro(s.totalCosts)))
        columns(listOf(t.text("statement.prepayments"), "", "− " + euro(s.prepayments.amount)))
        rule()
        columns(
            listOf(if (balance.signum() > 0) t.text("statement.backPayment") else t.text("statement.refund"), "", euro(balance.abs())),
            bold = true,
        )
        val notes =
            listOfNotNull(
                if (d.vacancyInBuilding) t.text("statement.noteVacancy") else null,
                if (s.lines.any { it.share.formula?.contains("nicht umlagefähig") == true }) t.text("statement.noteNotAgreed") else null,
            )
        if (notes.isNotEmpty()) {
            gap(10f)
            line(t.text("statement.notesTitle"), bold = true)
            notes.forEach { small(it) }
        }

        // § 35a EStG (OD-03).
        if (hasLabour) {
            newPage()
            line(t.text("labour.title"), bold = true, size = 13f)
            gap(4f)
            paragraph(t.text("labour.intro"))
            s.labour.forEach { l ->
                val description = s.lines.firstOrNull { it.costId == l.costId }?.description ?: l.category.value
                val kind = t.text(if (l.type.value == "TRADES") "labour.trades" else "labour.household")
                columns(listOf("$description – $kind", "", euro(l.amount)))
            }
            rule()
            columns(
                listOf(t.text("labour.total"), "", euro(s.labour.fold(BigDecimal.ZERO) { a, l -> a + BigDecimal(l.amount) })),
                bold = true,
            )
        }

        // New prepayments (CA-08).
        if (newPrepayments) {
            val p = s.suggestion!!
            newPage()
            line(t.text("prepayment.title"), bold = true, size = 13f)
            gap(4f)
            paragraph(t.text("prepayment.intro", "from" to from, "to" to to))
            columns(listOf(t.text("prepayment.colKind"), t.text("prepayment.colOld"), t.text("prepayment.colNew")), bold = true)
            rule()
            columns(listOf(t.text("prepayment.operating"), euro(p.currentOperatingCosts), euro(p.suggestedOperatingCosts)))
            columns(listOf(t.text("prepayment.heating"), euro(p.currentHeating), euro(p.suggestedHeating)))
            rule()
            columns(
                listOf(
                    t.text("prepayment.total"),
                    euro(BigDecimal(p.currentOperatingCosts) + BigDecimal(p.currentHeating)),
                    euro(BigDecimal(p.suggestedOperatingCosts) + BigDecimal(p.suggestedHeating)),
                ),
                bold = true,
            )
            if (BigDecimal(p.surchargePercent).signum() >
                0
            ) {
                paragraph(t.text("prepayment.surcharge", "percent" to number(p.surchargePercent)))
            }
        }

        // Calculation steps (optional, design decision N7).
        if (d.traceAppendix) {
            newPage()
            line(t.text("trace.title"), bold = true, size = 13f)
            gap(4f)
            paragraph(t.text("trace.intro"))
            s.lines.forEach { l -> l.share.formula?.let { small(it) } }
            s.heating
                ?.total
                ?.formula
                ?.let { small(it) }
            s.co2
                ?.relief
                ?.formula
                ?.let { small(it) }
            s.prepayments.formula?.let { small(it) }
            s.balance.formula?.let { small(it) }
        }
    }

    private fun Writer.landlordSections(d: LandlordDocument) {
        val h = d.header
        val t = h.template
        val l = d.view.landlord
        line(t.text("landlord.title"), bold = true, size = 15f)
        gap(4f)
        line(h.propertyLine)
        line(t.text("landlord.period", "from" to date(h.period.start), "to" to date(h.period.endInclusive)))
        gap(10f)
        line(t.text("landlord.costsTitle"), bold = true)
        wide(
            listOf(
                t.text("landlord.colItem"),
                t.text("landlord.colTotal"),
                t.text("landlord.colTenants"),
                t.text("landlord.colVacancy"),
                t.text("landlord.colLandlord"),
            ),
            bold = true,
        )
        rule()
        d.view.costs.forEach { c ->
            val tenants = c.tenants.values.fold(BigDecimal.ZERO) { a, v -> a + BigDecimal(v) }
            wide(listOf(c.description, euro(c.total), euro(tenants), euro(c.vacancy), euro(c.landlord)))
        }
        gap(10f)
        line(t.text("landlord.summaryTitle"), bold = true)
        listOf(
            "landlord.totalCosts" to l.totalCosts,
            "landlord.recovered" to l.recoveredFromTenants,
            "landlord.vacancy" to l.vacancy,
            "landlord.nonPassable" to l.nonPassable,
            "landlord.notAgreed" to l.notAgreed,
            "landlord.unallocated" to l.unallocated,
            "landlord.co2" to l.co2,
            "landlord.rounding" to l.roundingDifference,
        ).forEach { (key, value) -> columns(listOf(t.text(key), "", euro(value))) }
        rule()
        columns(listOf(t.text("landlord.share"), "", euro(l.landlordShare)), bold = true)
        gap(10f)
        line(t.text("landlord.tenantsTitle"), bold = true)
        d.tenants.forEach { tenant ->
            val text =
                if (tenant.balance.signum() >
                    0
                ) {
                    t.text("landlord.backPayment", "amount" to euro(tenant.balance))
                } else {
                    t.text(
                        "landlord.refund",
                        "amount" to euro(tenant.balance.abs()),
                    )
                }
            columns(listOf("${tenant.unitName} – ${tenant.tenantNames.joinToString(", ")}", "", text))
        }
        gap(10f)
        small(t.text("landlord.taxNote"))
    }

    fun euro(amount: String): String = euro(BigDecimal(amount))

    fun euro(amount: BigDecimal): String {
        val scaled = amount.setScale(2, RoundingMode.HALF_UP)
        val negative = scaled.signum() < 0
        val plain = scaled.abs().toPlainString()
        val (whole, fraction) = plain.split('.').let { it[0] to it[1] }
        val grouped =
            whole
                .reversed()
                .chunked(3)
                .joinToString(".")
                .reversed()
        return "${if (negative) "-" else ""}$grouped,$fraction €"
    }

    fun number(value: String): String {
        val parts = value.split('.')
        val grouped =
            parts[0]
                .reversed()
                .chunked(3)
                .joinToString(".")
                .reversed()
        return if (parts.size > 1) "$grouped,${parts[1]}" else grouped
    }

    fun date(d: LocalDate): String = "%02d.%02d.%04d".format(d.dayOfMonth, d.monthValue, d.year)

    /** Writes text top-down with automatic page breaks; the footer goes on every page. */
    private class Writer(
        val pdf: PDDocument,
        val header: DocumentHeader,
    ) {
        private val regular = font("LiberationSans-Regular.ttf")
        private val bold = font("LiberationSans-Bold.ttf")
        private val width = PDRectangle.A4.width - 2 * MARGIN
        private var out: PDPageContentStream
        private var y = 0f
        private var pageNumber = 0

        init {
            out = openPage()
        }

        private fun font(name: String): PDType0Font =
            (
                Writer::class.java.getResourceAsStream(
                    "/liberation/$name",
                ) ?: error("Font $name missing")
            ).use { PDType0Font.load(pdf, it, true) }

        private fun openPage(): PDPageContentStream {
            val page = PDPage(PDRectangle.A4)
            pdf.addPage(page)
            pageNumber++
            val stream = PDPageContentStream(pdf, page)
            stream.setNonStrokingColor(0f, 0f, 0f)
            stream.setStrokingColor(0f, 0f, 0f)
            y = PDRectangle.A4.height - MARGIN
            val footer =
                header.template.text(
                    "footer",
                    "rules" to header.ruleSetVersion,
                    "engine" to header.engineVersion,
                    "template" to header.template.version,
                    "number" to header.number,
                    "hash" to header.contentHash,
                    "page" to pageNumber,
                )
            wrap(footer, regular, 6.5f, width).forEachIndexed { i, part ->
                stream.beginText()
                stream.setFont(regular, 6.5f)
                stream.newLineAtOffset(MARGIN, 34f - i * 8f)
                stream.showText(part)
                stream.endText()
            }
            return stream
        }

        fun newPage() {
            out.close()
            out = openPage()
        }

        private fun ensure(height: Float) {
            if (y - height < 64f) newPage()
        }

        fun line(
            text: String,
            bold: Boolean = false,
            size: Float = SIZE,
            indent: Float = 0f,
        ) {
            val f = if (bold) this.bold else regular
            for (part in wrap(clean(text), f, size, width - indent)) {
                val lead = if (size > SIZE) size + 6f else size + 4f
                ensure(lead)
                show(part, f, size, MARGIN + indent, y - size)
                y -= lead
            }
        }

        fun small(
            text: String,
            indent: Float = 0f,
        ) = line(text, size = 8f, indent = indent)

        fun paragraph(text: String) {
            line(text)
            gap(6f)
        }

        fun right(text: String) {
            ensure(LEADING)
            show(clean(text), regular, SIZE, MARGIN + width - regular.getStringWidth(clean(text)) / 1000 * SIZE, y - SIZE)
            y -= LEADING
        }

        fun gap(points: Float) {
            y -= points
        }

        fun rule() {
            ensure(6f)
            out.setLineWidth(0.5f)
            out.moveTo(MARGIN, y - 2f)
            out.lineTo(MARGIN + width, y - 2f)
            out.stroke()
            y -= 6f
        }

        /** A text column and two right-aligned amount columns. */
        fun columns(
            cells: List<String>,
            bold: Boolean = false,
        ) = table(cells, listOf(width - 190f, 95f, 95f), bold)

        /** A text column and four amount columns (landlord summary). */
        fun wide(
            cells: List<String>,
            bold: Boolean = false,
        ) = table(cells, listOf(width - 300f, 75f, 75f, 75f, 75f), bold)

        private fun table(
            cells: List<String>,
            widths: List<Float>,
            bold: Boolean,
        ) {
            val f = if (bold) this.bold else regular
            val first = wrap(clean(cells[0]), f, SIZE, widths[0] - 8f)
            ensure(first.size * LEADING)
            var x = MARGIN + widths[0]
            for (i in 1 until cells.size) {
                val text = clean(cells[i])
                x += widths[i]
                if (text.isNotEmpty()) show(text, f, SIZE, x - f.getStringWidth(text) / 1000 * SIZE, y - SIZE)
            }
            first.forEach { part ->
                show(part, f, SIZE, MARGIN, y - SIZE)
                y -= LEADING
            }
        }

        private fun show(
            text: String,
            font: PDType0Font,
            size: Float,
            x: Float,
            baseline: Float,
        ) {
            out.beginText()
            out.setFont(font, size)
            out.newLineAtOffset(x, baseline)
            out.showText(text)
            out.endText()
        }

        fun close() = out.close()

        private val encodable = HashMap<Char, Boolean>()

        /** Characters the font has no glyph for become "?". */
        private fun clean(s: String): String =
            buildString {
                for (ch in s.replace('\t', ' ').replace('\n', ' ')) {
                    val ok = ch >= ' ' && encodable.getOrPut(ch) { runCatching { regular.encode(ch.toString()) }.isSuccess }
                    append(if (ok) ch else '?')
                }
            }

        private fun wrap(
            s: String,
            font: PDType0Font,
            size: Float,
            max: Float,
        ): List<String> {
            val lines = mutableListOf<String>()
            var current = ""
            for (word in s.split(' ')) {
                val candidate = if (current.isEmpty()) word else "$current $word"
                if (font.getStringWidth(candidate) / 1000 * size <= max || current.isEmpty()) {
                    current = candidate
                } else {
                    lines += current
                    current = word
                }
            }
            lines += current
            return lines
        }
    }
}
