package de.nela.audit

import de.nela.platform.export.ExportArchive
import de.nela.platform.export.ExportContributor
import org.springframework.stereotype.Component

/** AC-03: the account's audit log. */
@Component
class AuditExport : ExportContributor {
    override val folder = "protokoll"

    override fun contribute(archive: ExportArchive) = archive.table("$folder/protokoll.json", "SELECT * FROM audit_log ORDER BY seq")
}
