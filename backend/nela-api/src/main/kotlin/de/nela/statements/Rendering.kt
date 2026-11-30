package de.nela.statements

import de.nela.contract.model.Calculation
import de.nela.periods.CalculationService
import de.nela.periods.PeriodInputJson
import de.nela.platform.jobs.JobContext
import de.nela.platform.jobs.JobHandler
import de.nela.platform.storage.ObjectKeys
import de.nela.platform.storage.ObjectStorage
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.time.ZoneId
import java.util.UUID

/**
 * Renders the documents of a frozen statement version in the worker: one PDF per tenant, the
 * landlord summary as PDF and CSV, and a print bundle. Idempotent: each file is stored under its
 * content hash and recorded once; a retry skips what already exists.
 */
@Component
class RenderStatementJob(
    private val repository: StatementRepository,
    private val storage: ObjectStorage,
    private val json: JsonMapper,
) : JobHandler<RenderStatementJob.Payload> {
    data class Payload(
        val versionId: UUID,
    )

    override val type = TYPE
    override val payloadType = Payload::class.java

    override fun handle(
        payload: Payload,
        context: JobContext,
    ) {
        val version = repository.find(payload.versionId) ?: return
        val existing = repository.documents(version.id)
        val sources = sources(version, repository, json)
        sources.tenants.forEach { doc ->
            if (existing.none { it.kind == DocumentKind.TENANT && it.tenantStatementId == doc.tenant.id }) {
                store(
                    version,
                    DocumentKind.TENANT,
                    doc.tenant.id,
                    fileName(version, doc.tenant),
                    "application/pdf",
                    StatementPdf.tenant(doc),
                )
            }
        }
        if (existing.none { it.kind == DocumentKind.LANDLORD_SUMMARY }) {
            store(
                version,
                DocumentKind.LANDLORD_SUMMARY,
                null,
                "Vermieter-Uebersicht-${slug(version)}.pdf",
                "application/pdf",
                StatementPdf.landlord(sources.landlord),
            )
        }
        if (existing.none { it.kind == DocumentKind.LANDLORD_CSV }) {
            val csv = LandlordCsv.render(sources.landlord).toByteArray(Charsets.UTF_8)
            store(version, DocumentKind.LANDLORD_CSV, null, "Anlage-V-${slug(version)}.csv", "text/csv; charset=UTF-8", csv)
        }
        if (existing.none { it.kind == DocumentKind.PRINT_BUNDLE } && sources.tenants.isNotEmpty()) {
            store(
                version,
                DocumentKind.PRINT_BUNDLE,
                null,
                "Druckfassung-${slug(version)}.pdf",
                "application/pdf",
                StatementPdf.bundle(sources.tenants),
            )
        }
    }

    private fun store(
        version: VersionRow,
        kind: DocumentKind,
        tenantStatementId: UUID?,
        fileName: String,
        mediaType: String,
        bytes: ByteArray,
    ) {
        val sha = sha256(bytes)
        val key = ObjectKeys.accountFile(version.accountId, sha)
        if (storage.size(key) == null) storage.put(key, bytes, mediaType)
        repository.insertDocument(
            DocumentRow(UUID.randomUUID(), version.id, tenantStatementId, kind, fileName, mediaType, key, sha, bytes.size.toLong()),
            version.accountId,
        )
    }

    companion object {
        const val TYPE = "statements.render"

        data class Sources(
            val tenants: List<TenantDocument>,
            val landlord: LandlordDocument,
        )

        /** Builds the document contents from the frozen version alone. */
        fun sources(
            version: VersionRow,
            repository: StatementRepository,
            json: JsonMapper,
        ): Sources {
            val view = json.readValue(version.viewJson, Calculation::class.java)
            val input = PeriodInputJson.read(version.inputJson)
            val previous = version.corrects?.let(repository::find)
            val header =
                DocumentHeader(
                    sender = version.sender,
                    property = version.property,
                    period = input.period,
                    finalisedAt = version.finalisedAt,
                    number = version.number,
                    correction = version.correction,
                    previousDate = previous?.finalisedAt?.atZoneSameInstant(ZoneId.of("Europe/Berlin"))?.toLocalDate(),
                    ruleSetVersion = version.ruleSetVersion,
                    engineVersion = version.engineVersion,
                    template = LetterTemplates.byVersion(version.templateVersion),
                    contentHash = version.contentHash,
                )
            val tenants = repository.tenants(version.id)
            val vacancy = BigDecimal(view.landlord.vacancy).signum() > 0
            val docs =
                tenants.mapNotNull { tenant ->
                    val statement = view.statements.firstOrNull { it.tenancyId == tenant.tenancyId } ?: return@mapNotNull null
                    val tenancy = input.tenancies.firstOrNull { it.id.value == tenant.tenancyId.toString() }
                    val continues = tenancy?.end?.isAfter(input.period.endInclusive) ?: true
                    TenantDocument(header, tenant, statement, version.traceAppendix, vacancy, continues)
                }
            return Sources(docs, LandlordDocument(header, view, tenants))
        }

        fun sha256(bytes: ByteArray): String = CalculationService.sha256Bytes(bytes)

        private fun slug(version: VersionRow) = "Fassung-${version.number}"

        private fun fileName(
            version: VersionRow,
            tenant: TenantRow,
        ): String {
            val who = tenant.tenantNames.firstOrNull().orEmpty()
            val safe =
                "${tenant.unitName}-$who"
                    .map { if (it.isLetterOrDigit()) it else '-' }
                    .joinToString(
                        "",
                    ).replace(Regex("-+"), "-")
                    .trim('-')
            return "Abrechnung-$safe-${slug(version)}.pdf"
        }
    }
}

/**
 * The landlord's figures for the tax return (Anlage V) as CSV, semicolon-separated with German
 * decimal commas, as Excel reads it in Germany.
 */
object LandlordCsv {
    /** Excel opens UTF-8 CSV files correctly only with a byte-order mark. */
    private val BOM = Char(0xFEFF).toString()

    fun render(d: LandlordDocument): String {
        val t = d.header.template
        val rows =
            mutableListOf(
                listOf(
                    t.text("landlord.colItem"),
                    t.text("landlord.colTotal"),
                    t.text("landlord.colTenants"),
                    t.text("landlord.colVacancy"),
                    t.text("landlord.colLandlord"),
                ),
            )
        d.view.costs.forEach { c ->
            val tenants = c.tenants.values.fold(BigDecimal.ZERO) { a, v -> a + BigDecimal(v) }
            rows +=
                listOf(
                    c.description,
                    decimal(BigDecimal(c.total)),
                    decimal(tenants),
                    decimal(BigDecimal(c.vacancy)),
                    decimal(BigDecimal(c.landlord)),
                )
        }
        rows += listOf("")
        val l = d.view.landlord
        listOf(
            "landlord.totalCosts" to l.totalCosts,
            "landlord.recovered" to l.recoveredFromTenants,
            "landlord.vacancy" to l.vacancy,
            "landlord.nonPassable" to l.nonPassable,
            "landlord.notAgreed" to l.notAgreed,
            "landlord.unallocated" to l.unallocated,
            "landlord.co2" to l.co2,
            "landlord.rounding" to l.roundingDifference,
            "landlord.share" to l.landlordShare,
        ).forEach { (key, value) -> rows += listOf(t.text(key), decimal(BigDecimal(value))) }
        return BOM + rows.joinToString("\r\n") { row -> row.joinToString(";") { cell(it) } } + "\r\n"
    }

    private fun decimal(v: BigDecimal): String = v.setScale(2).toPlainString().replace('.', ',')

    private fun cell(v: String): String = if (v.any { it == ';' || it == '"' || it == '\n' }) "\"" + v.replace("\"", "\"\"") + "\"" else v
}
