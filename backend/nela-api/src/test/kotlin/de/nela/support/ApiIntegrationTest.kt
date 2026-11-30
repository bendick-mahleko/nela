package de.nela.support

import de.nela.NelaApplication
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.test.context.ActiveProfiles
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.transaction.support.TransactionTemplate

/**
 * Base for integration tests: the `api` role on a random port against the shared containers, called
 * over real HTTP (cookies, CSRF, sessions), with one `worker` process per test run that sends the
 * queued mails.
 */
@SpringBootTest(
    webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
    properties = ["management.server.port=0"],
)
@ActiveProfiles("api", "test")
abstract class ApiIntegrationTest {
    @LocalServerPort
    var port: Int = 0

    @Autowired
    lateinit var jdbc: JdbcClient

    @Autowired
    lateinit var tx: TransactionTemplate

    val baseUrl: String get() = "http://localhost:$port"

    val accounts: Accounts by lazy {
        WorkerProcess.ensureRunning()
        Accounts(baseUrl)
    }

    fun client() = TestClient(baseUrl)

    companion object {
        @JvmStatic
        @DynamicPropertySource
        fun containers(registry: DynamicPropertyRegistry) = TestInfrastructure.register(registry)
    }
}

/** A worker process (the nela-worker container in production) shared by all tests of a JVM. */
object WorkerProcess {
    @Volatile
    private var context: ConfigurableApplicationContext? = null

    @Synchronized
    fun ensureRunning() {
        if (context != null) return
        val args = (TestInfrastructure.properties() + ("nela.jobs.poll-interval" to "200ms")).map { (k, v) -> "--$k=$v" }
        context = SpringApplicationBuilder(NelaApplication::class.java).profiles("worker", "test").run(*args.toTypedArray())
        Runtime.getRuntime().addShutdownHook(Thread { context?.close() })
    }
}
