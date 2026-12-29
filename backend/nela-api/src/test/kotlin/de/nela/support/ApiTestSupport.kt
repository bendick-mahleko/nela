package de.nela.support

// Adapted from ERIKA's ApiTestSupport (ADR 0002).

import de.nela.identity.Base32
import de.nela.identity.Totp
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.CookieManager
import java.net.CookiePolicy
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Jackson 3 nodes as a Kotlin list (JsonNode has its own `map`). */
fun JsonNode.items(): List<JsonNode> = (0 until size()).map { get(it) }

class Response(
    val status: Int,
    val body: String,
    val headers: java.net.http.HttpHeaders,
    private val json: JsonMapper,
) {
    val tree: JsonNode by lazy { json.readTree(body.ifBlank { "{}" }) }

    fun header(name: String): String? = headers.firstValue(name).orElse(null)

    val code: String get() = tree.path("code").asString()

    override fun toString() = "HTTP $status $body"
}

/** One browser: keeps cookies (session, CSRF) and sends the CSRF header like the web app. */
class TestClient(
    private val baseUrl: String,
    private val json: JsonMapper = JsonMapper.builder().build(),
    /** Simulated client IP, so rate limits don't interfere between tests. */
    val ip: String = nextIp(),
) {
    private val cookies = CookieManager(null, CookiePolicy.ACCEPT_ALL)
    private val http = HttpClient.newBuilder().cookieHandler(cookies).build()

    fun get(path: String) = send("GET", path, null)

    fun post(
        path: String,
        body: Any? = null,
        vararg headers: Pair<String, String>,
    ) = send("POST", path, body, *headers)

    /** A creating POST with a fresh Idempotency-Key. */
    fun create(
        path: String,
        body: Any,
        key: String = UUID.randomUUID().toString(),
    ) = post(path, body, "Idempotency-Key" to key)

    fun patch(
        path: String,
        body: Any,
        etag: String?,
    ) = if (etag == null) send("PATCH", path, body) else send("PATCH", path, body, "If-Match" to etag)

    fun delete(path: String) = send("DELETE", path, null)

    fun put(
        path: String,
        body: Any,
        etag: String,
    ) = send("PUT", path, body, "If-Match" to etag)

    /** A request with a non-JSON body, e.g. a CSV file. */
    fun sendText(
        method: String,
        path: String,
        text: String,
        contentType: String,
        vararg headers: Pair<String, String>,
        csrf: Boolean = true,
    ): Response {
        if (method != "GET" && cookie("XSRF-TOKEN") == null) get("/api/v1/auth/session")
        val builder =
            HttpRequest
                .newBuilder(URI.create("$baseUrl$path"))
                .header("X-Forwarded-For", ip)
                .header("Content-Type", contentType)
        if (csrf) cookie("XSRF-TOKEN")?.let { builder.header("X-XSRF-TOKEN", it) }
        headers.forEach { (k, v) -> builder.header(k, v) }
        val response =
            http.send(
                builder.method(method, HttpRequest.BodyPublishers.ofString(text)).build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        return Response(response.statusCode(), response.body(), response.headers(), json)
    }

    fun send(
        method: String,
        path: String,
        body: Any?,
        vararg headers: Pair<String, String>,
        csrf: Boolean = true,
    ): Response {
        if (csrf && method != "GET" && cookie("XSRF-TOKEN") == null) get("/api/v1/auth/session")
        val builder = HttpRequest.newBuilder(URI.create("$baseUrl$path")).header("X-Forwarded-For", ip)
        if (csrf) cookie("XSRF-TOKEN")?.let { builder.header("X-XSRF-TOKEN", it) }
        headers.forEach { (k, v) -> builder.header(k, v) }
        val publisher =
            if (body == null) {
                HttpRequest.BodyPublishers.noBody()
            } else {
                builder.header("Content-Type", "application/json")
                HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))
            }
        val response = http.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
        return Response(response.statusCode(), response.body(), response.headers(), json)
    }

    /** A GET whose body is binary (ZIP, PDF), with the session's cookies. */
    fun getBytes(path: String): Pair<Int, ByteArray> {
        val request =
            HttpRequest
                .newBuilder(URI.create("$baseUrl$path"))
                .header("X-Forwarded-For", ip)
                .GET()
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofByteArray())
        return response.statusCode() to response.body()
    }

    fun cookie(name: String): String? =
        cookies.cookieStore.cookies
            .firstOrNull { it.name == name }
            ?.value

    fun forgetCookie(name: String) {
        cookies.cookieStore.cookies
            .filter { it.name == name }
            .forEach { cookies.cookieStore.remove(null, it) }
    }

    companion object {
        private val counter = AtomicInteger(1)

        fun nextIp(): String = counter.getAndIncrement().let { "10.42.${it / 250}.${it % 250 + 1}" }
    }
}

/** Reads the mails NELA sent, from Mailpit's API. */
object Mailbox {
    private val http = HttpClient.newHttpClient()
    private val json = JsonMapper.builder().build()

    /** The newest message to [address] whose subject contains [subject], waiting for the worker to send it. */
    fun latest(
        address: String,
        subject: String,
        timeout: Duration = Duration.ofSeconds(20),
    ): String {
        val deadline = Instant.now().plus(timeout)
        while (Instant.now().isBefore(deadline)) {
            val query = URLEncoder.encode("to:\"$address\" subject:\"$subject\"", Charsets.UTF_8)
            val found = get("/api/v1/search?query=$query").path("messages")
            if (found.size() > 0) return get("/api/v1/message/${found[0].path("ID").asString()}").path("Text").asString()
            Thread.sleep(200)
        }
        error("No mail to $address with subject '$subject'")
    }

    /** The newest matching message as Mailpit's JSON (MessageID, Attachments, Text, ...). */
    fun message(
        address: String,
        subject: String,
        timeout: Duration = Duration.ofSeconds(30),
    ): JsonNode {
        val deadline = Instant.now().plus(timeout)
        while (Instant.now().isBefore(deadline)) {
            val query = URLEncoder.encode("to:\"$address\" subject:\"$subject\"", Charsets.UTF_8)
            val found = get("/api/v1/search?query=$query").path("messages")
            if (found.size() > 0) return get("/api/v1/message/${found[0].path("ID").asString()}")
            Thread.sleep(200)
        }
        error("No mail to $address with subject '$subject'")
    }

    /** The token in the first link of the newest matching mail (`?token=...`). */
    fun token(
        address: String,
        subject: String,
    ): String = Regex("token=([A-Za-z0-9_-]+)").find(latest(address, subject))?.groupValues?.get(1) ?: error("no token in mail")

    private fun get(path: String): JsonNode =
        json.readTree(
            http
                .send(
                    HttpRequest.newBuilder(URI.create(TestInfrastructure.mailpitApi + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString(),
                ).body(),
        )
}

/** Signed-up and verified test accounts. */
class Accounts(
    private val baseUrl: String,
) {
    data class Signed(
        val client: TestClient,
        val email: String,
        val password: String,
    )

    fun email(prefix: String) = "$prefix-${UUID.randomUUID().toString().take(8)}@example.org"

    /** Signs up, confirms the email address from the mail and signs in. */
    fun owner(
        prefix: String = "owner",
        password: String = PASSWORD,
    ): Signed {
        val client = TestClient(baseUrl)
        val email = email(prefix)
        val signup = client.post("/api/v1/auth/signup", signup(email, password, accountName = "Haus $prefix"))
        check(signup.status == 202) { "signup: $signup" }
        val verify = client.post("/api/v1/auth/verify-email", mapOf("token" to Mailbox.token(email, "bestätigen")))
        check(verify.status == 204) { "verify: $verify" }
        val login = client.post("/api/v1/auth/login", mapOf("email" to email, "password" to password))
        check(login.status == 200 && login.tree.path("state").asString() == "AUTHENTICATED") { "login: $login" }
        return Signed(client, email, password)
    }

    /** The owner invites a new address; the helper signs up with the link and signs in. */
    fun helperOf(owner: Signed): Signed {
        val email = email("helper")
        val invite = owner.client.create("/api/v1/account/invitations", mapOf("email" to email))
        check(invite.status == 201) { "invite: $invite" }
        val token = Mailbox.token(email, "lädt Sie")
        val helper = TestClient(baseUrl)
        val signup = helper.post("/api/v1/auth/signup", signup(email, PASSWORD, invitationToken = token))
        check(signup.status == 202) { "helper signup: $signup" }
        val login = helper.post("/api/v1/auth/login", mapOf("email" to email, "password" to PASSWORD))
        check(login.tree.path("role").asString() == "HELPER") { "helper login: $login" }
        return Signed(helper, email, PASSWORD)
    }

    companion object {
        const val PASSWORD = "eine-lange-sichere-passphrase"
        const val TERMS = "2027-05"

        fun signup(
            email: String,
            password: String = PASSWORD,
            accountName: String? = null,
            invitationToken: String? = null,
            termsAccepted: Boolean = true,
            termsVersion: String = TERMS,
        ) = buildMap {
            put("email", email)
            put("password", password)
            put("displayName", "Test ${email.substringBefore('@')}")
            put("termsAccepted", termsAccepted)
            put("termsVersion", termsVersion)
            accountName?.let { put("accountName", it) }
            invitationToken?.let { put("invitationToken", it) }
        }

        /** The current TOTP code for a Base32 secret (what the authenticator app shows). */
        fun totpCode(secret: String): String {
            val totp = Totp()
            return totp.code(Base32.decode(secret), totp.currentStep())
        }
    }
}
