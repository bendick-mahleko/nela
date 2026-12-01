package de.nela.platform

import de.nela.platform.system.OpsMetrics
import de.nela.support.ApiIntegrationTest
import de.nela.support.Houses
import de.nela.support.Houses.ok
import de.nela.support.TestClient
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import tools.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Build plan Stage 10: hardened upload parsing (NF-05), the operational figures behind NELA's alerts
 * (NF-07), and the performance targets through the real API (NF-08: a 10-unit calculation under 3 s
 * and the PDF set under 5 s at the 95th percentile).
 */
class ProductionReadinessIT : ApiIntegrationTest() {
    @Autowired
    lateinit var ops: OpsMetrics

    @Autowired
    lateinit var meters: MeterRegistry

    private val http = HttpClient.newHttpClient()

    private fun TestClient.upload(
        fileName: String,
        contentType: String,
        bytes: ByteArray,
    ): JsonNode {
        val started = create("/api/v1/receipts", mapOf("fileName" to fileName, "size" to bytes.size, "contentType" to contentType)).ok()
        val put = HttpRequest.newBuilder(URI.create(started.path("uploadUrl").asString()))
        started.path("uploadHeaders").properties().forEach { (k, v) -> put.header(k, v.asString()) }
        assertEquals(
            200,
            http.send(put.PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.ofString()).statusCode(),
        )
        val id = started.path("receipt").path("id").asString()
        post("/api/v1/receipts/$id/complete").ok()
        val deadline = System.currentTimeMillis() + 60_000
        while (System.currentTimeMillis() < deadline) {
            val receipt = get("/api/v1/receipts/$id").tree
            if (receipt.path("state").asString() in setOf("READY", "REJECTED")) return receipt
            Thread.sleep(200)
        }
        throw AssertionError("receipt $id was not processed in time")
    }

    @Test
    fun `hostile XML receipts are processed without reading files or exhausting memory (NF-05)`() {
        val client = accounts.owner("hardening").client
        // XXE: an external entity pointing at a local file.
        val xxe =
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE Invoice [ <!ENTITY secret SYSTEM "file:///etc/passwd"> ]>
            <Invoice xmlns="urn:oasis:names:specification:ubl:schema:xsd:Invoice-2"
                     xmlns:cbc="urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2">
              <cbc:ID>&secret;</cbc:ID>
              <cbc:IssueDate>2027-12-15</cbc:IssueDate>
            </Invoice>
            """.trimIndent()
        val first = client.upload("xxe.xml", "application/xml", xxe.toByteArray())
        assertTrue(first.path("state").asString() in setOf("READY", "REJECTED"), first.toString())
        assertTrue("root:" !in first.toString(), "no file content in the receipt: $first")

        // "Billion laughs": nested entities that would expand to gigabytes.
        val laughs =
            buildString {
                append("""<?xml version="1.0"?><!DOCTYPE lolz [<!ENTITY lol "lol">""")
                (1..9).forEach { i -> append("""<!ENTITY lol$i "${"&lol${if (i == 1) "" else i - 1};".repeat(10)}">""") }
                append("""]><Invoice xmlns="urn:oasis:names:specification:ubl:schema:xsd:Invoice-2">&lol9;</Invoice>""")
            }
        val started = System.currentTimeMillis()
        val second = client.upload("lol.xml", "application/xml", laughs.toByteArray())
        assertTrue(second.path("state").asString() in setOf("READY", "REJECTED"), second.toString())
        assertTrue(System.currentTimeMillis() - started < 30_000, "processed promptly")
        assertTrue(second.path("prefill").isMissingNode || second.path("prefill").path("supplier").isMissingNode)
    }

    @Test
    fun `the alert figures are exposed without account data (NF-07)`() {
        // A failed PDF job and a waiting job, as the worker would leave them.
        tx.execute {
            jdbc
                .sql(
                    "INSERT INTO job (id, type, payload, state, attempts, max_attempts, finished_at, last_error) " +
                        "VALUES (:id, 'statements.render', '{}', 'FAILED', 5, 5, now(), 'test')",
                ).param("id", UUID.randomUUID())
                .update()
        }
        ops.refresh()
        val failed = meters.find("nela.jobs_failed_24h").tag("type", "statements.render").gauge()
        assertNotNull(failed)
        assertTrue(failed.value() >= 1.0)
        for (name in OpsMetrics.METRICS.filter { it != "jobs_failed_24h" && it != "jobs_retrying" }) {
            assertNotNull(meters.find("nela.$name").gauge(), name)
        }
        val columns = tx.execute { jdbc.sql("SELECT * FROM ops_metrics() LIMIT 1").query { rs, _ -> rs.metaData.columnCount }.list() }!!
        assertTrue(columns.all { it == 3 }, "metric, label, value – nothing else")
    }

    @Test
    fun `a 10-unit house calculates in under 3 s and renders its PDFs in under 5 s (NF-08)`() {
        val client = accounts.owner("performance").client
        val property =
            client
                .create(
                    "/api/v1/properties",
                    mapOf(
                        "street" to "Lindenstraße 5",
                        "postalCode" to "04109",
                        "city" to "Leipzig",
                        "totalLivingArea" to "650.00",
                    ),
                ).ok()
                .path("id")
                .asString()
        repeat(10) { n ->
            val unit =
                client
                    .create(
                        "/api/v1/properties/$property/units",
                        mapOf(
                            "name" to "Wohnung ${n + 1}",
                            "livingArea" to "65.00",
                            "occupants" to 2,
                        ),
                    ).ok()
                    .path("id")
                    .asString()
            client
                .create(
                    "/api/v1/units/$unit/tenancies",
                    mapOf(
                        "tenantNames" to listOf("Mieter ${n + 1}"),
                        "startDate" to if (n % 3 == 0) "2027-04-01" else "2024-01-01",
                        "prepayments" to listOf(mapOf("validFrom" to "2024-01-01", "operatingCosts" to "120.00", "heating" to "80.00")),
                    ),
                ).ok()
        }
        val period =
            client
                .create(
                    "/api/v1/properties/$property/periods",
                    mapOf("dateFrom" to "2027-01-01", "dateTo" to "2027-12-31"),
                ).ok()
                .path("id")
                .asString()
        val categories =
            listOf(
                "GRUNDSTEUER",
                "WASSERVERSORGUNG",
                "ENTWAESSERUNG",
                "STRASSENREINIGUNG_MUELL",
                "GEBAEUDEREINIGUNG_UNGEZIEFER",
                "GARTENPFLEGE",
                "BELEUCHTUNG",
                "VERSICHERUNG",
                "HAUSWART",
                "SCHORNSTEINREINIGUNG",
            )
        val keys = listOf("LIVING_AREA", "OCCUPANTS", "UNITS")
        val costIds =
            (0 until 20).map { i ->
                Houses.cost(
                    client,
                    period,
                    categories[i % categories.size],
                    "${400 + i * 37}.00",
                    keys[
                        i %
                            keys.size,
                    ],
                )
            }

        // Every request after a change, so nothing comes from the cache.
        val durations =
            (0 until 20)
                .map { i ->
                    val cost = client.get("/api/v1/costs/${costIds[i]}")
                    val body =
                        cost.tree.let { c ->
                            mapOf(
                                "category" to c.path("category").asString(),
                                "description" to "geändert $i",
                                "amount" to c.path("amount").asString(),
                                "passableAmount" to c.path("amount").asString(),
                                "labourAmount" to "0.00",
                                "key" to mapOf("type" to c.path("key").path("type").asString()),
                            )
                        }
                    client.patch("/api/v1/costs/${costIds[i]}", body, cost.header("ETag")).ok()
                    val start = System.nanoTime()
                    val calc = client.get("/api/v1/periods/$period/calculation").ok()
                    assertEquals(10, calc.path("statements").size())
                    (System.nanoTime() - start) / 1e9
                }.sorted()
        val p95 = durations[(durations.size * 95 / 100).coerceAtMost(durations.size - 1)]
        assertTrue(p95 < 3.0, "calculation p95 $p95 s, all: $durations")

        Houses.sender(client)
        val start = System.nanoTime()
        Houses.finalised(client, period)
        val pdfSeconds = (System.nanoTime() - start) / 1e9
        assertTrue(pdfSeconds < 5.0, "finalising and rendering the 10-unit PDF set took $pdfSeconds s")
    }
}
