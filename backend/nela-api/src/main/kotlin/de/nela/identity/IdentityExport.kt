package de.nela.identity

import de.nela.platform.export.ExportArchive
import de.nela.platform.export.ExportContributor
import org.springframework.stereotype.Component

/** AC-03: the account, its members and the accepted terms (no password hashes, no 2FA secrets). */
@Component
internal class IdentityExport : ExportContributor {
    override val folder = "konto"

    override fun contribute(archive: ExportArchive) {
        archive.table("$folder/konto.json", "SELECT id, name, created_at, deletion_due_at FROM account")
        archive.table(
            "$folder/mitglieder.json",
            "SELECT u.display_name, u.email, au.role FROM account_user au JOIN app_user u ON u.id = au.user_id ORDER BY u.display_name",
        )
        archive.table("$folder/zustimmungen.json", "SELECT * FROM terms_acceptance")
        archive.table("$folder/support-anfragen.json", "SELECT topic, message, page, created_at FROM support_request ORDER BY created_at")
    }
}
