package de.nela.properties

import de.nela.platform.export.ExportArchive
import de.nela.platform.export.ExportContributor
import org.springframework.stereotype.Component

/** AC-03: properties and units. */
@Component
class PropertiesExport : ExportContributor {
    override val folder = "objekte"

    override fun contribute(archive: ExportArchive) {
        archive.table("$folder/objekte.json", "SELECT * FROM property ORDER BY created_at, id")
        archive.table("$folder/wohnungen.json", "SELECT * FROM unit ORDER BY created_at, id")
    }
}
