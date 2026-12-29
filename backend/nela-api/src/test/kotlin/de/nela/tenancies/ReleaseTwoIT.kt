package de.nela.tenancies

import de.nela.support.Accounts
import de.nela.support.ApiIntegrationTest
import de.nela.support.Houses
import de.nela.support.Houses.ok
import de.nela.support.Mailbox
import de.nela.support.TestClient
import de.nela.support.items
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Build plan Stage 14 (Release 2) through the API: units and tenants from the CSV template (PT-06),
 * and the landlord's tax advisor, who only reads statements and cost lists.
 */
class ReleaseTwoIT : ApiIntegrationTest() {
    private fun TestClient.csv(
        path: String,
        csv: String,
        vararg headers: Pair<String, String>,
    ) = sendText("POST", path, csv, "text/csv", *headers)

    private fun property(client: TestClient): String =
        client
            .create(
                "/api/v1/properties",
                mapOf("street" to "Birkenweg 3", "postalCode" to "04109", "city" to "Leipzig", "totalLivingArea" to "200.00"),
            ).ok()
            .path("id")
            .asString()

    @Test
    fun `units and tenants come from the CSV template, all or nothing (PT-06)`() {
        val client = accounts.owner("csvimport").client
        val property = property(client)
        client.create("/api/v1/properties/$property/units", mapOf("name" to "Erdgeschoss", "livingArea" to "70.00", "occupants" to 2)).ok()

        val template = client.get("/api/v1/properties/$property/import/template")
        assertEquals(200, template.status)
        assertTrue(template.body.startsWith("\uFEFFWohnung;Etage;Wohnfläche (m²);Personen;Mieter"), template.body.take(80))
        assertTrue("Erdgeschoss;;70,00;2;" in template.body)

        val good =
            """
            Wohnung;Etage;Wohnfläche (m²);Personen;Mieter (mehrere mit Komma);Einzug;Auszug;Vorauszahlung Betriebskosten (€/Monat);Vorauszahlung Heizung (€/Monat);E-Mail;Anschrift für die Abrechnung
            Erdgeschoss;;70,00;2;Anna Erdmann;01.01.2024;;75,00;95,00;anna@example.org;
            Obergeschoss;1. OG;60,50;1;Ben Ober;01.05.2023;30.06.2027;55,00;70,00;;"Neue Str. 1; 04103 Leipzig"
            Obergeschoss;;;;Clara Weiß, Carl Weiß;01.07.2027;;60;75;;
            Dachgeschoss;2. OG;69,50;3;;;;;;;
            """.trimIndent()
        val preview = client.csv("/api/v1/properties/$property/import/preview", good).ok()
        assertEquals(emptyList(), preview.path("errors").items().map { it.toString() })
        assertEquals(
            listOf("Erdgeschoss" to true, "Obergeschoss" to false, "Dachgeschoss" to false),
            preview.path("units").items().map {
                it.path("name").asString() to
                    it.path("existing").asBoolean()
            },
        )
        assertEquals(3, preview.path("tenancies").size())
        assertEquals(1, client.get("/api/v1/properties/$property/units").ok().size(), "the preview saves nothing")

        val key =
            "Idempotency-Key" to
                java.util.UUID
                    .randomUUID()
                    .toString()
        val imported = client.csv("/api/v1/properties/$property/import", good, key)
        assertEquals(201, imported.status, imported.toString())
        val again = client.csv("/api/v1/properties/$property/import", good, key)
        assertEquals(200, again.status)
        assertEquals(0, again.tree.path("tenancies").size())
        val units = client.get("/api/v1/properties/$property/units").ok().items()
        assertEquals(listOf("Erdgeschoss", "Obergeschoss", "Dachgeschoss"), units.map { it.path("name").asString() })
        val og = units.single { it.path("name").asString() == "Obergeschoss" }
        val tenancies = client.get("/api/v1/units/${og.path("id").asString()}/tenancies").ok().items()
        assertEquals(
            listOf(listOf("Ben Ober"), listOf("Clara Weiß", "Carl Weiß")),
            tenancies.map { t ->
                t.path("tenantNames").items().map { it.asString() }
            },
        )
        assertEquals("Neue Str. 1; 04103 Leipzig", tenancies[0].path("correspondenceAddress").asString())

        // Every faulty line is named, and nothing is created.
        val bad =
            """
            Erdgeschoss;;70,00;2;Dora Neu;01.06.2025;;80,00;90,00;;
            Keller;;0;1;;;;;;;
            Garage;;20,00;1;Egon;31.02.2028;;;;;
            Garage;;25,00;1;Fritz;01.01.2028;;;;;
            Hof;;30,00;1;Gerd;01.01.2028;01.01.2027;;;keine-mail;
            """.trimIndent()
        val rejected =
            client.csv(
                "/api/v1/properties/$property/import",
                bad,
                "Idempotency-Key" to
                    java.util.UUID
                        .randomUUID()
                        .toString(),
            )
        assertEquals("IMPORT_INVALID", rejected.code)
        assertEquals(
            listOf(
                1 to "TENANCY_OVERLAP",
                2 to "INVALID_AREA",
                3 to "INVALID_DATE",
                4 to "UNIT_CONFLICT",
                5 to "TENANCY_ENDS_BEFORE_START",
            ),
            rejected.tree
                .path("errors")
                .items()
                .map { it.path("line").asInt() to it.path("code").asString() },
        )
        assertEquals(3, client.get("/api/v1/properties/$property/units").ok().size())
    }

    @Test
    fun `the tax advisor reads statements and cost lists, and changes nothing`() {
        val owner = accounts.owner("steuer")
        val house = Houses.create(owner.client)
        Houses.sender(owner.client)
        val version = Houses.finalised(owner.client, house.period)
        val versionId = version.path("id").asString()

        val email = accounts.email("berater")
        val invited = owner.client.create("/api/v1/account/invitations", mapOf("email" to email, "role" to "TAX_ADVISOR")).ok()
        assertEquals("TAX_ADVISOR", invited.path("role").asString())
        assertEquals(
            "INVITATION_ROLE_INVALID",
            owner.client
                .create(
                    "/api/v1/account/invitations",
                    mapOf(
                        "email" to accounts.email("x"),
                        "role" to "OWNER",
                    ),
                ).code,
        )
        val advisor = TestClient(baseUrl)
        val token = Mailbox.token(email, "lädt Sie")
        val mail = Mailbox.latest(email, "lädt Sie")
        assertTrue("als Steuerberater zu „Haus steuer“" in mail, mail)
        assertTrue("mitzuhelfen" !in mail, mail)
        assertEquals(202, advisor.post("/api/v1/auth/signup", Accounts.signup(email, invitationToken = token)).status)
        val login = advisor.post("/api/v1/auth/login", mapOf("email" to email, "password" to Accounts.PASSWORD))
        assertEquals("TAX_ADVISOR", login.tree.path("role").asString(), login.toString())

        // Reads: properties, periods, costs, statements and their documents.
        for (path in listOf(
            "/api/v1/properties",
            "/api/v1/properties/${house.property}/periods",
            "/api/v1/periods/${house.period}/costs",
            "/api/v1/periods/${house.period}/statements",
            "/api/v1/statements/$versionId",
        )) {
            assertEquals(200, advisor.get(path).status, path)
        }
        val summary =
            version
                .path("documents")
                .items()
                .first { it.path("kind").asString() == "LANDLORD_SUMMARY" }
                .path("id")
                .asString()
        assertEquals(303, advisor.get("/api/v1/statements/$versionId/documents/$summary").status)

        // No tenancy details, billing, members or changes.
        assertEquals(403, advisor.get("/api/v1/units/${house.units[0]}/tenancies").status)
        assertEquals(403, advisor.get("/api/v1/billing").status)
        assertEquals(403, advisor.get("/api/v1/account/members").status)
        assertEquals(
            403,
            advisor
                .create(
                    "/api/v1/periods/${house.period}/costs",
                    mapOf(
                        "category" to "GRUNDSTEUER",
                        "description" to "x",
                        "amount" to "1.00",
                        "passableAmount" to "1.00",
                        "labourAmount" to "0.00",
                    ),
                ).status,
        )
        assertEquals(403, advisor.create("/api/v1/periods/${house.period}/reopen", emptyMap<String, Any>()).status)
        assertEquals(403, advisor.create("/api/v1/properties/${house.property}/import", mapOf<String, Any>()).status)
        assertEquals(201, advisor.create("/api/v1/support", mapOf("topic" to "QUESTION", "message" to "Wo finde ich die Anlage V?")).status)
    }

    @Test
    fun `a tax advisor joins a second landlord while signed in and switches between the accounts`() {
        val first = accounts.owner("kanzlei1")
        Houses.create(first.client)
        val second = accounts.owner("kanzlei2")
        val email = accounts.email("berater2")

        first.client.create("/api/v1/account/invitations", mapOf("email" to email, "role" to "TAX_ADVISOR")).ok()
        val advisor = TestClient(baseUrl)
        val token = Mailbox.token(email, "lädt Sie")
        assertEquals(202, advisor.post("/api/v1/auth/signup", Accounts.signup(email, invitationToken = token)).status)
        assertEquals(
            "TAX_ADVISOR",
            advisor
                .post("/api/v1/auth/login", mapOf("email" to email, "password" to Accounts.PASSWORD))
                .ok()
                .path("role")
                .asString(),
        )

        // The second landlord's invitation: accepted while signed in as TAX_ADVISOR (was 403).
        second.client.create("/api/v1/account/invitations", mapOf("email" to email, "role" to "TAX_ADVISOR")).ok()
        var token2 = token
        val deadline = System.currentTimeMillis() + 20_000
        while (token2 == token && System.currentTimeMillis() < deadline) {
            Thread.sleep(200)
            token2 = Mailbox.token(email, "lädt Sie")
        }
        assertEquals(
            "TAX_ADVISOR",
            advisor
                .get("/api/v1/invitations/$token2")
                .ok()
                .path("role")
                .asString(),
        )
        val joined = advisor.post("/api/v1/invitations/$token2/accept").ok()
        assertEquals("Haus kanzlei2", joined.path("account").path("name").asString())
        assertEquals(listOf("Haus kanzlei1", "Haus kanzlei2"), joined.path("accounts").items().map { it.path("name").asString() })
        assertEquals(0, advisor.get("/api/v1/properties").ok().size())

        // Switching back: the first landlord's data, still read-only.
        val firstId =
            joined
                .path("accounts")
                .items()
                .first { it.path("name").asString() == "Haus kanzlei1" }
                .path("id")
                .asString()
        val switched = advisor.send("PUT", "/api/v1/me/current-account", mapOf("accountId" to firstId)).ok()
        assertEquals("Haus kanzlei1", switched.path("account").path("name").asString())
        assertEquals("TAX_ADVISOR", switched.path("role").asString())
        assertEquals(1, advisor.get("/api/v1/properties").ok().size())
        assertEquals(403, advisor.get("/api/v1/account/members").status)

        // An account the user doesn't belong to looks like any unknown id.
        assertEquals(404, advisor.send("PUT", "/api/v1/me/current-account", mapOf("accountId" to UUID.randomUUID().toString())).status)
        val otherOwner = accounts.owner("fremd")
        val otherId =
            otherOwner.client
                .get("/api/v1/auth/session")
                .tree
                .path("account")
                .path("id")
                .asString()
        assertEquals(404, advisor.send("PUT", "/api/v1/me/current-account", mapOf("accountId" to otherId)).status)
        assertEquals(
            "Haus kanzlei1",
            advisor
                .get("/api/v1/auth/session")
                .tree
                .path("account")
                .path("name")
                .asString(),
        )
    }
}
