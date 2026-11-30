package de.nela.properties

import de.nela.support.ApiIntegrationTest
import de.nela.support.TestClient
import de.nela.support.items
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Build plan Stage 4 exit gate: a 3-unit property with two non-overlapping tenancies in one unit can
 * be saved (PT-01, PT-03); an area difference shows a warning (PT-02); items not agreed are stored
 * (PT-04). Plus the write conventions: Idempotency-Key, ETag/If-Match, account isolation.
 */
class PropertiesAndTenanciesIT : ApiIntegrationTest() {
    private val property =
        mapOf(
            "street" to "Lindenstraße 5",
            "postalCode" to "04109",
            "city" to "Leipzig",
            "totalLivingArea" to "210.00",
            "heatingType" to "CENTRAL",
            "energySource" to "ERDGAS",
            "heatingInstalledOn" to "2012-10-01",
        )

    private fun unit(
        name: String,
        area: String,
        occupants: Int = 1,
    ) = mapOf("name" to name, "livingArea" to area, "occupants" to occupants)

    private fun tenancy(
        name: String,
        start: String,
        end: String? = null,
        agreed: List<String>? = null,
    ) = buildMap {
        put("tenantNames", listOf(name))
        put("startDate", start)
        end?.let { put("endDate", it) }
        put("prepayments", listOf(mapOf("validFrom" to start, "operatingCosts" to "150.00", "heating" to "90.00")))
        agreed?.let { put("agreedItems", it) }
    }

    private fun TestClient.propertyWithUnits(): Pair<String, List<String>> {
        val created = create("/api/v1/properties", property)
        assertEquals(201, created.status, created.toString())
        val id = created.tree.path("id").asString()
        val units =
            listOf(unit("Erdgeschoss", "72.00", 2), unit("1. Obergeschoss", "58.00"), unit("Dachgeschoss", "80.00", 3)).map {
                val u = create("/api/v1/properties/$id/units", it)
                assertEquals(201, u.status, u.toString())
                u.tree.path("id").asString()
            }
        return id to units
    }

    @Test
    fun `a 3-unit property with two consecutive tenancies in one unit is saved`() {
        val owner = accounts.owner("pt01").client
        val (id, units) = owner.propertyWithUnits()

        val got = owner.get("/api/v1/properties/$id")
        assertEquals(3, got.tree.path("unitCount").asInt())
        assertEquals(
            "OK",
            got.tree
                .path("areaCheck")
                .path("status")
                .asString(),
        )
        assertEquals("\"3\"".length, got.header("ETag")!!.length)
        assertEquals(
            listOf("Erdgeschoss", "1. Obergeschoss", "Dachgeschoss"),
            owner.get("/api/v1/properties/$id/units").tree.items().map {
                it.path("name").asString()
            },
        )

        val first = owner.create("/api/v1/units/${units[1]}/tenancies", tenancy("Bernd Alt", "2025-01-01", "2027-04-30"))
        assertEquals(201, first.status, first.toString())
        val second = owner.create("/api/v1/units/${units[1]}/tenancies", tenancy("Clara Neu", "2027-06-01"))
        assertEquals(201, second.status, second.toString())
        val list = owner.get("/api/v1/units/${units[1]}/tenancies").tree
        assertEquals(listOf("Bernd Alt", "Clara Neu"), list.items().map { it.path("tenantNames")[0].asString() })
        assertEquals("150.00", list[0].path("prepayments")[0].path("operatingCosts").asString())
    }

    @Test
    fun `overlapping tenancies in one unit are rejected, also on change`() {
        val owner = accounts.owner("pt03").client
        val (_, units) = owner.propertyWithUnits()
        owner.create("/api/v1/units/${units[0]}/tenancies", tenancy("Anna", "2025-01-01", "2027-04-30"))
        val overlap = owner.create("/api/v1/units/${units[0]}/tenancies", tenancy("Bea", "2027-04-30"))
        assertEquals(409, overlap.status)
        assertEquals("TENANCY_OVERLAP", overlap.code)

        val bea = owner.create("/api/v1/units/${units[0]}/tenancies", tenancy("Bea", "2027-05-01"))
        assertEquals(201, bea.status)
        val anna = owner.get("/api/v1/units/${units[0]}/tenancies").tree[0]
        val extended =
            owner.patch(
                "/api/v1/tenancies/${anna.path("id").asString()}",
                tenancy("Anna", "2025-01-01", "2027-05-15"),
                "\"${anna.path("version").asInt()}\"",
            )
        assertEquals("TENANCY_OVERLAP", extended.code)
        assertEquals(
            201,
            owner.create("/api/v1/units/${units[1]}/tenancies", tenancy("Cem", "2027-04-30")).status,
            "other units are independent",
        )
        assertEquals(
            "TENANCY_ENDS_BEFORE_START",
            owner.create("/api/v1/units/${units[2]}/tenancies", tenancy("Dora", "2027-05-01", "2027-04-01")).code,
        )
    }

    @Test
    fun `unit areas that don't add up to the total show a mismatch`() {
        val owner = accounts.owner("pt02").client
        val (id, units) = owner.propertyWithUnits()
        val unit = owner.get("/api/v1/properties/$id/units").tree[0]
        val changed = owner.patch("/api/v1/units/${units[0]}", unit("Erdgeschoss", "70.00", 2), "\"${unit.path("version").asInt()}\"")
        assertEquals(200, changed.status, changed.toString())
        val check = owner.get("/api/v1/properties/$id").tree.path("areaCheck")
        assertEquals("MISMATCH", check.path("status").asString())
        assertEquals("208.00", check.path("unitsLivingArea").asString())
        assertEquals("-2.00", check.path("difference").asString())
    }

    @Test
    fun `items the lease doesn't allow are stored per tenancy`() {
        val owner = accounts.owner("pt04").client
        val (_, units) = owner.propertyWithUnits()
        val agreed = listOf("GRUNDSTEUER", "WASSERVERSORGUNG", "VERSICHERUNG")
        val created = owner.create("/api/v1/units/${units[0]}/tenancies", tenancy("Anna", "2025-01-01", agreed = agreed))
        assertEquals(
            agreed.sorted(),
            created.tree
                .path("agreedItems")
                .items()
                .map { it.asString() },
        )
        val all = owner.create("/api/v1/units/${units[1]}/tenancies", tenancy("Bea", "2025-01-01"))
        assertTrue(all.tree.path("agreedItems").isMissingNode, "absent = all BetrKV items")
        assertEquals(
            "VALIDATION_FAILED",
            owner.create("/api/v1/units/${units[2]}/tenancies", tenancy("Cem", "2025-01-01", agreed = listOf("PIZZA"))).code,
        )
    }

    @Test
    fun `changes need the current ETag`() {
        val owner = accounts.owner("etag").client
        val created = owner.create("/api/v1/properties", property)
        val id = created.tree.path("id").asString()
        val etag = created.header("ETag")
        assertEquals("PRECONDITION_REQUIRED", owner.patch("/api/v1/properties/$id", property, null).code)
        val changed = owner.patch("/api/v1/properties/$id", property + ("city" to "Halle"), etag)
        assertEquals(200, changed.status, changed.toString())
        assertEquals("Halle", changed.tree.path("city").asString())
        val stale = owner.patch("/api/v1/properties/$id", property, etag)
        assertEquals(412, stale.status)
        assertEquals("VERSION_CONFLICT", stale.code)
    }

    @Test
    fun `a retried create with the same Idempotency-Key creates once`() {
        val owner = accounts.owner("idem").client
        val first = owner.create("/api/v1/properties", property, key = "same-key")
        val second = owner.create("/api/v1/properties", property, key = "same-key")
        assertEquals(first.tree.path("id").asString(), second.tree.path("id").asString())
        assertEquals(1, owner.get("/api/v1/properties").tree.size())
        val misuse = owner.create("/api/v1/properties/${first.tree.path("id").asString()}/units", unit("A", "50"), key = "same-key")
        assertEquals("IDEMPOTENCY_KEY_REUSED", misuse.code)
        assertEquals("VALIDATION_FAILED", owner.post("/api/v1/properties", property).code, "Idempotency-Key is required")
    }

    @Test
    fun `deleting keeps the hierarchy intact`() {
        val owner = accounts.owner("del").client
        val (id, units) = owner.propertyWithUnits()
        owner.create("/api/v1/units/${units[0]}/tenancies", tenancy("Anna", "2025-01-01"))
        assertEquals("PROPERTY_HAS_UNITS", owner.delete("/api/v1/properties/$id").code)
        assertEquals("UNIT_HAS_TENANCIES", owner.delete("/api/v1/units/${units[0]}").code)
        assertEquals(204, owner.delete("/api/v1/units/${units[1]}").status)
        val tenancyId =
            owner
                .get("/api/v1/units/${units[0]}/tenancies")
                .tree[0]
                .path("id")
                .asString()
        assertEquals(204, owner.delete("/api/v1/tenancies/$tenancyId").status)
        assertEquals(404, owner.get("/api/v1/tenancies/$tenancyId").status)
    }

    @Test
    fun `another account sees nothing and can change nothing`() {
        val owner = accounts.owner("iso-a").client
        val (id, units) = owner.propertyWithUnits()
        val tenancyId =
            owner
                .create("/api/v1/units/${units[0]}/tenancies", tenancy("Anna", "2025-01-01"))
                .tree
                .path("id")
                .asString()
        val other = accounts.owner("iso-b").client

        assertEquals(0, other.get("/api/v1/properties").tree.size())
        assertEquals(404, other.get("/api/v1/properties/$id").status)
        assertEquals(404, other.get("/api/v1/properties/$id/units").status)
        assertEquals(404, other.get("/api/v1/units/${units[0]}/tenancies").status)
        assertEquals(404, other.get("/api/v1/tenancies/$tenancyId").status)
        assertEquals(404, other.create("/api/v1/properties/$id/units", unit("Fremd", "10")).status)
        assertEquals(404, other.create("/api/v1/units/${units[0]}/tenancies", tenancy("Fremd", "2026-01-01")).status)
        assertEquals(404, other.patch("/api/v1/tenancies/$tenancyId", tenancy("Fremd", "2025-01-01"), "\"0\"").status)
        assertEquals(404, other.delete("/api/v1/units/${units[2]}").status)
    }
}
