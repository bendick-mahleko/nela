package de.nela.statements

import de.nela.calc.StatementEngine
import de.nela.calc.model.TenancyId
import de.nela.calc.rules.NelaRuleSets
import de.nela.costs.CostReceipts
import de.nela.periods.PeriodInputJson
import de.nela.platform.audit.AuditableEvent
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.security.NelaPrincipal
import de.nela.platform.security.RateLimiter
import de.nela.platform.storage.ObjectStorage
import de.nela.platform.web.NelaException
import de.nela.platform.web.notFound
import org.springframework.context.ApplicationEventPublisher
import org.springframework.context.annotation.Profile
import org.springframework.http.HttpStatus
import org.springframework.stereotype.Service
import java.io.BufferedOutputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A built pack on disk; [open] streams it once and deletes the file when the stream is closed. */
class ReceiptPack(
    val fileName: String,
    private val file: java.nio.file.Path,
    val receipts: Int,
) {
    val size: Long = Files.size(file)

    fun open(): InputStream = Files.newInputStream(file, StandardOpenOption.DELETE_ON_CLOSE)
}

/** A receipt pack was downloaded (audited with counts only). */
data class ReceiptPackDownloaded(
    override val accountId: UUID,
    override val actorId: UUID,
    val tenantStatementId: UUID,
    val receipts: Int,
) : AuditableEvent {
    override val action = "statements.receipt-pack.downloaded"
    override val details get() = mapOf("tenantStatement" to tenantStatementId.toString(), "receipts" to receipts.toString())
}

/**
 * OD-06 (§ 259 BGB, receipt inspection): the receipts behind one tenant's statement as a ZIP with an
 * index. Which costs are on the statement is taken from the frozen version itself: its input snapshot
 * is recalculated with its rule set, so the pack matches what the tenant received. Heating and hot
 * water count when the tenant has a heating share. Costs that can't be passed on are not included.
 */
@Service
@Profile(RuntimeInstance.PROFILE_API)
class ReceiptPackService(
    private val repository: StatementRepository,
    private val receipts: CostReceipts,
    private val storage: ObjectStorage,
    private val events: ApplicationEventPublisher,
) {
    fun build(
        versionId: UUID,
        tenantStatementId: UUID,
    ): ReceiptPack {
        val principal = NelaPrincipal.current()
        val account = principal.accountId.toString()
        // Each pack reads every receipt behind a statement: one at a time per account, and a few per hour.
        if (!building.add(account)) throw busy()
        try {
            if (!perHour.tryAcquire(account)) throw busy()
            return buildPack(versionId, tenantStatementId, principal)
        } finally {
            building.remove(account)
        }
    }

    private fun buildPack(
        versionId: UUID,
        tenantStatementId: UUID,
        principal: NelaPrincipal,
    ): ReceiptPack {
        val version = repository.find(versionId) ?: throw notFound("STATEMENT")
        val tenant = repository.tenant(tenantStatementId)?.takeIf { it.versionId == versionId } ?: throw notFound("TENANT_STATEMENT")
        val input = PeriodInputJson.read(version.inputJson)
        val result = StatementEngine.create().calculate(input, NelaRuleSets.all.byVersion(version.ruleSetVersion))
        val statement = result.statement(TenancyId(tenant.tenancyId.toString()))
        val costIds =
            buildSet {
                statement?.lines?.forEach { add(it.costId.value) }
                if (statement?.heating != null) input.costs.filter { it.category.isHeating }.forEach { add(it.id.value) }
            }.map(UUID::fromString)
        val files = receipts.of(costIds)

        // On disk, not in memory: a statement can have many receipts of up to 20 MB each.
        val file = Files.createTempFile("nela-receipts-", ".zip")
        var included = 0
        try {
            ZipOutputStream(BufferedOutputStream(Files.newOutputStream(file))).use { zip ->
                val index = StringBuilder("").append(INDEX_HEADER).append("\r\n")
                files.forEachIndexed { i, r ->
                    val bytes = storage.get(r.storageKey)
                    val name = "%02d %s".format(java.util.Locale.ROOT, i + 1, safe(r.fileName))
                    if (bytes != null) {
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(bytes)
                        zip.closeEntry()
                        included++
                    }
                    index
                        .append(i + 1)
                        .append(';')
                        .append(csv(r.category.name))
                        .append(';')
                        .append(csv(r.description))
                        .append(';')
                        .append(r.amount.toPlainString().replace('.', ','))
                        .append(';')
                        .append(csv(if (bytes != null) name else "$name (Datei fehlt)"))
                        .append("\r\n")
                }
                zip.putNextEntry(ZipEntry("Belegverzeichnis.csv"))
                zip.write(index.toString().toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        } catch (e: Exception) {
            Files.deleteIfExists(file)
            throw e
        }
        events.publishEvent(ReceiptPackDownloaded(principal.accountId, principal.userId, tenantStatementId, included))
        return ReceiptPack("Belege-${safe(tenant.unitName)}-Fassung-${version.number}.zip", file, included)
    }

    private val building = ConcurrentHashMap.newKeySet<String>()
    private val perHour = RateLimiter(PACKS_PER_HOUR, Duration.ofHours(1))

    private fun busy() =
        NelaException("RATE_LIMITED", HttpStatus.TOO_MANY_REQUESTS, "Too many receipt packs at once. Please wait a few minutes.")

    private fun csv(text: String) =
        de.nela.platform.csv.GermanCsv
            .cell(text)

    /** File names without path separators or control characters. */
    private fun safe(name: String) = name.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}\\p{Cf}]"), "_").take(120)

    companion object {
        const val INDEX_HEADER = "Nr.;Kostenart;Beschreibung;Betrag (EUR);Datei"
        const val PACKS_PER_HOUR = 30
    }
}
