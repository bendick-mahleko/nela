package de.nela.billing

import de.nela.platform.export.ExportArchive
import de.nela.platform.export.ExportContributor
import org.springframework.stereotype.Component

/** AC-03: the licence record (Stripe ids, status, valid until). */
@Component
class BillingExport : ExportContributor {
    override val folder = "lizenz"

    override fun contribute(archive: ExportArchive) = archive.table("$folder/lizenz.json", "SELECT * FROM billing_account")
}
