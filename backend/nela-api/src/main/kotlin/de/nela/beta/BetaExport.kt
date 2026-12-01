package de.nela.beta

import de.nela.platform.export.ExportArchive
import de.nela.platform.export.ExportContributor
import org.springframework.stereotype.Component

/** AC-03: the beta comparison and the feedback the landlord gave. */
@Component
class BetaExport : ExportContributor {
    override val folder = "beta"

    override fun contribute(archive: ExportArchive) {
        archive.table("$folder/abgleich.json", "SELECT * FROM beta_comparison ORDER BY period_id, tenancy_id")
        archive.table(
            "$folder/rueckmeldungen.json",
            "SELECT topic, message, page, price_opinion, trace_appendix_wanted, created_at FROM beta_feedback ORDER BY created_at",
        )
    }
}
