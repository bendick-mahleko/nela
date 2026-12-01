package de.nela.statements

import de.nela.platform.export.ExportArchive
import de.nela.platform.export.ExportContributor
import de.nela.platform.storage.ObjectStorage
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component

/** AC-03: finalised statement versions with their snapshots, delivery log and every PDF and CSV. */
@Component
class StatementsExport(
    private val jdbc: JdbcClient,
    private val storage: ObjectStorage,
) : ExportContributor {
    override val folder = "abrechnungen"

    override fun contribute(archive: ExportArchive) {
        archive.table("$folder/absender.json", "SELECT * FROM statement_settings")
        archive.table("$folder/fassungen.json", "SELECT * FROM statement_version ORDER BY period_id, number")
        archive.table("$folder/mieter.json", "SELECT * FROM tenant_statement ORDER BY version_id, position")
        archive.table("$folder/zustellung.json", "SELECT * FROM delivery_event ORDER BY created_at, id")
        archive.table("$folder/einwendungen.json", "SELECT * FROM statement_objection ORDER BY created_at")
        jdbc
            .sql(
                "SELECT v.number, p.date_to, d.file_name, d.storage_key FROM statement_document d " +
                    "JOIN statement_version v ON v.id = d.version_id JOIN period p ON p.id = v.period_id " +
                    "ORDER BY p.date_to, v.number, d.file_name",
            ).query { rs, _ -> listOf(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)) }
            .list()
            .forEach { (number, until, name, key) ->
                storage.get(key)?.let { archive.file("$folder/dokumente/${until.take(4)}/fassung-$number/$name", it) }
            }
    }
}
