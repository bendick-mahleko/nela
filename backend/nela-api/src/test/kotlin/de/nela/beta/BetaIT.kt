package de.nela.beta

import de.nela.platform.system.OpsMetrics
import de.nela.support.ApiIntegrationTest
import de.nela.support.Houses
import de.nela.support.Houses.ok
import de.nela.support.TestClient
import de.nela.support.TestInfrastructure
import de.nela.support.items
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import tools.jackson.databind.JsonNode
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.LocalDate
import java.util.HexFormat
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Build plan Stage 11 tools: beta codes give a free licence; the parallel run compares NELA's figures
 * with the landlord's original statement and accepts a difference only with an explanation; feedback
 * carries the price and trace-appendix questions; the open comparisons are counted for the operator.
 */
class BetaIT : ApiIntegrationTest() {
    @Autowired
    lateinit var ops: OpsMetrics

    @Autowired
    lateinit var meters: MeterRegistry

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun beta(registry: DynamicPropertyRegistry) {
            registry.add("nela.beta.enabled") { "true" }
            // Billing on, as in the beta: the beta code is what unlocks finalising.
            registry.add("nela.billing.enabled") { "true" }
        }
    }

    /** What infra/beta/create-beta-code.sh does, through the migration role. */
    private fun betaCode(
        code: String,
        until: LocalDate,
        uses: Int = 1,
    ) {
        val normal = code.uppercase().filter { it.isLetterOrDigit() }
        val hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(normal.toByteArray()))
        DriverManager.getConnection(TestInfrastructure.jdbcUrl(), "nela_owner", "nela_owner_dev").use {
            it
                .prepareStatement(
                    "INSERT INTO beta_code (code_hash, label, licence_until, max_uses) VALUES (decode('$hash', 'hex'), 'test', '$until', $uses)",
                ).executeUpdate()
        }
    }

    private fun TestClient.comparison(period: String): List<JsonNode> = get("/api/v1/periods/$period/comparison").ok().items()

    private fun TestClient.save(
        period: String,
        row: JsonNode,
        body: Map<String, Any?>,
    ): JsonNode =
        send(
            "PUT",
            "/api/v1/periods/$period/comparison/${row.path("tenancyId").asString()}",
            body.filterValues { it != null },
            "If-Match" to "\"${row.path("version").asInt()}\"",
        ).ok()

    @Test
    fun `a beta code unlocks finalising for free, once`() {
        val owner = accounts.owner("beta-code")
        val client = owner.client
        val house = Houses.create(client)
        Houses.sender(client)
        assertEquals(
            true,
            client
                .get("/api/v1/beta")
                .ok()
                .path("enabled")
                .asBoolean(),
        )
        assertEquals("LICENCE_REQUIRED", client.create("/api/v1/periods/${house.period}/finalise", emptyMap<String, Any>()).code)

        val code = "NELA-TEST-${System.nanoTime() % 100000}"
        betaCode(code, LocalDate.of(2028, 3, 31))
        assertEquals(
            403,
            accounts
                .helperOf(owner)
                .client
                .post("/api/v1/billing/beta-code", mapOf("code" to code))
                .status,
        )
        val state = client.post("/api/v1/billing/beta-code", mapOf("code" to code.lowercase().replace("-", " "))).ok()
        assertTrue(state.path("licensed").asBoolean())
        assertEquals("beta", state.path("status").asString())
        assertEquals("2028-03-31", state.path("licenceUntil").asString())
        Houses.finalised(client, house.period)

        val other = accounts.owner("beta-code-2").client
        assertEquals("BETA_CODE_INVALID", other.post("/api/v1/billing/beta-code", mapOf("code" to code)).code, "a code works once")
        assertEquals("BETA_CODE_INVALID", other.post("/api/v1/billing/beta-code", mapOf("code" to "NELA-FALSCH")).code)
    }

    @Test
    fun `the parallel run accepts a difference only with an explanation, and a fix closes it`() {
        val client = accounts.owner("beta-compare").client
        val house = Houses.create(client)
        val rows = client.comparison(house.period)
        assertEquals(listOf("Anna Erdmann", "Ben Ober"), rows.map { it.path("tenantNames")[0].asString() })
        assertTrue(rows.all { it.path("status").asString() == "OPEN" && it.path("version").asInt() == 0 })

        // Anna: the original statement says the same as NELA.
        val anna = rows[0]
        val matched =
            client.save(
                house.period,
                anna,
                mapOf(
                    "originalTotal" to anna.path("nelaTotal").asString(),
                    "originalBalance" to anna.path("nelaBalance").asString(),
                ),
            )
        assertEquals("MATCH", matched.path("status").asString())
        assertEquals("0.00", matched.path("totalDifference").asString())

        // Ben: 50 € more in the original – open until explained.
        val ben = rows[1]
        val higher = (java.math.BigDecimal(ben.path("nelaTotal").asString()) + java.math.BigDecimal("50.00")).toPlainString()
        val balance = (java.math.BigDecimal(ben.path("nelaBalance").asString()) + java.math.BigDecimal("50.00")).toPlainString()
        val open = client.save(house.period, ben, mapOf("originalTotal" to higher, "originalBalance" to balance))
        assertEquals("OPEN", open.path("status").asString())
        assertEquals("-50.00", open.path("totalDifference").asString())
        val explained =
            client.save(
                house.period,
                open,
                mapOf(
                    "originalTotal" to higher,
                    "originalBalance" to balance,
                    "explanation" to "Im Original war die Gartenpflege doppelt gebucht.",
                ),
            )
        assertEquals("EXPLAINED", explained.path("status").asString())
        assertEquals(
            412,
            client
                .send(
                    "PUT",
                    "/api/v1/periods/${house.period}/comparison/${ben.path("tenancyId").asString()}",
                    mapOf("originalTotal" to higher),
                    "If-Match" to "\"1\"",
                ).status,
        )

        // A change in NELA's data makes Anna's figures differ: her row is open again by itself.
        Houses.cost(client, house.period, "VERSICHERUNG", "130.00", "LIVING_AREA")
        val after = client.comparison(house.period)
        assertEquals("OPEN", after[0].path("status").asString())
        assertEquals("EXPLAINED", after[1].path("status").asString(), "the explanation still covers the new difference")

        ops.refresh()
        assertTrue(meters.find("nela.beta_comparisons_open").gauge()!!.value() >= 1.0)
        assertTrue(meters.find("nela.first_statement_median_minutes").gauge() != null)
    }

    @Test
    fun `feedback carries the price and trace-appendix answers`() {
        val client = accounts.owner("beta-feedback").client
        assertEquals(
            201,
            client
                .create(
                    "/api/v1/feedback",
                    mapOf(
                        "topic" to "PRICE",
                        "message" to "Fair, wenn die Abrechnung stimmt.",
                        "page" to "versand",
                        "priceOpinion" to "49.00",
                        "traceAppendixWanted" to false,
                    ),
                ).status,
        )
        assertEquals("FEEDBACK_EMPTY", client.create("/api/v1/feedback", mapOf("topic" to "GENERAL", "message" to " ")).code)
        val report =
            DriverManager.getConnection(TestInfrastructure.jdbcUrl(), "postgres", "postgres_dev").use { c ->
                c
                    .prepareStatement(
                        "SELECT count(*) FROM nela.beta_feedback WHERE price_opinion = 49.00 AND trace_appendix_wanted = false",
                    ).executeQuery()
                    .use {
                        it.next()
                        it.getInt(1)
                    }
            }
        assertTrue(report >= 1)
    }
}
