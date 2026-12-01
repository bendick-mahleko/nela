package de.nela.tenancies

import de.nela.platform.export.ExportArchive
import de.nela.platform.export.ExportContributor
import org.springframework.stereotype.Component

/** AC-03: tenancies and their prepayments. */
@Component
class TenanciesExport : ExportContributor {
    override val folder = "mieter"

    override fun contribute(archive: ExportArchive) {
        archive.table("$folder/mietverhaeltnisse.json", "SELECT * FROM tenancy ORDER BY start_date, id")
        archive.table("$folder/vorauszahlungen.json", "SELECT * FROM prepayment ORDER BY tenancy_id, valid_from")
    }
}
