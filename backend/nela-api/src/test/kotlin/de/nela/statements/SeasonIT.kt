package de.nela.statements

import de.nela.platform.system.OpsMetrics
import de.nela.support.ApiIntegrationTest
import de.nela.support.Houses
import de.nela.support.Houses.ok
import de.nela.support.Mailbox
import de.nela.support.TestInfrastructure
import de.nela.support.items
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.sql.DriverManager
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Build plan Stage 12: the nightly reproducibility check finds a frozen statement that no longer
 * recalculates (N5); objections are recorded for the < 2 % metric (BR-02); support requests reach
 * the support mailbox; the season figures are exposed.
 */
class SeasonIT : ApiIntegrationTest() {
    @Autowired
    lateinit var reproducibility: ReproducibilityCheck

    @Autowired
    lateinit var ops: OpsMetrics

    @Autowired
    lateinit var meters: MeterRegistry

    private val today: LocalDate get() = LocalDate.now(ZoneId.of("Europe/Berlin"))

    /** The frozen tables can't be changed by nela_app or nela_owner's policies; the superuser simulates corruption. */
    private fun superuser(sql: String): String? =
        DriverManager.getConnection(TestInfrastructure.jdbcUrl(), "postgres", "postgres_dev").use { c ->
            c.prepareStatement(sql).use { st ->
                if (st.execute()) {
                    st.resultSet.use { rs -> if (rs.next()) rs.getString(1) else null }
                } else {
                    null
                }
            }
        }

    @Test
    fun `every frozen statement recalculates identically, and a changed result is found (N5)`() {
        val client = accounts.owner("repro").client
        val house = Houses.create(client)
        Houses.sender(client)
        val version = Houses.finalised(client, house.period).path("id").asString()

        val clean = reproducibility.run()
        assertTrue(clean.checked >= 1, "checked ${clean.checked}")
        assertFalse(UUID.fromString(version) in clean.failed, clean.toString())

        // Simulate an engine change that alters an old result: the stored hash no longer matches.
        val original = superuser("SELECT result_hash FROM nela.statement_version WHERE id = '$version'")!!
        superuser("UPDATE nela.statement_version SET result_hash = 'changed' WHERE id = '$version'")
        try {
            val dirty = reproducibility.run()
            assertTrue(UUID.fromString(version) in dirty.failed, dirty.toString())
            val stored = superuser("SELECT failed_versions::text FROM nela.reproducibility_run WHERE id = '${dirty.runId}'")!!
            assertTrue(version in stored, stored)
            ops.refresh()
            assertTrue(meters.find("nela.reproducibility_differences").gauge()!!.value() >= 1.0)
            assertTrue(meters.find("nela.reproducibility_last_run_age_seconds").gauge()!!.value() >= 0.0)
        } finally {
            superuser("UPDATE nela.statement_version SET result_hash = '$original' WHERE id = '$version'")
        }
        assertFalse(UUID.fromString(version) in reproducibility.run().failed)
    }

    @Test
    fun `objections are recorded after delivery, late ones are marked (BR-02)`() {
        val owner = accounts.owner("objection")
        val client = owner.client
        val house = Houses.create(client)
        Houses.sender(client)
        val version = Houses.finalised(client, house.period)
        val versionId = version.path("id").asString()
        val anna = version.path("tenants")[0].path("id").asString()
        val path = "/api/v1/tenant-statements/$anna/objection"
        val body = mapOf("receivedOn" to today.toString(), "outcome" to "OPEN", "note" to "Bezweifelt die Grundsteuer.")

        assertEquals("OBJECTION_BEFORE_DELIVERY", client.send("PUT", path, body, "If-Match" to "\"0\"").code)

        val delivered =
            client.create(
                "/api/v1/statements/$versionId/deliveries",
                mapOf("tenantStatementId" to anna, "channel" to "HAND", "deliveredOn" to today.toString()),
            )
        assertEquals(201, delivered.status, delivered.toString())
        assertEquals(
            403,
            accounts
                .helperOf(owner)
                .client
                .send("PUT", path, body, "If-Match" to "\"0\"")
                .status,
        )
        assertEquals(
            "OBJECTION_DATE_INVALID",
            client.send("PUT", path, body + ("receivedOn" to today.minusDays(1).toString()), "If-Match" to "\"0\"").code,
        )

        val saved = client.send("PUT", path, body, "If-Match" to "\"0\"")
        assertEquals(200, saved.status, saved.toString())
        assertFalse(saved.tree.path("late").asBoolean())
        assertEquals("OPEN", saved.tree.path("outcome").asString())
        assertEquals(412, client.send("PUT", path, body, "If-Match" to "\"0\"").status, "a second insert is a conflict")

        val rejected = client.send("PUT", path, body + ("outcome" to "REJECTED"), "If-Match" to saved.header("ETag")!!)
        assertEquals("REJECTED", rejected.ok().path("outcome").asString())
        assertEquals(412, client.send("PUT", path, body, "If-Match" to saved.header("ETag")!!).status)

        // Received 13 months after delivery: past the 12-month objection period (§ 556 Abs. 3 BGB).
        val late =
            client.send(
                "PUT",
                path,
                body + ("outcome" to "REJECTED") + ("receivedOn" to today.plusMonths(13).toString()),
                "If-Match" to rejected.header("ETag")!!,
            )
        assertTrue(late.ok().path("late").asBoolean(), late.toString())

        val view =
            client
                .get("/api/v1/statements/$versionId")
                .ok()
                .path("tenants")
                .items()
                .single { it.path("id").asString() == anna }
        assertEquals(today.plusMonths(12).toString(), view.path("objectionUntil").asString())
        assertEquals("REJECTED", view.path("objection").path("outcome").asString())
        assertTrue(view.path("objection").path("late").asBoolean())

        ops.refresh()
        assertTrue(meters.find("nela.statements_disputed_365d").gauge()!!.value() >= 1.0)
        assertTrue(meters.find("nela.statements_delivered_365d").gauge()!!.value() >= 1.0)
    }

    @Test
    fun `support requests reach the support mailbox with the landlord as reply-to`() {
        val owner = accounts.owner("support")
        val request = mapOf("topic" to "QUESTION", "message" to "Wie trage ich eine Gutschrift ein?", "page" to "/abrechnung/kosten")
        assertEquals("SUPPORT_MESSAGE_EMPTY", owner.client.create("/api/v1/support", request + ("message" to "  ")).code)
        val created = owner.client.create("/api/v1/support", request)
        assertEquals(201, created.status, created.toString())

        val mail = Mailbox.message("support@nela-app.de", "[NELA Support] QUESTION – Haus support")
        assertTrue("Wie trage ich eine Gutschrift ein?" in mail.path("Text").asString())
        assertEquals(owner.email, mail.path("ReplyTo")[0].path("Address").asString())

        ops.refresh()
        assertTrue(meters.find("nela.support_requests_30d").gauge()!!.value() >= 1.0)
        assertTrue(meters.find("nela.paying_accounts").gauge() != null)
    }
}
