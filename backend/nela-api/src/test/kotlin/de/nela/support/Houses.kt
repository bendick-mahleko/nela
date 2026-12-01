package de.nela.support

import tools.jackson.databind.JsonNode
import java.util.UUID
import kotlin.test.assertTrue

/** A two-unit house typed in through the API, as the wizard does it (shared by the Stage 8 tests). */
object Houses {
    data class House(
        val property: String,
        val period: String,
        val units: List<String>,
        val tenancies: List<String>,
    )

    fun Response.ok(): JsonNode {
        assertTrue(status in 200..299, toString())
        return tree
    }

    fun create(
        client: TestClient,
        from: String = "2027-01-01",
        to: String = "2027-12-31",
        anna: Map<String, Any?> = emptyMap(),
    ): House {
        val property =
            client
                .create(
                    "/api/v1/properties",
                    mapOf(
                        "street" to "Lindenstraße 5",
                        "postalCode" to "04109",
                        "city" to "Leipzig",
                        "totalLivingArea" to "130.00",
                    ),
                ).ok()
                .path("id")
                .asString()
        val units = mutableListOf<String>()
        val tenancies = mutableListOf<String>()
        for ((name, area, tenant) in listOf(Triple("Erdgeschoss", "72.00", "Anna Erdmann"), Triple("Obergeschoss", "58.00", "Ben Ober"))) {
            val unit =
                client
                    .create(
                        "/api/v1/properties/$property/units",
                        mapOf("name" to name, "livingArea" to area, "occupants" to 2),
                    ).ok()
                    .path("id")
                    .asString()
            units += unit
            val body =
                mapOf(
                    "tenantNames" to listOf(tenant),
                    "startDate" to "2025-01-01",
                    "email" to "${tenant.substringBefore(' ').lowercase()}-${UUID.randomUUID().toString().take(6)}@example.org",
                    "prepayments" to listOf(mapOf("validFrom" to "2025-01-01", "operatingCosts" to "100.00", "heating" to "0.00")),
                ) + (if (tenant.startsWith("Anna")) anna else emptyMap())
            tenancies +=
                client
                    .create("/api/v1/units/$unit/tenancies", body.filterValues { it != null })
                    .ok()
                    .path("id")
                    .asString()
        }
        val period =
            client
                .create(
                    "/api/v1/properties/$property/periods",
                    mapOf("dateFrom" to from, "dateTo" to to),
                ).ok()
                .path("id")
                .asString()
        cost(client, period, "GRUNDSTEUER", "1300.00", "LIVING_AREA")
        cost(client, period, "GARTENPFLEGE", "400.00", "UNITS")
        return House(property, period, units, tenancies)
    }

    fun cost(
        client: TestClient,
        period: String,
        category: String,
        amount: String,
        key: String,
    ): String =
        client
            .create(
                "/api/v1/periods/$period/costs",
                mapOf(
                    "category" to category,
                    "description" to "$category",
                    "amount" to amount,
                    "passableAmount" to amount,
                    "labourAmount" to "0.00",
                    "key" to mapOf("type" to key),
                ),
            ).ok()
            .path("id")
            .asString()

    fun sender(client: TestClient) {
        val etag = client.get("/api/v1/statement-settings").header("ETag")!!
        client
            .send(
                "PUT",
                "/api/v1/statement-settings",
                mapOf(
                    "senderName" to "Erika Vermieterin",
                    "street" to "Lindenstraße 1",
                    "postalCode" to "04109",
                    "city" to "Leipzig",
                    "traceAppendix" to false,
                ),
                "If-Match" to etag,
            ).ok()
    }

    /** Finalises the period and waits for the worker's PDFs; returns the version. */
    fun finalised(
        client: TestClient,
        period: String,
    ): JsonNode {
        val id =
            client
                .create("/api/v1/periods/$period/finalise", emptyMap<String, Any>())
                .ok()
                .path("id")
                .asString()
        repeat(150) {
            val v = client.get("/api/v1/statements/$id").tree
            if (v.path("documentsReady").asBoolean()) return v
            Thread.sleep(200)
        }
        error("documents of $id not rendered")
    }
}
