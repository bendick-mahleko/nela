package de.nela.platform.export

import de.nela.platform.jobs.JobContext
import de.nela.platform.jobs.JobHandler
import de.nela.platform.jobs.JobQueue
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.storage.ObjectKeys
import de.nela.platform.storage.ObjectStorage
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import org.springframework.stereotype.Repository
import org.springframework.stereotype.Service
import tools.jackson.databind.json.JsonMapper
import java.io.BufferedOutputStream
import java.nio.file.Files
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.sql.ResultSet
import java.time.Clock
import java.time.Duration
import java.time.OffsetDateTime
import java.util.HexFormat
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * A module's part of the account export (AC-03). Each module writes its own tables and files, so the
 * export needs no module to read another's data. Runs in the worker, scoped to the account (RLS).
 */
interface ExportContributor {
    /** Folder in the ZIP, e.g. "kosten". */
    val folder: String

    fun contribute(archive: ExportArchive)
}

/** The ZIP being written: JSON files of table rows and raw files (receipts, PDFs). */
class ExportArchive internal constructor(
    private val zip: ZipOutputStream,
    private val json: JsonMapper,
    private val jdbc: JdbcClient,
) {
    private val names = mutableSetOf<String>()

    /** All rows of [sql] as a JSON array, column by column. */
    fun table(
        path: String,
        sql: String,
    ) = json(path, jdbc.sql(sql).query { rs, _ -> row(rs) }.list())

    fun json(
        path: String,
        value: Any,
    ) = file(path, json.writerWithDefaultPrettyPrinter().writeValueAsBytes(value))

    fun file(
        path: String,
        bytes: ByteArray,
    ) {
        var name = path.replace(Regex("[\\\\:*?\"<>|]"), "_")
        var n = 2
        while (!names.add(name)) name = path.substringBeforeLast('.') + "-${n++}." + path.substringAfterLast('.', "bin")
        zip.putNextEntry(ZipEntry(name))
        zip.write(bytes)
        zip.closeEntry()
    }

    private fun row(rs: ResultSet): Map<String, Any?> {
        val meta = rs.metaData
        return (1..meta.columnCount).associate { i ->
            meta.getColumnLabel(i) to
                when (val v = rs.getObject(i)) {
                    null -> {
                        null
                    }

                    is Number, is Boolean, is String -> {
                        v
                    }

                    is java.sql.Array -> {
                        (v.array as Array<*>).map { it?.toString() }
                    }

                    is ByteArray -> {
                        null
                    }

                    // json/jsonb columns arrive as the driver's PGobject; keep them as JSON, not as text.
                    else -> {
                        if (v.javaClass.simpleName ==
                            "PGobject"
                        ) {
                            v.toString().let { text -> runCatching { json.readTree(text) }.getOrDefault(text) }
                        } else {
                            v.toString()
                        }
                    }
                }
        }
    }
}

enum class ExportState { PENDING, READY, FAILED, EXPIRED }

data class ExportRow(
    val id: UUID,
    val state: ExportState,
    val storageKey: String?,
    val size: Long?,
    val requestedAt: OffsetDateTime,
    val readyAt: OffsetDateTime?,
) {
    val expiresAt: OffsetDateTime? get() = readyAt?.plus(VALIDITY)

    companion object {
        /** The download link is offered for a week; then a new export is needed. */
        val VALIDITY: Duration = Duration.ofDays(7)
    }
}

@Service
@Profile(RuntimeInstance.PROFILE_API)
class ExportService(
    private val repository: ExportRepository,
    private val storage: ObjectStorage,
    private val jobs: JobQueue,
    private val clock: Clock,
) {
    fun request(): UUID {
        val principal = NelaPrincipal.current()
        val id = UUID.randomUUID()
        repository.insert(id, principal.accountId, principal.userId)
        jobs.enqueue(BuildExportJob.TYPE, BuildExportJob.Payload(id), accountId = principal.accountId, maxAttempts = 3)
        return id
    }

    fun list(): List<ExportRow> = repository.list().map(::withExpiry)

    fun get(id: UUID): ExportRow = repository.find(id)?.let(::withExpiry) ?: throw notFound("EXPORT")

    fun downloadUrl(id: UUID): String {
        val export = get(id)
        if (export.state ==
            ExportState.EXPIRED
        ) {
            throw NelaException("EXPORT_EXPIRED", HttpStatus.GONE, "This export has expired; please start a new one.")
        }
        val key =
            export.storageKey?.takeIf { export.state == ExportState.READY }
                ?: throw NelaException("EXPORT_NOT_READY", HttpStatus.CONFLICT, "The export isn't ready yet.")
        return storage.presignDownload(key, "NELA-Export-${export.requestedAt.toLocalDate()}.zip", "application/zip", Duration.ofMinutes(5))
    }

    private fun withExpiry(row: ExportRow) =
        if (row.state == ExportState.READY &&
            row.expiresAt!!.isBefore(OffsetDateTime.now(clock))
        ) {
            row.copy(state = ExportState.EXPIRED)
        } else {
            row
        }
}

/** Builds the ZIP from every module's contribution, stores it write-once and marks the export ready. */
@Component
class BuildExportJob(
    private val contributors: List<ExportContributor>,
    private val repository: ExportRepository,
    private val storage: ObjectStorage,
    private val jdbc: JdbcClient,
    private val json: JsonMapper,
) : JobHandler<BuildExportJob.Payload> {
    data class Payload(
        val exportId: UUID,
    )

    override val type = TYPE
    override val payloadType = Payload::class.java

    override fun handle(
        payload: Payload,
        context: JobContext,
    ) {
        val accountId = context.accountId ?: return
        val export = repository.find(payload.exportId) ?: return
        if (export.state != ExportState.PENDING) return
        // Written to a temporary file, not memory: an account with hundreds of receipts makes a large ZIP.
        val file = Files.createTempFile("nela-export-", ".zip")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            DigestOutputStream(BufferedOutputStream(Files.newOutputStream(file)), digest).use { out ->
                ZipOutputStream(out).use { zip ->
                    val archive = ExportArchive(zip, json, jdbc)
                    archive.file("LIESMICH.txt", README.toByteArray())
                    contributors.sortedBy { it.folder }.forEach { it.contribute(archive) }
                }
            }
            val sha = HexFormat.of().formatHex(digest.digest())
            val key = ObjectKeys.accountFile(accountId, sha)
            if (storage.size(key) == null) storage.putFile(key, file, "application/zip")
            repository.markReady(export.id, key, Files.size(file))
        } finally {
            Files.deleteIfExists(file)
        }
    }

    companion object {
        const val TYPE = "platform.build-export"

        private const val README =
            "NELA – Export aller Daten\r\n\r\n" +
                "Jeder Ordner enthält die Daten eines Bereichs als JSON-Dateien, dazu Belege (kosten/belege)\r\n" +
                "und die PDF-Abrechnungen (abrechnungen/dokumente). Beträge sind Dezimalzahlen mit Punkt.\r\n" +
                "Bewahren Sie Abrechnungen und Belege nach den gesetzlichen Fristen auf.\r\n"
    }
}

@Repository
class ExportRepository(
    private val jdbc: JdbcClient,
) {
    fun insert(
        id: UUID,
        accountId: UUID,
        userId: UUID,
    ) {
        jdbc
            .sql("INSERT INTO account_export (id, account_id, requested_by) VALUES (:id, :a, :u)")
            .param("id", id)
            .param("a", accountId)
            .param("u", userId)
            .update()
    }

    fun list(): List<ExportRow> = jdbc.sql("SELECT * FROM account_export ORDER BY requested_at DESC").query { rs, _ -> row(rs) }.list()

    fun find(id: UUID): ExportRow? =
        jdbc
            .sql("SELECT * FROM account_export WHERE id = :id")
            .param("id", id)
            .query { rs, _ -> row(rs) }
            .optional()
            .orElse(null)

    fun markReady(
        id: UUID,
        key: String,
        size: Long,
    ) {
        jdbc
            .sql("UPDATE account_export SET state = 'READY', storage_key = :k, size = :s, ready_at = now() WHERE id = :id")
            .param("id", id)
            .param("k", key)
            .param("s", size)
            .update()
    }

    private fun row(rs: ResultSet) =
        ExportRow(
            id = rs.getObject("id", UUID::class.java),
            state = ExportState.valueOf(rs.getString("state")),
            storageKey = rs.getString("storage_key"),
            size = rs.getObject("size") as Long?,
            requestedAt = rs.getObject("requested_at", OffsetDateTime::class.java),
            readyAt = rs.getObject("ready_at", OffsetDateTime::class.java),
        )
}
