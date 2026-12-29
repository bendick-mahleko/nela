package de.nela.platform

import de.nela.deadlines.DeadlineReminders
import de.nela.identity.AccountDeletion
import de.nela.identity.DeleteAccountJob
import de.nela.platform.jobs.JobContext
import de.nela.platform.storage.ObjectStorage
import de.nela.platform.tenancy.TenantContext
import de.nela.support.ApiIntegrationTest
import de.nela.support.Houses
import de.nela.support.Houses.ok
import de.nela.support.Mailbox
import de.nela.support.TestClient
import de.nela.support.TestInfrastructure
import de.nela.support.items
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.dao.DataAccessException
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Build plan Stage 8 exit gate: reminder emails on the right dates, driven with a fixed day instead of
 * the clock (AC-01); a carried-over period opens with all master data (AC-04); the export contains all
 * data and receipts (AC-03); a closed account is deleted completely after 30 days (AC-03); ended
 * tenancies can be anonymised.
 */
class LifecycleIT : ApiIntegrationTest() {
    @Autowired
    lateinit var reminders: DeadlineReminders

    @Autowired
    lateinit var deletion: AccountDeletion

    @Autowired
    lateinit var tenant: TenantContext

    @Autowired
    lateinit var deleteJob: DeleteAccountJob

    @Autowired
    lateinit var storage: ObjectStorage

    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    private fun accountId(client: TestClient): UUID =
        UUID.fromString(
            client
                .get("/api/v1/auth/session")
                .tree
                .path("account")
                .path("id")
                .asString(),
        )

    private fun <T> inAccount(
        accountId: UUID,
        block: () -> T,
    ): T =
        tx.execute {
            tenant.enterAccount(accountId)
            block()
        }!!

    private fun remindersOf(
        account: UUID,
        period: String,
    ): List<String> =
        inAccount(account) {
            jdbc
                .sql(
                    "SELECT kind FROM deadline_reminder WHERE period_id = :p ORDER BY sent_at",
                ).param("p", UUID.fromString(period))
                .query(String::class.java)
                .list()
                .filterNotNull()
        }

    private fun waitFor(probe: () -> Boolean) {
        repeat(150) {
            if (probe()) return
            Thread.sleep(200)
        }
        error("condition not reached")
    }

    @Test
    fun `reminders go out 3 months, 1 month and 2 weeks before the deadline, until the statement is delivered (AC-01)`() {
        val owner = accounts.owner("deadline")
        val client = owner.client
        // A period ending 30 Nov 2026: due 30 Nov 2027 (BR-01). Dates far from the other tests' periods.
        val house = Houses.create(client, from = "2025-12-01", to = "2026-11-30")
        val account = accountId(client)

        reminders.run(LocalDate.of(2027, 8, 29))
        assertEquals(emptyList(), remindersOf(account, house.period), "one day before the 3-month reminder")

        reminders.run(LocalDate.of(2027, 8, 30))
        waitFor { remindersOf(account, house.period) == listOf("M3") }
        val mail = Mailbox.latest(owner.email, "in drei Monaten fällig")
        assertTrue("30.11.2027" in mail && "01.12.2025 bis 30.11.2026" in mail, mail)
        reminders.run(LocalDate.of(2027, 8, 31))
        reminders.run(LocalDate.of(2027, 9, 15))
        Thread.sleep(1000)
        assertEquals(listOf("M3"), remindersOf(account, house.period), "each reminder once")

        reminders.run(LocalDate.of(2027, 10, 30))
        waitFor { remindersOf(account, house.period) == listOf("M3", "M1") }
        Mailbox.latest(owner.email, "in einem Monat fällig")

        // Delivered: no more reminders.
        Houses.sender(client)
        val version = Houses.finalised(client, house.period)
        val t = version.path("tenants")[0].path("id").asString()
        client
            .create(
                "/api/v1/statements/${version.path("id").asString()}/deliveries",
                mapOf(
                    "tenantStatementId" to t,
                    "channel" to "HAND",
                    "deliveredOn" to LocalDate.now().toString(),
                ),
            ).ok()
        reminders.run(LocalDate.of(2027, 11, 16))
        Thread.sleep(1000)
        assertEquals(listOf("M3", "M1"), remindersOf(account, house.period))
    }

    @Test
    fun `the next period starts with the right rule set, the master data and last year's keys (AC-04)`() {
        val client = accounts.owner("carryover").client
        val house = Houses.create(client, from = "2026-01-01", to = "2026-12-31")
        val created = client.create("/api/v1/periods/${house.period}/next", emptyMap<String, Any>())
        assertEquals(201, created.status, created.toString())
        val next = created.tree
        assertEquals("2027-01-01", next.path("dateFrom").asString())
        assertEquals("2027-12-31", next.path("dateTo").asString())
        assertEquals("2027.1.0", next.path("ruleSetVersion").asString())
        assertEquals(
            "LIVING_AREA",
            next
                .path("keyDefaults")
                .path("GRUNDSTEUER")
                .path("type")
                .asString(),
        )
        assertEquals(
            "UNITS",
            next
                .path("keyDefaults")
                .path("GARTENPFLEGE")
                .path("type")
                .asString(),
        )

        // Units and running tenancies are there: the new period calculates both tenants at once.
        val nextId = next.path("id").asString()
        Houses.cost(client, nextId, "GRUNDSTEUER", "1300.00", "LIVING_AREA")
        val calc = client.get("/api/v1/periods/$nextId/calculation").ok()
        assertEquals(listOf("Anna Erdmann", "Ben Ober"), calc.path("statements").items().map { it.path("tenantNames")[0].asString() })
        assertEquals(
            "1200.00",
            calc
                .path("statements")[0]
                .path("prepayments")
                .path("amount")
                .asString(),
            "prepayments carried with the tenancy",
        )

        // 2027 → 2028 takes RuleSet2028 (Release 1.1); periods ending in 2029 wait for their rule set.
        val y2028 = client.create("/api/v1/periods/$nextId/next", emptyMap<String, Any>()).ok()
        assertEquals("2028.1.0", y2028.path("ruleSetVersion").asString())
        assertEquals("NO_RULE_SET", client.create("/api/v1/periods/${y2028.path("id").asString()}/next", emptyMap<String, Any>()).code)
        assertEquals("PERIOD_OVERLAP", client.create("/api/v1/periods/${house.period}/next", emptyMap<String, Any>()).code)
    }

    @Test
    fun `the export contains all data, receipts and statement PDFs (AC-03)`() {
        val owner = accounts.owner("export")
        val client = owner.client
        val house = Houses.create(client)
        Houses.sender(client)
        Houses.finalised(client, house.period)
        val helper = accounts.helperOf(owner).client
        assertEquals(403, helper.create("/api/v1/exports", emptyMap<String, Any>()).status)

        val export = client.create("/api/v1/exports", emptyMap<String, Any>()).ok()
        assertEquals("PENDING", export.path("state").asString())
        val id = export.path("id").asString()
        waitFor {
            client
                .get("/api/v1/exports")
                .tree
                .items()
                .single { it.path("id").asString() == id }
                .path("state")
                .asString() == "READY"
        }
        val ready = client.get("/api/v1/exports").tree[0]
        assertNotNull(OffsetDateTime.parse(ready.path("expiresAt").asString()))

        val redirect = client.get("/api/v1/exports/$id/file")
        assertEquals(303, redirect.status)
        val zip =
            http
                .send(
                    HttpRequest.newBuilder(URI.create(redirect.header("Location")!!)).GET().build(),
                    HttpResponse.BodyHandlers.ofByteArray(),
                ).body()
        val entries = mutableMapOf<String, String>()
        ZipInputStream(ByteArrayInputStream(zip)).use { z ->
            generateSequence { z.nextEntry }.forEach { e ->
                entries[e.name] =
                    if (e.name.endsWith(".json")) String(z.readAllBytes()) else "<${z.readAllBytes().size} bytes>"
            }
        }
        for (name in listOf(
            "LIESMICH.txt",
            "konto/konto.json",
            "konto/mitglieder.json",
            "objekte/objekte.json",
            "objekte/wohnungen.json",
            "mieter/mietverhaeltnisse.json",
            "kosten/kosten.json",
            "zeitraeume/zeitraeume.json",
            "abrechnungen/fassungen.json",
            "protokoll/protokoll.json",
            "fristen/fristen.json",
        )) {
            assertTrue(name in entries, "$name missing in ${entries.keys}")
        }
        assertTrue(
            entries.keys.count {
                it.startsWith("abrechnungen/dokumente/2027/fassung-1/") && it.endsWith(".pdf")
            } >= 4,
            entries.keys.toString(),
        )
        assertTrue("Anna Erdmann" in entries.getValue("mieter/mietverhaeltnisse.json"))
        assertTrue("GRUNDSTEUER" in entries.getValue("kosten/kosten.json"))
        val secrets = entries.filterValues { "password_hash" in it || "totp_secret" in it || "token_hash" in it }
        assertEquals(emptySet(), secrets.keys, "no secrets in the export: ${secrets.values.joinToString().take(2000)}")

        assertEquals(
            404,
            accounts
                .owner("export-other")
                .client
                .get("/api/v1/exports/$id/file")
                .status,
        )
    }

    @Test
    fun `an ended tenancy can be anonymised, a running one can't`() {
        val owner = accounts.owner("anonymise")
        val client = owner.client
        val house =
            Houses.create(
                client,
                anna = mapOf("endDate" to "2026-06-30", "correspondenceAddress" to "Neue Straße 1\n01067 Dresden"),
            )
        assertEquals("TENANCY_RUNNING", client.post("/api/v1/tenancies/${house.tenancies[1]}/anonymise").code)
        assertEquals(
            403,
            accounts
                .helperOf(owner)
                .client
                .post("/api/v1/tenancies/${house.tenancies[0]}/anonymise")
                .status,
        )
        val anonymised = client.post("/api/v1/tenancies/${house.tenancies[0]}/anonymise").ok()
        assertEquals(listOf("Ehemalige Mieter"), anonymised.path("tenantNames").items().map { it.asString() })
        assertTrue(anonymised.path("email").isMissingNode || anonymised.path("email").isNull)
        assertTrue(anonymised.path("correspondenceAddress").isMissingNode || anonymised.path("correspondenceAddress").isNull)
    }

    @Test
    fun `a deletion job for an account that is no longer due keeps its files`() {
        // E.g. a retry after a failed attempt, when the owner has withdrawn the closure meanwhile.
        val owner = accounts.owner("keepfiles")
        val account = accountId(owner.client)
        val key = "acc/$account/keep-test"
        storage.put(key, "x".toByteArray(), "text/plain")
        tx.execute { deleteJob.handle(DeleteAccountJob.Payload(account), JobContext(UUID.randomUUID(), null, 2)) }
        assertEquals(1L, storage.size(key))
        assertEquals(200, owner.client.get("/api/v1/account").status)
    }

    @Test
    fun `a closed account is deleted completely 30 days later, unless the closure is withdrawn (AC-03)`() {
        val owner = accounts.owner("closure")
        val client = owner.client
        val house = Houses.create(client)
        Houses.sender(client)
        Houses.finalised(client, house.period)
        val account = accountId(client)
        val name =
            client
                .get("/api/v1/account")
                .tree
                .path("name")
                .asString()

        assertEquals("CLOSURE_CONFIRMATION_MISMATCH", client.post("/api/v1/account/closure", mapOf("confirmation" to "falsch")).code)
        assertEquals(
            403,
            accounts
                .helperOf(owner)
                .client
                .post("/api/v1/account/closure", mapOf("confirmation" to name))
                .status,
        )
        val closed = client.post("/api/v1/account/closure", mapOf("confirmation" to name)).ok()
        val due = OffsetDateTime.parse(closed.path("deletionDueAt").asString()).toInstant()
        assertTrue(Duration.between(Instant.now(), due).toDays() in 29..30, due.toString())
        assertTrue("alle Daten" in Mailbox.latest(owner.email, "wird gelöscht"))
        assertNull(
            client.send("DELETE", "/api/v1/account/closure", null).ok().path("deletionDueAt").takeIf {
                !it.isMissingNode &&
                    !it.isNull
            },
        )
        client.post("/api/v1/account/closure", mapOf("confirmation" to name)).ok()

        // Not due yet: nothing is deleted, and the function refuses.
        deletion.run()
        assertEquals(200, client.get("/api/v1/account").status)
        assertFailsWith<DataAccessException> {
            tx.execute {
                jdbc
                    .sql("SELECT delete_account(:id)")
                    .param("id", account)
                    .query {
                        _,
                        _,
                        ->
                        1
                    }.list()
            }
        }

        // 30 days later (moved forward in the database instead of waiting).
        asOwner {
            it
                .prepareStatement(
                    "UPDATE account SET deletion_due_at = now() - interval '1 minute' WHERE id = '$account'",
                ).executeUpdate()
        }
        assertTrue(deletion.run() >= 1)
        waitFor {
            asOwner { c ->
                c.prepareStatement("SELECT count(*) FROM account WHERE id = '$account'").executeQuery().use {
                    it.next()
                    it.getInt(1)
                }
            } == 0
        }

        // No table keeps a row of the account; the users and files are gone.
        val leftovers =
            asOwner { c ->
                c.prepareStatement("SELECT set_config('app.account_id', '$account', false)").execute()
                val tables =
                    c
                        .prepareStatement(
                            "SELECT table_name FROM information_schema.columns WHERE table_schema = 'nela' AND column_name = 'account_id'",
                        ).executeQuery()
                        .use { rs ->
                            generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
                        }
                tables
                    .associateWith { t ->
                        c.prepareStatement("SELECT count(*) FROM $t WHERE account_id = '$account'").executeQuery().use {
                            it.next()
                            it.getInt(1)
                        }
                    }.filterValues {
                        it >
                            0
                    }
            }
        assertEquals(emptyMap(), leftovers)
        assertEquals(
            0,
            asOwner { c ->
                c.prepareStatement("SELECT count(*) FROM app_user WHERE email = '${owner.email}'").executeQuery().use {
                    it.next()
                    it.getInt(1)
                }
            },
        )
        waitFor {
            TestInfrastructure
                .s3Client(TestInfrastructure.NELA_ACCESS_KEY, TestInfrastructure.NELA_SECRET_KEY)
                .listObjectsV2 {
                    it.bucket(TestInfrastructure.BUCKET).prefix("acc/$account/")
                }.keyCount() ==
                0
        }
    }

    @Test
    fun `deleting an account keeps a helper who belongs to another account, with their 2FA and links`() {
        val host = accounts.owner("closehost")
        val guest = accounts.owner("closeguest")
        host.client.create("/api/v1/account/invitations", mapOf("email" to guest.email))
        val token = Mailbox.token(guest.email, "lädt Sie")
        val inHost = client()
        inHost.post("/api/v1/auth/login", mapOf("email" to guest.email, "password" to guest.password)).ok()
        inHost.post("/api/v1/invitations/$token/accept").ok()
        assertEquals(202, client().post("/api/v1/auth/password-reset", mapOf("email" to guest.email)).status)
        val reset = Mailbox.token(guest.email, "Neues Passwort")

        val account = accountId(host.client)
        val name =
            host.client
                .get("/api/v1/account")
                .tree
                .path("name")
                .asString()
        host.client.post("/api/v1/account/closure", mapOf("confirmation" to name)).ok()
        asOwner {
            it.prepareStatement("UPDATE account SET deletion_due_at = now() - interval '1 minute' WHERE id = '$account'").executeUpdate()
        }
        assertTrue(deletion.run() >= 1)
        waitFor {
            asOwner { c ->
                c.prepareStatement("SELECT count(*) FROM account WHERE id = '$account'").executeQuery().use {
                    it.next()
                    it.getInt(1)
                }
            } == 0
        }

        // The guest still has their own account, and their open reset link (user_token) was not deleted.
        assertEquals(200, guest.client.get("/api/v1/properties").status)
        assertEquals(
            204,
            client()
                .post("/api/v1/auth/password-reset/confirm", mapOf("token" to reset, "newPassword" to "ganz-neue-lange-passphrase"))
                .status,
        )
    }

    @Test
    fun `outside the beta the beta tools don't exist`() {
        val client = accounts.owner("no-beta").client
        val house = Houses.create(client)
        assertEquals(
            false,
            client
                .get("/api/v1/beta")
                .ok()
                .path("enabled")
                .asBoolean(),
        )
        assertEquals("BETA_DISABLED", client.get("/api/v1/periods/${house.period}/comparison").code)
        assertEquals("BETA_DISABLED", client.create("/api/v1/feedback", mapOf("topic" to "GENERAL", "message" to "x")).code)
        assertEquals("BETA_DISABLED", client.post("/api/v1/billing/beta-code", mapOf("code" to "NELA-XXXX")).code)
    }

    /** A connection as nela_owner (the migration role), for checks the app role can't make. */
    private fun <T> asOwner(block: (java.sql.Connection) -> T): T =
        DriverManager.getConnection(TestInfrastructure.jdbcUrl(), "nela_owner", "nela_owner_dev").use { block(it) }
}
