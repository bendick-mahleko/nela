package de.nela.periods

import de.nela.platform.export.ExportArchive
import de.nela.platform.export.ExportContributor
import org.springframework.stereotype.Component

/** AC-03: statement periods and heating results. */
@Component
class PeriodsExport : ExportContributor {
    override val folder = "zeitraeume"

    override fun contribute(archive: ExportArchive) {
        archive.table("$folder/zeitraeume.json", "SELECT * FROM period ORDER BY date_from, id")
        archive.table("$folder/heizkosten.json", "SELECT * FROM heating_result ORDER BY period_id, position")
    }
}
