package de.nela.identity

import de.nela.support.Accounts
import de.nela.support.Accounts.Companion.PASSWORD
import de.nela.support.Accounts.Companion.signup
import de.nela.support.ApiIntegrationTest
import de.nela.support.Mailbox
import de.nela.support.items
import org.junit.jupiter.api.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** AC-03, NF-04, NF-05: sign-up with terms and AVV, email verification, sign-in, optional 2FA, reset. */
class AuthIT : ApiIntegrationTest() {
    @Test
    fun `sign-up needs the confirmed email address before sign-in, and records the accepted terms`() {
        val client = client()
        val email = accounts.email("anna")
        assertEquals(202, client.post("/api/v1/auth/signup", signup(email, accountName = "Haus Linde")).status)

        val early = client.post("/api/v1/auth/login", mapOf("email" to email, "password" to PASSWORD))
        assertEquals(403, early.status)
        assertEquals("EMAIL_NOT_VERIFIED", early.code)

        assertEquals(204, client.post("/api/v1/auth/verify-email", mapOf("token" to Mailbox.token(email, "bestätigen"))).status)
        val login = client.post("/api/v1/auth/login", mapOf("email" to email, "password" to PASSWORD))
        assertEquals("AUTHENTICATED", login.tree.path("state").asString(), login.toString())
        assertEquals("OWNER", login.tree.path("role").asString())
        assertEquals(
            "Haus Linde",
            login.tree
                .path("account")
                .path("name")
                .asString(),
        )

        val session = client.get("/api/v1/auth/session")
        assertEquals("AUTHENTICATED", session.tree.path("state").asString())
        val accountId =
            UUID.fromString(
                session.tree
                    .path("account")
                    .path("id")
                    .asString(),
            )
        val terms =
            tx.execute {
                jdbc
                    .sql(
                        "SELECT set_config('app.account_id', :a, true)",
                    ).param("a", accountId.toString())
                    .query(String::class.java)
                    .single()
                jdbc
                    .sql(
                        "SELECT terms_version FROM terms_acceptance WHERE account_id = :a",
                    ).param("a", accountId)
                    .query(String::class.java)
                    .list()
            }
        assertEquals(listOf(Accounts.TERMS), terms, "NF-04: accepted terms and AVV stored with their version")

        assertEquals(204, client.post("/api/v1/auth/logout").status)
        assertEquals(
            "ANONYMOUS",
            client
                .get("/api/v1/auth/session")
                .tree
                .path("state")
                .asString(),
        )
        assertEquals(401, client.get("/api/v1/properties").status)
    }

    @Test
    fun `sign-up needs accepted current terms, a strong password and an account name`() {
        val client = client()
        val email = accounts.email("check")
        assertEquals("TERMS_REQUIRED", client.post("/api/v1/auth/signup", signup(email, accountName = "X", termsAccepted = false)).code)
        assertEquals("TERMS_OUTDATED", client.post("/api/v1/auth/signup", signup(email, accountName = "X", termsVersion = "2020-01")).code)
        assertEquals("ACCOUNT_NAME_REQUIRED", client.post("/api/v1/auth/signup", signup(email)).code)
        assertEquals(
            "WEAK_PASSWORD",
            client.post("/api/v1/auth/signup", signup(email, password = "${email}xyz", accountName = "Haus")).code,
        )
        assertEquals("VALIDATION_FAILED", client.post("/api/v1/auth/signup", signup(email, password = "kurz", accountName = "Haus")).code)
    }

    @Test
    fun `an address that is already registered gets the same answer and an email`() {
        val owner = accounts.owner("dupe")
        val again = client().post("/api/v1/auth/signup", signup(owner.email, accountName = "Zweites Haus"))
        assertEquals(202, again.status)
        assertTrue(Mailbox.latest(owner.email, "bereits ein NELA-Konto").contains("/anmelden"))
    }

    @Test
    fun `an unconfirmed sign-up with someone else's address doesn't block it`() {
        val email = accounts.email("besetzt")
        // Someone signs up with the address and never confirms it.
        assertEquals(
            202,
            client().post("/api/v1/auth/signup", signup(email, password = "fremdes-langes-passwort", accountName = "Fremdes Haus")).status,
        )
        // The real owner signs up too and is pointed to the password reset.
        assertEquals(202, client().post("/api/v1/auth/signup", signup(email, accountName = "Mein Haus")).status)
        assertTrue("/anmelden/passwort-vergessen" in Mailbox.latest(email, "schon angemeldet"))
        assertEquals(202, client().post("/api/v1/auth/password-reset", mapOf("email" to email)).status)
        val token = Mailbox.token(email, "Neues Passwort")
        assertEquals(204, client().post("/api/v1/auth/password-reset/confirm", mapOf("token" to token, "newPassword" to PASSWORD)).status)

        assertEquals(
            "AUTHENTICATED",
            client()
                .post("/api/v1/auth/login", mapOf("email" to email, "password" to PASSWORD))
                .tree
                .path("state")
                .asString(),
            "the reset confirmed the address",
        )
        assertEquals(
            "INVALID_CREDENTIALS",
            client()
                .post(
                    "/api/v1/auth/login",
                    mapOf(
                        "email" to email,
                        "password" to "fremdes-langes-passwort",
                    ),
                ).code,
        )
    }

    @Test
    fun `wrong passwords count towards a temporary lockout`() {
        val owner = accounts.owner("lock")
        val client = client()
        repeat(5) {
            val wrong = client.post("/api/v1/auth/login", mapOf("email" to owner.email, "password" to "falsch-falsch-falsch"))
            assertEquals("INVALID_CREDENTIALS", wrong.code)
        }
        val locked = client.post("/api/v1/auth/login", mapOf("email" to owner.email, "password" to PASSWORD))
        assertEquals(401, locked.status, "locked accounts look like wrong credentials")
        assertTrue(Mailbox.latest(owner.email, "vorübergehend gesperrt").contains("Minuten"))
    }

    @Test
    fun `state-changing requests need the CSRF token`() {
        val owner = accounts.owner("csrf")
        val response = owner.client.send("POST", "/api/v1/properties", mapOf("x" to 1), "Idempotency-Key" to "k1", csrf = false)
        assertEquals(403, response.status)
        assertEquals("CSRF_TOKEN_INVALID", response.code)
    }

    @Test
    fun `optional 2FA with TOTP and recovery codes`() {
        val owner = accounts.owner("totp")
        assertEquals("CURRENT_PASSWORD_WRONG", owner.client.post("/api/v1/me/totp", mapOf("password" to "falsch-falsch-falsch")).code)
        val enrolment = owner.client.post("/api/v1/me/totp", mapOf("password" to PASSWORD))
        assertEquals(200, enrolment.status, enrolment.toString())
        val secret = enrolment.tree.path("secret").asString()
        assertTrue(
            enrolment.tree
                .path("otpauthUri")
                .asString()
                .startsWith("otpauth://totp/NELA"),
        )
        val confirmed = owner.client.post("/api/v1/me/totp/confirm", mapOf("code" to Accounts.totpCode(secret)))
        assertEquals(200, confirmed.status, confirmed.toString())
        val recoveryCodes =
            confirmed.tree
                .path("codes")
                .items()
                .map { it.asString() }
        assertEquals(10, recoveryCodes.size)
        assertTrue("eingeschaltet" in Mailbox.latest(owner.email, "Zwei-Faktor-Anmeldung bei NELA eingeschaltet"))

        val client = client()
        val password = client.post("/api/v1/auth/login", mapOf("email" to owner.email, "password" to PASSWORD))
        assertEquals("SECOND_FACTOR_REQUIRED", password.tree.path("state").asString())
        assertEquals(401, client.get("/api/v1/properties").status, "the password step alone grants nothing")
        assertEquals("INVALID_CODE", client.post("/api/v1/auth/login/second-factor", mapOf("recoveryCode" to "AAAA-BBBB-CCCC")).code)
        val signedIn = client.post("/api/v1/auth/login/second-factor", mapOf("recoveryCode" to recoveryCodes.first().lowercase()))
        assertEquals("AUTHENTICATED", signedIn.tree.path("state").asString(), signedIn.toString())
        assertTrue(
            signedIn.tree
                .path("user")
                .path("totpEnabled")
                .asBoolean(),
        )

        val again = client()
        again.post("/api/v1/auth/login", mapOf("email" to owner.email, "password" to PASSWORD))
        assertEquals(
            "INVALID_CODE",
            again.post("/api/v1/auth/login/second-factor", mapOf("recoveryCode" to recoveryCodes.first())).code,
            "single use",
        )

        assertEquals(
            "CURRENT_PASSWORD_WRONG",
            owner.client.post("/api/v1/me/totp/disable", mapOf("password" to "falsch-falsch-falsch")).code,
        )
        assertEquals(204, owner.client.post("/api/v1/me/totp/disable", mapOf("password" to PASSWORD)).status)
        assertTrue("ausgeschaltet" in Mailbox.latest(owner.email, "Zwei-Faktor-Anmeldung bei NELA ausgeschaltet"))
        val withoutTotp = client().post("/api/v1/auth/login", mapOf("email" to owner.email, "password" to PASSWORD))
        assertEquals("AUTHENTICATED", withoutTotp.tree.path("state").asString())
    }

    @Test
    fun `a session alone can't guess the password on the 2FA pages`() {
        val owner = accounts.owner("totpguess")
        repeat(5) {
            assertEquals(
                "CURRENT_PASSWORD_WRONG",
                owner.client.post("/api/v1/me/totp", mapOf("password" to "falsch-$it-falsch-falsch")).code,
            )
        }
        assertEquals("RATE_LIMITED", owner.client.post("/api/v1/me/totp", mapOf("password" to PASSWORD)).code, "even the right one waits")
        assertEquals("RATE_LIMITED", owner.client.post("/api/v1/me/totp/disable", mapOf("password" to PASSWORD)).code)
    }

    @Test
    fun `password reset by email ends every session`() {
        val owner = accounts.owner("reset")
        assertEquals(202, client().post("/api/v1/auth/password-reset", mapOf("email" to owner.email)).status)
        assertEquals(202, client().post("/api/v1/auth/password-reset", mapOf("email" to "niemand@example.org")).status, "no enumeration")
        val token = Mailbox.token(owner.email, "Neues Passwort")
        val newPassword = "ganz-neue-lange-passphrase"
        assertEquals(
            204,
            client().post("/api/v1/auth/password-reset/confirm", mapOf("token" to token, "newPassword" to newPassword)).status,
        )
        assertEquals(
            "INVALID_TOKEN",
            client()
                .post(
                    "/api/v1/auth/password-reset/confirm",
                    mapOf(
                        "token" to token,
                        "newPassword" to newPassword,
                    ),
                ).code,
        )

        assertEquals(401, owner.client.get("/api/v1/properties").status, "the old session ended")
        assertEquals("INVALID_CREDENTIALS", client().post("/api/v1/auth/login", mapOf("email" to owner.email, "password" to PASSWORD)).code)
        assertEquals(
            "AUTHENTICATED",
            client()
                .post("/api/v1/auth/login", mapOf("email" to owner.email, "password" to newPassword))
                .tree
                .path("state")
                .asString(),
        )
    }

    @Test
    fun `the CSRF token counts only in the header, not as a form field`() {
        val owner = accounts.owner("csrf")
        val raw = checkNotNull(owner.client.cookie("XSRF-TOKEN")).toByteArray()
        // The masked form Spring accepts for a parameter, as a page that set the cookie itself could compute.
        val masked =
            java.util.Base64
                .getUrlEncoder()
                .encodeToString(ByteArray(raw.size) + raw)
        val form = "_csrf=" + java.net.URLEncoder.encode(masked, Charsets.UTF_8)
        val logout = owner.client.sendText("POST", "/api/v1/auth/logout", form, "application/x-www-form-urlencoded", csrf = false)
        assertEquals("CSRF_TOKEN_INVALID", logout.code, logout.toString())
        assertEquals(200, owner.client.get("/api/v1/properties").status, "still signed in")
        assertEquals(204, owner.client.post("/api/v1/auth/logout").status, "the header still works")
    }

    @Test
    fun `a successful reset ends the other reset links`() {
        val owner = accounts.owner("reset2")
        assertEquals(202, client().post("/api/v1/auth/password-reset", mapOf("email" to owner.email)).status)
        val older = Mailbox.token(owner.email, "Neues Passwort")
        assertEquals(202, client().post("/api/v1/auth/password-reset", mapOf("email" to owner.email)).status)
        var newer = older
        val deadline = System.currentTimeMillis() + 20_000
        while (newer == older && System.currentTimeMillis() < deadline) {
            Thread.sleep(200)
            newer = Mailbox.token(owner.email, "Neues Passwort")
        }
        check(newer != older) { "second reset mail" }

        val confirm = mapOf("token" to newer, "newPassword" to "ganz-neue-lange-passphrase")
        assertEquals(204, client().post("/api/v1/auth/password-reset/confirm", confirm).status)
        assertEquals(
            "INVALID_TOKEN",
            client().post("/api/v1/auth/password-reset/confirm", confirm + ("token" to older)).code,
            "the older link no longer works",
        )
    }

    @Test
    fun `sign-in and changes are written to the hash-chained audit log`() {
        val owner = accounts.owner("audit")
        val accountId =
            owner.client
                .get("/api/v1/auth/session")
                .tree
                .path("account")
                .path("id")
                .asString()
        val actions =
            tx.execute {
                jdbc
                    .sql("SELECT set_config('app.account_id', :a, true)")
                    .param("a", accountId)
                    .query(String::class.java)
                    .single()
                jdbc
                    .sql(
                        "SELECT action FROM audit_log WHERE account_id = CAST(:a AS uuid) ORDER BY seq",
                    ).param("a", accountId)
                    .query(String::class.java)
                    .list()
            }!!
        assertEquals(
            listOf("identity.account.created", "identity.terms.accepted", "identity.email.verified", "identity.login.succeeded"),
            actions,
        )
    }
}
