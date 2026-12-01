package de.nela.deadlines

import de.nela.platform.export.ExportArchive
import de.nela.platform.export.ExportContributor
import org.springframework.stereotype.Component

/** AC-03: deadlines and the reminders sent. */
@Component
class DeadlinesExport : ExportContributor {
    override val folder = "fristen"

    override fun contribute(archive: ExportArchive) {
        archive.table("$folder/fristen.json", "SELECT * FROM deadline ORDER BY due")
        archive.table("$folder/erinnerungen.json", "SELECT * FROM deadline_reminder ORDER BY sent_at")
    }
}
