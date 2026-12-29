package de.nela.costs

import de.erika.invoicecore.InvoiceParser
import de.erika.invoicecore.model.InvoiceFormat
import de.nela.calc.model.CostCategory
import de.nela.platform.jobs.JobContext
import de.nela.platform.jobs.JobHandler
import de.nela.platform.jobs.JobQueue
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.scan.ScanResult
import de.nela.platform.scan.VirusScanner
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.storage.ObjectKeys
import de.nela.platform.storage.ObjectStorage
import de.nela.platform.storage.PresignedUpload
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import tools.jackson.databind.json.JsonMapper
import java.math.BigDecimal
import java.math.RoundingMode
import java.security.MessageDigest
import java.sql.ResultSet
import java.time.Duration
import java.time.LocalDate
import java.util.HexFormat
import java.util.UUID

enum class ReceiptState { AWAITING_FILE, RECEIVED, READY, REJECTED }

/** Values read from an e-invoice to pre-fill a cost (CE-02). Never the whole invoice. */
data class ReceiptPrefill(
    val format: String,
    val supplier: String? = null,
    val invoiceNumber: String? = null,
    val issueDate: LocalDate? = null,
    val amount: BigDecimal? = null,
    val billedFrom: LocalDate? = null,
    val billedTo: LocalDate? = null,
    val suggestedCategory: CostCategory? = null,
)

data class ReceiptRow(
    val id: UUID,
    val accountId: UUID,
    val fileName: String,
    val mediaType: String,
    val size: Long,
    val uploadKey: String,
    val state: ReceiptState,
    val reason: String?,
    val storageKey: String?,
    val duplicateOf: UUID?,
    val prefill: ReceiptPrefill?,
)

data class StartedUpload(
    val receipt: ReceiptRow,
    val presigned: PresignedUpload,
)

/**
 * Receipt files (CE-02). The browser uploads straight to object storage with a pre-signed PUT into
 * the quarantine prefix; nela-worker scans the file, stores it by content hash and reads e-invoices.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class ReceiptsService(
    private val repository: ReceiptRepository,
    private val storage: ObjectStorage,
    private val jobs: JobQueue,
) {
    fun start(
        fileName: String,
        size: Long,
        mediaType: String,
    ): StartedUpload {
        if (size > MAX_BYTES) throw NelaException("RECEIPT_TOO_LARGE", HttpStatus.BAD_REQUEST, "Receipts can be at most 20 MB.")
        val principal = NelaPrincipal.current()
        val id = UUID.randomUUID()
        val key = ObjectKeys.upload(principal.accountId, id)
        repository.insert(
            id,
            principal.accountId,
            FileTypes.storedName(fileName, mediaType, "beleg"),
            mediaType,
            size,
            key,
            principal.userId,
        )
        return StartedUpload(get(id), storage.presignUpload(key, mediaType, size, UPLOAD_VALIDITY))
    }

    /** A fresh upload link for a receipt started earlier (a repeated start request). */
    fun resign(id: UUID): StartedUpload {
        val receipt = get(id)
        return StartedUpload(receipt, storage.presignUpload(receipt.uploadKey, receipt.mediaType, receipt.size, UPLOAD_VALIDITY))
    }

    fun get(id: UUID): ReceiptRow = repository.find(id) ?: throw notFound("RECEIPT")

    /** The browser says the PUT finished. Repeating it changes nothing. */
    fun complete(id: UUID): ReceiptRow {
        val receipt = get(id)
        if (receipt.state != ReceiptState.AWAITING_FILE) return receipt
        if (storage.size(receipt.uploadKey) == null) {
            throw NelaException("RECEIPT_FILE_MISSING", HttpStatus.CONFLICT, "The file hasn't arrived yet. Please upload it again.")
        }
        if (repository.markReceived(id)) {
            jobs.enqueue(ProcessReceiptJob.TYPE, ProcessReceiptJob.Payload(id), accountId = receipt.accountId)
        }
        return get(id)
    }

    fun downloadUrl(id: UUID): String {
        val receipt = get(id)
        val key = receipt.storageKey
        if (receipt.state != ReceiptState.READY || key == null) {
            throw NelaException("RECEIPT_NOT_READY", HttpStatus.CONFLICT, "The receipt is still being checked or was rejected.")
        }
        return storage.presignDownload(key, receipt.fileName, receipt.mediaType, DOWNLOAD_VALIDITY)
    }

    companion object {
        const val MAX_BYTES: Long = 20L * 1024 * 1024
        val UPLOAD_VALIDITY: Duration = Duration.ofMinutes(15)
        val DOWNLOAD_VALIDITY: Duration = Duration.ofMinutes(5)
    }
}

/**
 * Scans, stores and reads one uploaded receipt (worker). Idempotent: only a RECEIVED receipt is
 * processed; the stored object is addressed by its hash, so writing it twice is harmless. If ClamAV
 * can't answer, the job fails and retries: nothing is stored or parsed unscanned (fail closed).
 */
@Component
class ProcessReceiptJob(
    private val repository: ReceiptRepository,
    private val storage: ObjectStorage,
    private val scanner: VirusScanner,
    private val suggestions: CategorySuggester,
    private val receiptText: ReceiptText,
) : JobHandler<ProcessReceiptJob.Payload> {
    data class Payload(
        val receiptId: UUID,
    )

    private val log = LoggerFactory.getLogger(javaClass)
    override val type = TYPE
    override val payloadType = Payload::class.java

    override fun handle(
        payload: Payload,
        context: JobContext,
    ) {
        val receipt = repository.find(payload.receiptId) ?: return
        if (receipt.state != ReceiptState.RECEIVED) return
        // Size first, from the object's metadata: a store that doesn't enforce the signed Content-Length
        // must not make the worker read gigabytes into memory.
        val stored = storage.size(receipt.uploadKey) ?: return reject(receipt, "FILE_MISSING")
        if (stored != receipt.size || stored > ReceiptsService.MAX_BYTES) return reject(receipt, "SIZE_MISMATCH")
        val bytes = storage.get(receipt.uploadKey) ?: return reject(receipt, "FILE_MISSING")
        if (bytes.size.toLong() != receipt.size) return reject(receipt, "SIZE_MISMATCH")
        // Scan first: nothing looks inside a file before ClamAV has seen it.
        val scan = scanner.scan(bytes)
        when {
            scan is ScanResult.Infected -> {
                log.warn("Receipt {} rejected by the virus scan ({})", receipt.id, scan.signature)
                reject(receipt, "INFECTED")
            }

            !FileTypes.matches(receipt.mediaType, bytes) -> {
                reject(receipt, "UNSUPPORTED_TYPE")
            }

            else -> {
                store(receipt, bytes)
            }
        }
    }

    private fun store(
        receipt: ReceiptRow,
        bytes: ByteArray,
    ) {
        val sha256 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
        val key = ObjectKeys.accountFile(receipt.accountId, sha256)
        if (storage.size(key) == null) storage.put(key, bytes, receipt.mediaType)
        val duplicateOf = repository.firstWithHash(sha256, except = receipt.id)
        repository.markReady(receipt.id, sha256, key, duplicateOf, prefill(receipt, bytes))
        deleteUploadAfterCommit(receipt.uploadKey)
    }

    /**
     * XRechnung and ZUGFeRD are read with invoice-core (ADR 0003); a paper receipt (photo or PDF without
     * invoice data) gets amount and date suggested from its text (CE-08, [ReceiptText]).
     */
    private fun prefill(
        receipt: ReceiptRow,
        bytes: ByteArray,
    ): ReceiptPrefill? = invoicePrefill(receipt, bytes) ?: ocrPrefill(receipt, bytes)

    private fun ocrPrefill(
        receipt: ReceiptRow,
        bytes: ByteArray,
    ): ReceiptPrefill? {
        val suggestion = receiptText.suggest(receipt.mediaType, bytes) ?: return null
        return ReceiptPrefill(format = OCR_FORMAT, issueDate = suggestion.date, amount = suggestion.amount)
    }

    private fun invoicePrefill(
        receipt: ReceiptRow,
        bytes: ByteArray,
    ): ReceiptPrefill? {
        if (!FileTypes.isPdf(receipt.mediaType) && !FileTypes.isXml(receipt.mediaType)) return null
        val parsed =
            try {
                InvoiceParser.parse(bytes)
            } catch (e: Exception) {
                // No invoice content in the log: the exception type is enough to follow up.
                log.info("Receipt {} is not a readable invoice ({})", receipt.id, e.javaClass.simpleName)
                return null
            }
        val invoice = parsed.invoice ?: return null
        if (parsed.format.format in setOf(InvoiceFormat.PDF_ONLY, InvoiceFormat.UNSUPPORTED)) return null
        val supplier =
            invoice.seller.name
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        val start = invoice.delivery?.invoicingPeriod?.start
        val end = invoice.delivery?.invoicingPeriod?.end
        val billed = if (start != null && end != null && !end.isBefore(start)) start to end else null
        val amount = invoice.totals.totalWithVat ?: invoice.totals.amountDue
        return ReceiptPrefill(
            format = parsed.format.format.name,
            supplier = supplier?.take(200),
            invoiceNumber = invoice.number?.take(100),
            issueDate = invoice.issueDate,
            amount = amount?.takeIf { it.signum() >= 0 }?.setScale(2, RoundingMode.HALF_UP),
            billedFrom = billed?.first,
            billedTo = billed?.second,
            suggestedCategory = supplier?.let { suggestions.suggest(it) },
        )
    }

    private fun reject(
        receipt: ReceiptRow,
        reason: String,
    ) {
        repository.markRejected(receipt.id, reason)
        deleteUploadAfterCommit(receipt.uploadKey)
    }

    /** The quarantine copy goes once the outcome is committed; the bucket's lifecycle rule catches leftovers. */
    private fun deleteUploadAfterCommit(key: String) {
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCommit() {
                    runCatching { storage.delete(key) }.onFailure { log.warn("Could not delete an upload object; lifecycle rule will") }
                }
            },
        )
    }

    companion object {
        const val TYPE = "costs.process-receipt"

        /** ReceiptPrefill.format of suggestions read from a paper receipt's text (CE-08). */
        const val OCR_FORMAT = "OCR"
    }
}

/**
 * Suggests a category for a supplier (CE-02): what the landlord chose last time for the same
 * supplier, else a match on typical words in the name. Only a suggestion; the landlord confirms it.
 */
@Component
class CategorySuggester(
    private val costs: CostRepository,
) {
    fun suggest(supplier: String): CostCategory? = costs.lastCategoryOf(supplier) ?: byName(supplier)

    companion object {
        /** Checked in order: the first match wins ("Abwasser" before "Wasser"). */
        private val KEYWORDS: List<Pair<Regex, CostCategory>> =
            listOf(
                "abwasser|entwässerung|kläranlage|niederschlagswasser" to CostCategory.ENTWAESSERUNG,
                "grundsteuer|steueramt|stadtkasse|gemeindekasse" to CostCategory.GRUNDSTEUER,
                "schornstein|kaminkehr|kaminfeger" to CostCategory.SCHORNSTEINREINIGUNG,
                "abfall|müllabfuhr|müllentsorgung|entsorgung|stadtreinigung|straßenreinigung" to CostCategory.STRASSENREINIGUNG_MUELL,
                "aufzug|fahrstuhl|\\blift\\b" to CostCategory.AUFZUG,
                "versicherung" to CostCategory.VERSICHERUNG,
                "hausmeister|hauswart|objektbetreuung" to CostCategory.HAUSWART,
                "garten|grünpflege|baumpflege" to CostCategory.GARTENPFLEGE,
                "gebäudereinigung|reinigung|schädlings" to CostCategory.GEBAEUDEREINIGUNG_UNGEZIEFER,
                "wasser" to CostCategory.WASSERVERSORGUNG,
                "breitband|antenne" to CostCategory.ANTENNE_BREITBAND,
            ).map { (pattern, category) -> Regex(pattern, RegexOption.IGNORE_CASE) to category }

        fun byName(supplier: String): CostCategory? = KEYWORDS.firstOrNull { it.first.containsMatchIn(supplier) }?.second
    }
}

/** Checks that the file content is what the browser declared, by its first bytes. */
object FileTypes {
    private val EXTENSIONS =
        mapOf(
            "application/pdf" to "pdf",
            "application/xml" to "xml",
            "text/xml" to "xml",
            "image/jpeg" to "jpg",
            "image/png" to "png",
            "image/webp" to "webp",
            "image/heic" to "heic",
        )
    private val HEIF_BRANDS = setOf("heic", "heix", "heim", "heis", "hevc", "hevx", "mif1", "msf1")

    /**
     * The name a receipt is stored and handed out under: the uploader's base name with the extension of the
     * checked media type, so `Nebenkosten.hta` declared as XML becomes `Nebenkosten.xml` and never reaches a
     * landlord or tenant as something Windows would run. Format characters (e.g. U+202E, which reverses
     * text and disguises extensions) are removed (security review, Dec 2026).
     */
    fun storedName(
        name: String,
        mediaType: String,
        fallback: String,
    ): String {
        val base =
            name
                .substringAfterLast('/')
                .substringAfterLast('\\')
                .filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }
                .trim()
                .let { if (it.contains('.')) it.substringBeforeLast('.') else it }
                .trim(' ', '.')
                .take(180)
                .ifEmpty { fallback }
        return EXTENSIONS[mediaType]?.let { "$base.$it" } ?: base
    }

    fun isPdf(mediaType: String) = mediaType == "application/pdf"

    fun isXml(mediaType: String) = mediaType == "application/xml" || mediaType == "text/xml"

    fun matches(
        mediaType: String,
        bytes: ByteArray,
    ): Boolean =
        when {
            isPdf(mediaType) -> startsWith(bytes, "%PDF-".toByteArray())
            isXml(mediaType) -> looksLikeXml(bytes)
            mediaType == "image/jpeg" -> startsWith(bytes, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
            mediaType == "image/png" -> startsWith(bytes, byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            mediaType == "image/webp" -> bytes.size >= 12 && ascii(bytes, 0, 4) == "RIFF" && ascii(bytes, 8, 4) == "WEBP"
            mediaType == "image/heic" -> bytes.size >= 12 && ascii(bytes, 4, 4) == "ftyp" && ascii(bytes, 8, 4) in HEIF_BRANDS
            else -> false
        }

    /**
     * Well-formed XML without a DOCTYPE (no entities), not just something starting with `<`. A byte-order
     * mark and whitespace before the declaration are tolerated, as before.
     */
    private fun looksLikeXml(bytes: ByteArray): Boolean {
        var i = 0
        if (startsWith(bytes, byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))) i = 3
        while (i < bytes.size && bytes[i].toInt().toChar().isWhitespace()) i++
        return i < bytes.size && bytes[i] == '<'.code.toByte() && wellFormed(bytes.inputStream(i, bytes.size - i))
    }

    private fun wellFormed(input: java.io.InputStream): Boolean =
        try {
            val factory =
                javax.xml.parsers.SAXParserFactory.newInstance().apply {
                    isNamespaceAware = true
                    setFeature(javax.xml.XMLConstants.FEATURE_SECURE_PROCESSING, true)
                    setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
                    setFeature("http://xml.org/sax/features/external-general-entities", false)
                    setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                }
            factory.newSAXParser().parse(
                input,
                org.xml.sax.helpers
                    .DefaultHandler(),
            )
            true
        } catch (_: Exception) {
            false
        }

    private fun startsWith(
        bytes: ByteArray,
        prefix: ByteArray,
    ) = bytes.size >= prefix.size && prefix.indices.all { bytes[it] == prefix[it] }

    private fun ascii(
        bytes: ByteArray,
        offset: Int,
        length: Int,
    ) = String(bytes, offset, length, Charsets.US_ASCII)
}

@Repository
class ReceiptRepository(
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
) {
    fun find(id: UUID): ReceiptRow? =
        jdbc
            .sql("SELECT * FROM receipt WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> row(rs) }
            .optional()
            .orElse(null)

    fun insert(
        id: UUID,
        accountId: UUID,
        fileName: String,
        mediaType: String,
        size: Long,
        uploadKey: String,
        createdBy: UUID,
    ) {
        jdbc
            .sql(
                """
                INSERT INTO receipt (id, account_id, file_name, media_type, size, upload_key, created_by)
                VALUES (:id, :account, :name, :type, :size, :key, :by)
                """.trimIndent(),
            ).param("id", id)
            .param("account", accountId)
            .param("name", fileName)
            .param("type", mediaType)
            .param("size", size)
            .param("key", uploadKey)
            .param("by", createdBy)
            .update()
    }

    fun markReceived(id: UUID): Boolean =
        jdbc
            .sql("UPDATE receipt SET state = 'RECEIVED' WHERE id = :id AND state = 'AWAITING_FILE'")
            .param("id", id)
            .update() == 1

    fun firstWithHash(
        sha256: String,
        except: UUID,
    ): UUID? =
        jdbc
            .sql("SELECT id FROM receipt WHERE sha256 = :sha AND id <> :id AND state = 'READY' ORDER BY created_at, id LIMIT 1")
            .param("sha", sha256)
            .param("id", except)
            .query(UUID::class.java)
            .optional()
            .orElse(null)

    fun markReady(
        id: UUID,
        sha256: String,
        storageKey: String,
        duplicateOf: UUID?,
        prefill: ReceiptPrefill?,
    ) {
        jdbc
            .sql(
                """
                UPDATE receipt SET state = 'READY', sha256 = :sha, storage_key = :key, duplicate_of = :dup,
                       parsed = CAST(:parsed AS jsonb), processed_at = now()
                 WHERE id = :id
                """.trimIndent(),
            ).param("id", id)
            .param("sha", sha256)
            .param("key", storageKey)
            .param("dup", duplicateOf)
            .param("parsed", prefill?.let { json.writeValueAsString(it) })
            .update()
    }

    fun markRejected(
        id: UUID,
        reason: String,
    ) {
        jdbc
            .sql("UPDATE receipt SET state = 'REJECTED', reason = :reason, processed_at = now() WHERE id = :id")
            .param("id", id)
            .param("reason", reason)
            .update()
    }

    private fun row(rs: ResultSet) =
        ReceiptRow(
            id = rs.getObject("id", UUID::class.java),
            accountId = rs.getObject("account_id", UUID::class.java),
            fileName = rs.getString("file_name"),
            mediaType = rs.getString("media_type"),
            size = rs.getLong("size"),
            uploadKey = rs.getString("upload_key"),
            state = ReceiptState.valueOf(rs.getString("state")),
            reason = rs.getString("reason"),
            storageKey = rs.getString("storage_key"),
            duplicateOf = rs.getObject("duplicate_of", UUID::class.java),
            prefill = rs.getString("parsed")?.let { json.readValue(it, ReceiptPrefill::class.java) },
        )
}

/** A stored receipt file behind a cost line (OD-06). */
data class CostReceipt(
    val costId: UUID,
    val category: de.nela.calc.model.CostCategory,
    val description: String,
    val amount: BigDecimal,
    val fileName: String,
    val mediaType: String,
    val storageKey: String,
)

/**
 * Published interface for the statements module (OD-06, receipt inspection): the clean, stored receipt
 * files of the given costs. Costs without a receipt, or whose receipt was rejected, aren't returned.
 */
@Service
class CostReceipts(
    private val jdbc: JdbcClient,
) {
    fun of(costIds: Collection<UUID>): List<CostReceipt> {
        if (costIds.isEmpty()) return emptyList()
        return jdbc
            .sql(
                """
                SELECT c.id, c.category, c.description, c.amount, r.file_name, r.media_type, r.storage_key
                  FROM cost c JOIN receipt r ON r.id = c.receipt_id
                 WHERE c.id IN (:ids) AND r.state = 'READY' AND r.storage_key IS NOT NULL
                 ORDER BY c.category, c.description, c.id
                """.trimIndent(),
            ).param("ids", costIds)
            .query { rs, _ ->
                CostReceipt(
                    rs.getObject("id", UUID::class.java),
                    de.nela.calc.model.CostCategory
                        .valueOf(rs.getString("category")),
                    rs.getString("description"),
                    rs.getBigDecimal("amount"),
                    rs.getString("file_name"),
                    rs.getString("media_type"),
                    rs.getString("storage_key"),
                )
            }.list()
    }
}
