package de.nela.costs

import de.nela.platform.export.ExportArchive
import de.nela.platform.export.ExportContributor
import de.nela.platform.storage.ObjectStorage
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/** AC-03: cost lines, receipt records and the stored receipt files. */
@Component
class CostsExport(
    private val jdbc: JdbcClient,
    private val storage: ObjectStorage,
) : ExportContributor {
    override val folder = "kosten"

    override fun contribute(archive: ExportArchive) {
        archive.table("$folder/kosten.json", "SELECT * FROM cost ORDER BY period_id, created_at, id")
        archive.table(
            "$folder/erika-verknuepfung.json",
            "SELECT id, user_id, default_property_id, created_at, last_used_at, revoked_at FROM erika_link",
        )
        archive.table("$folder/erika-lieferanten.json", "SELECT supplier, property_id, first_seen FROM erika_supplier ORDER BY supplier")
        archive.table(
            "$folder/belege.json",
            "SELECT id, file_name, media_type, size, state, reason, sha256, parsed, created_at FROM receipt ORDER BY created_at",
        )
        jdbc
            .sql("SELECT id, file_name, storage_key FROM receipt WHERE state = 'READY' AND storage_key IS NOT NULL ORDER BY created_at")
            .query { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getString(3)) }
            .list()
            .forEach { (id, name, key) -> storage.get(key)?.let { archive.file("$folder/belege/${id.take(8)}-$name", it) } }
    }
}
