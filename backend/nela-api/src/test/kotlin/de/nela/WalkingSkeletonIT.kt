package de.nela

import de.nela.calc.NelaCalc
import de.nela.platform.storage.ObjectKeys
import de.nela.platform.storage.ObjectStorage
import de.nela.platform.system.StartupProbeJobHandler
import de.nela.support.TestInfrastructure
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Build plan Stage 1 exit gate, end to end: nela-api and nela-worker run as two separate
 * processes (here: two application contexts) against real PostgreSQL and S3. The API queues a
 * job in the nela database, the worker runs it and writes to the nela bucket, and
 * /api/v1/health reports every component UP.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WalkingSkeletonIT {
    private lateinit var api: ConfigurableApplicationContext
    private lateinit var worker: ConfigurableApplicationContext
    private val http = HttpClient.newHttpClient()

    @BeforeAll
    fun start() {
        api = start("api", "server.port=0", "management.server.port=0")
        worker = start("worker", "nela.jobs.poll-interval=200ms")
    }

    @AfterAll
    fun stop() {
        if (::worker.isInitialized) worker.close()
        if (::api.isInitialized) api.close()
    }

    @Test
    fun `startup probe queued by the API is processed by the worker and lands in the bucket`() {
        val jdbc = api.getBean(JdbcClient::class.java)
        var jobId: UUID? = null
        awaitTrue("startup probe job succeeded") {
            jobId =
                jdbc
                    .sql("SELECT id FROM job WHERE type = :type AND state = 'SUCCEEDED' LIMIT 1")
                    .param("type", StartupProbeJobHandler.TYPE)
                    .query(UUID::class.java)
                    .optional()
                    .orElse(null)
            jobId != null
        }
        val probe = api.getBean(ObjectStorage::class.java).get(ObjectKeys.system("probe/$jobId.json"))
        assertNotNull(probe, "probe object in the nela bucket")
        assertTrue(String(probe).contains("apiInstance"))
    }

    @Test
    fun `health reports database, object storage and worker UP`() {
        val json = api.getBean(JsonMapper::class.java)
        var body = ""
        awaitTrue("health UP") {
            val response = get("/api/v1/health")
            body = response.body()
            response.statusCode() == 200 && json.readTree(body).path("status").asString() == "UP"
        }
        val tree = json.readTree(body)
        listOf("database", "objectStorage", "worker").forEach {
            val component = tree.path("components").path(it)
            assertEquals("UP", component.path("status").asString(), "component $it")
            assertTrue(!component.has("detail"), "component $it must not carry detail when UP")
        }
        assertEquals("dev", tree.path("version").asString())
        assertEquals(NelaCalc.ENGINE_VERSION, tree.path("engineVersion").asString())
    }

    @Test
    fun `everything except health is refused with problem details`() {
        val response = get("/api/v1/does-not-exist")

        assertEquals(401, response.statusCode())
        assertTrue(
            response
                .headers()
                .firstValue("Content-Type")
                .orElse("")
                .startsWith("application/problem+json"),
        )
        val tree = api.getBean(JsonMapper::class.java).readTree(response.body())
        assertEquals("UNAUTHORIZED", tree.path("code").asString())
    }

    @Test
    fun `the worker process stays alive without a web server`() {
        // Virtual threads are daemon threads: without keep-alive the worker JVM exits after start-up.
        assertEquals("true", worker.environment.getProperty("spring.main.keep-alive"))
    }

    @Test
    fun `readiness probe on the management port answers without a session`() {
        val port = api.environment.getRequiredProperty("local.management.port")
        val response =
            http.send(
                HttpRequest.newBuilder(URI.create("http://localhost:$port/actuator/health/readiness")).GET().build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        assertEquals(200, response.statusCode(), response.body())
        assertTrue(response.body().contains("UP"))
    }

    @Test
    fun `metrics on the management port need Prometheus's bearer token`() {
        val port = api.environment.getRequiredProperty("local.management.port")

        fun metrics(vararg headers: String) =
            http.send(
                HttpRequest
                    .newBuilder(URI.create("http://localhost:$port/actuator/prometheus"))
                    .apply { if (headers.isNotEmpty()) headers(*headers) }
                    .GET()
                    .build(),
                HttpResponse.BodyHandlers.ofString(),
            )
        // Refused (the management port answers 403) – any container on the shared network could read them otherwise.
        assertTrue(metrics().statusCode() in setOf(401, 403), "without a token")
        assertTrue(metrics("Authorization", "Bearer wrong").statusCode() in setOf(401, 403), "with a wrong token")
        val ok = metrics("Authorization", "Bearer ${TestInfrastructure.METRICS_TOKEN}")
        assertEquals(200, ok.statusCode())
        assertTrue(ok.body().contains("jvm_memory_used_bytes"))
    }

    @Test
    fun `responses carry a request id`() {
        val response = get("/api/v1/health", "X-Request-Id" to "walking-skeleton-1")
        assertEquals("walking-skeleton-1", response.headers().firstValue("X-Request-Id").orElse(null))
    }

    private fun start(
        role: String,
        vararg extra: String,
    ): ConfigurableApplicationContext {
        // Command-line arguments: highest precedence, like real deployments' environment.
        val args = (TestInfrastructure.properties().map { (k, v) -> "$k=$v" } + extra).map { "--$it" }
        return SpringApplicationBuilder(NelaApplication::class.java)
            .profiles(role, "test")
            .run(*args.toTypedArray())
    }

    private fun get(
        path: String,
        vararg headers: Pair<String, String>,
    ): HttpResponse<String> {
        val port = api.environment.getRequiredProperty("local.server.port")
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port$path"))
                .apply { headers.forEach { (k, v) -> header(k, v) } }
                .GET()
                .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun awaitTrue(
        what: String,
        timeout: Duration = Duration.ofSeconds(30),
        condition: () -> Boolean,
    ) {
        val deadline = Instant.now().plus(timeout)
        while (Instant.now().isBefore(deadline)) {
            if (runCatching(condition).getOrDefault(false)) return
            Thread.sleep(250)
        }
        fail("Timed out waiting for: $what")
    }
}
