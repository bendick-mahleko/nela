package de.nela.identity

import de.nela.platform.tenancy.TenantContext
import de.nela.support.Accounts
import de.nela.support.ApiIntegrationTest
import de.nela.support.Mailbox
import de.nela.support.items
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Requirements §2 and the Stage 4 exit gate: a helper enters data but can't reach owner functions. */
class RolesIT : ApiIntegrationTest() {
    @Autowired
    lateinit var tenant: TenantContext

    @Test
    fun `a helper joins by invitation and enters master data`() {
        val owner = accounts.owner("team")
        val helper = accounts.helperOf(owner)

        val session = helper.client.get("/api/v1/auth/session").tree
        assertEquals(
            owner.client
                .get("/api/v1/auth/session")
                .tree
                .path("account")
                .path("id"),
            session.path("account").path("id"),
        )
        val created =
            helper.client.create(
                "/api/v1/properties",
                mapOf("street" to "Weg 1", "postalCode" to "01067", "city" to "Dresden", "totalLivingArea" to "100"),
            )
        assertEquals(201, created.status, created.toString())
        assertEquals(
            1,
            owner.client
                .get("/api/v1/properties")
                .tree
                .size(),
            "same account",
        )
        val members =
            owner.client
                .get("/api/v1/account/members")
                .tree
                .items()
                .map { it.path("role").asString() }
        assertEquals(listOf("OWNER", "HELPER"), members)
    }

    @Test
    fun `a helper can't manage members, invitations, the account or delete properties`() {
        val owner = accounts.owner("limits")
        val helper = accounts.helperOf(owner).client
        val property =
            owner.client
                .create(
                    "/api/v1/properties",
                    mapOf(
                        "street" to "Weg 2",
                        "postalCode" to "01067",
                        "city" to "Dresden",
                        "totalLivingArea" to "80",
                    ),
                ).tree
                .path("id")
                .asString()

        assertEquals("FORBIDDEN", helper.get("/api/v1/account/members").code)
        assertEquals("FORBIDDEN", helper.create("/api/v1/account/invitations", mapOf("email" to "x@example.org")).code)
        assertEquals("FORBIDDEN", helper.patch("/api/v1/account", mapOf("name" to "Neu"), "\"0\"").code)
        assertEquals("FORBIDDEN", helper.delete("/api/v1/properties/$property").code)
        assertEquals(200, helper.get("/api/v1/account").status, "reading the account name is fine")
    }

    @Test
    fun `invitation previews, single use and the right address`() {
        val owner = accounts.owner("invite")
        val email = accounts.email("invited")
        owner.client.create("/api/v1/account/invitations", mapOf("email" to email))
        assertEquals(
            listOf(email),
            owner.client
                .get("/api/v1/account/invitations")
                .tree
                .items()
                .map { it.path("email").asString() },
        )
        val token = Mailbox.token(email, "lädt Sie")

        val preview = client().get("/api/v1/invitations/$token").tree
        assertEquals("VALID", preview.path("state").asString())
        assertEquals("Haus invite", preview.path("accountName").asString())

        val wrongAddress = client().post("/api/v1/auth/signup", Accounts.signup(accounts.email("other"), invitationToken = token))
        assertEquals("INVITATION_OTHER_ACCOUNT", wrongAddress.code)
        assertEquals(202, client().post("/api/v1/auth/signup", Accounts.signup(email, invitationToken = token)).status)
        assertEquals(
            "USED",
            client()
                .get("/api/v1/invitations/$token")
                .tree
                .path("state")
                .asString(),
        )
        assertEquals("INVITATION_INVALID", client().post("/api/v1/auth/signup", Accounts.signup(email, invitationToken = token)).code)
        assertEquals("ALREADY_MEMBER", owner.client.create("/api/v1/account/invitations", mapOf("email" to email)).code)
    }

    @Test
    fun `an existing user accepts an invitation while signed in`() {
        val owner = accounts.owner("host")
        val guest = accounts.owner("guest")
        owner.client.create("/api/v1/account/invitations", mapOf("email" to guest.email))
        val token = Mailbox.token(guest.email, "lädt Sie")
        val accepted = guest.client.post("/api/v1/invitations/$token/accept")
        assertEquals(200, accepted.status, accepted.toString())
        assertEquals("HELPER", accepted.tree.path("role").asString())
        assertEquals(
            "Haus host",
            accepted.tree
                .path("account")
                .path("name")
                .asString(),
        )
    }

    @Test
    fun `removing a helper ends their sessions, the owner can't be removed`() {
        val owner = accounts.owner("remove")
        val helper = accounts.helperOf(owner)
        val members = owner.client.get("/api/v1/account/members").tree
        val ownerId = members[0].path("userId").asString()
        val helperId = members[1].path("userId").asString()

        assertEquals("OWNER_NOT_REMOVABLE", owner.client.delete("/api/v1/account/members/$ownerId").code)
        assertEquals(204, owner.client.delete("/api/v1/account/members/$helperId").status)
        assertEquals(401, helper.client.get("/api/v1/properties").status)
        val again = client().post("/api/v1/auth/login", mapOf("email" to helper.email, "password" to helper.password))
        assertEquals("INVALID_CREDENTIALS", again.code, "no account left to sign in to")
        assertTrue(
            owner.client
                .get("/api/v1/account/members")
                .tree
                .size() == 1,
        )
    }

    @Test
    fun `removing a member ends only their sessions in that account`() {
        val host = accounts.owner("host2")
        val guest = accounts.owner("guest2")
        host.client.create("/api/v1/account/invitations", mapOf("email" to guest.email))
        val token = Mailbox.token(guest.email, "lädt Sie")
        val inHost = client()
        assertEquals(200, inHost.post("/api/v1/auth/login", mapOf("email" to guest.email, "password" to guest.password)).status)
        assertEquals(200, inHost.post("/api/v1/invitations/$token/accept").status)
        // guest.client is still in the guest's own account; inHost is now in the host's account.
        val guestId =
            host.client
                .get("/api/v1/account/members")
                .tree
                .first { it.path("role").asString() == "HELPER" }
                .path("userId")
                .asString()

        assertEquals(204, host.client.delete("/api/v1/account/members/$guestId").status)
        assertEquals(401, inHost.get("/api/v1/properties").status, "signed out of the host's account")
        assertEquals(200, guest.client.get("/api/v1/properties").status, "still signed in to their own account")
    }

    @Test
    fun `invitations can be withdrawn, and a newer one or a removal ends the older links`() {
        val owner = accounts.owner("withdraw")
        val email = accounts.email("helfer")
        owner.client.create("/api/v1/account/invitations", mapOf("email" to email))
        val first = Mailbox.token(email, "lädt Sie")
        owner.client.create("/api/v1/account/invitations", mapOf("email" to email))
        val second = newerToken(email, first)
        assertEquals("INVITATION_INVALID", client().get("/api/v1/invitations/$first").code, "sending again replaces the older link")
        val open = owner.client.get("/api/v1/account/invitations").tree
        assertEquals(1, open.size())

        // A helper can't withdraw; the owner can, and the link stops working.
        val helper = accounts.helperOf(owner)
        val id = open[0].path("id").asString()
        assertEquals(403, helper.client.delete("/api/v1/account/invitations/$id").status)
        assertEquals(204, owner.client.delete("/api/v1/account/invitations/$id").status)
        assertEquals("INVITATION_INVALID", client().get("/api/v1/invitations/$second").code)
        assertEquals(404, owner.client.delete("/api/v1/account/invitations/$id").status)
        assertEquals(
            0,
            owner.client
                .get("/api/v1/account/invitations")
                .tree
                .size(),
        )

        // Removing a helper also withdraws whatever is still open for their address (an invitation from
        // before this fix, say), so an old link can't bring them back.
        val members =
            owner.client
                .get("/api/v1/account/members")
                .tree
                .items()
        val ownerId = UUID.fromString(members.first { it.path("role").asString() == "OWNER" }.path("userId").asString())
        val helperId = members.first { it.path("role").asString() == "HELPER" }.path("userId").asString()
        val accountId =
            UUID.fromString(
                owner.client
                    .get("/api/v1/account")
                    .tree
                    .path("id")
                    .asString(),
            )
        val stale = Tokens.newToken()
        tx.execute {
            tenant.enterAccount(accountId)
            jdbc
                .sql(
                    "INSERT INTO invitation (id, account_id, email, role, token_hash, invited_by, expires_at) " +
                        "VALUES (:id, :a, :e, 'HELPER', :h, :by, now() + interval '1 day')",
                ).param("id", UUID.randomUUID())
                .param("a", accountId)
                .param("e", helper.email)
                .param("h", Tokens.sha256(stale))
                .param("by", ownerId)
                .update()
        }
        assertEquals(
            "VALID",
            client()
                .get("/api/v1/invitations/$stale")
                .tree
                .path("state")
                .asString(),
        )
        assertEquals(204, owner.client.delete("/api/v1/account/members/$helperId").status)
        assertEquals("INVITATION_INVALID", client().get("/api/v1/invitations/$stale").code)
    }

    /** Waits for an invitation mail whose token differs from [previous]. */
    private fun newerToken(
        email: String,
        previous: String?,
    ): String {
        repeat(60) {
            val token = Mailbox.token(email, "lädt Sie")
            if (token != previous) return token
            Thread.sleep(500)
        }
        error("no newer invitation mail for $email")
    }

    @Test
    fun `the owner renames the account with the current ETag`() {
        val owner = accounts.owner("rename").client
        val account = owner.get("/api/v1/account")
        val renamed = owner.patch("/api/v1/account", mapOf("name" to "Haus am See"), account.header("ETag"))
        assertEquals(200, renamed.status, renamed.toString())
        assertEquals(
            "Haus am See",
            owner
                .get("/api/v1/auth/session")
                .tree
                .path("account")
                .path("name")
                .asString(),
        )
    }
}
