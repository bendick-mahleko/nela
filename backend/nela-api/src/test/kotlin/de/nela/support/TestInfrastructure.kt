package de.nela.support

import org.springframework.test.context.DynamicPropertyRegistry
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.lifecycle.Startables
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.MountableFile
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.model.CreateBucketRequest
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.node.ObjectNode
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration

/**
 * PostgreSQL, S3 (SeaweedFS), SMTP (Mailpit) and ClamAV containers shared by all integration tests in a JVM.
 *
 * They use the same bootstrap files as the local Docker Compose stack, so tests exercise the
 * real role set-up (nela_owner / nela_app) and the real bucket policy. Both containers also
 * host a simulated ERIKA neighbour (database `erika`, bucket `erika-originals`), as on the
 * shared server, so isolation between the two apps can be tested.
 */
object TestInfrastructure {
    const val BUCKET = "nela"
    const val ERIKA_BUCKET = "erika-originals"
    const val NELA_ACCESS_KEY = "nela-dev"
    const val NELA_SECRET_KEY = "nela-dev-secret"
    const val ERIKA_ACCESS_KEY = "erika-dev"
    const val ERIKA_SECRET_KEY = "erika-dev-secret"

    private val postgres =
        PostgreSQLContainer("postgres:16.15-alpine")
            .withDatabaseName("nela")
            .withUsername("postgres")
            .withPassword("postgres_dev")
            // Longer than the 60 s default: on a busy Docker host the first start can take more.
            .withStartupTimeout(Duration.ofMinutes(3))
            .withCopyFileToContainer(
                MountableFile.forHostPath("../../infra/local/postgres/01-roles.sql"),
                "/docker-entrypoint-initdb.d/01-roles.sql",
            ).withCopyFileToContainer(
                MountableFile.forClasspathResource("neighbour/02-erika-neighbour.sql"),
                "/docker-entrypoint-initdb.d/02-erika-neighbour.sql",
            )

    private val s3: GenericContainer<*> =
        GenericContainer("chrislusf/seaweedfs:4.50")
            .withCommand("mini", "-dir=/data", "-s3.config=/etc/seaweedfs/s3.json")
            // 0644: the image drops to its own user, and on Linux a temp file is 0600 (owner only).
            .withCopyFileToContainer(MountableFile.forHostPath(s3ConfigWithErikaNeighbour(), READABLE), "/etc/seaweedfs/s3.json")
            .withExposedPorts(S3_PORT)
            .waitingFor(Wait.forHttp("/healthz").forPort(S3_PORT))

    private val mailpit: GenericContainer<*> =
        GenericContainer("axllent/mailpit:v1.34.0")
            .withExposedPorts(SMTP_PORT, MAILPIT_API_PORT)
            .waitingFor(Wait.forHttp("/livez").forPort(MAILPIT_API_PORT))

    // Real ClamAV (Stage 5 exit gate: EICAR is rejected), as in ERIKA. Signatures ship with the image;
    // freshclam is off so tests don't depend on the internet. clamd opens its port only after loading
    // the signatures (about a minute).
    private val clamav: GenericContainer<*> =
        GenericContainer("clamav/clamav:1.4.7")
            .withEnv("CLAMAV_NO_FRESHCLAMD", "true")
            .withEnv("CLAMAV_NO_MILTERD", "true")
            .withExposedPorts(CLAMAV_PORT)
            .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(5)))

    init {
        Startables.deepStart(postgres, s3, mailpit, clamav).join()
        createBuckets()
    }

    private val host: String get() = postgres.host
    private val pgPort: Int get() = postgres.getMappedPort(5432)

    fun jdbcUrl(database: String = "nela"): String =
        "jdbc:postgresql://$host:$pgPort/$database" + if (database == "nela") "?currentSchema=nela" else ""

    /**
     * A new, empty database set up like `nela` by `01-roles.sql` (schema `nela` owned by nela_owner, btree_gist),
     * for tests that run the migrations themselves. Returns its JDBC URL; [superuser] connects to it.
     */
    fun freshDatabase(name: String): String {
        superuser("postgres").use { it.createStatement().execute("CREATE DATABASE $name") }
        superuser(name).use {
            it.createStatement().execute(
                """
                CREATE SCHEMA nela AUTHORIZATION nela_owner;
                GRANT USAGE ON SCHEMA nela TO nela_app;
                CREATE EXTENSION IF NOT EXISTS btree_gist SCHEMA nela;
                """.trimIndent(),
            )
        }
        return jdbcUrl(name) + "?currentSchema=nela"
    }

    fun superuser(database: String): java.sql.Connection =
        java.sql.DriverManager.getConnection(jdbcUrl(database), postgres.username, postgres.password)

    val s3Endpoint: String
        get() = "http://${s3.host}:${s3.getMappedPort(S3_PORT)}"

    /** Mailpit's HTTP API (messages received over SMTP). */
    val mailpitApi: String
        get() = "http://${mailpit.host}:${mailpit.getMappedPort(MAILPIT_API_PORT)}"

    /** Spring properties pointing the application at the containers. */
    fun properties(): Map<String, String> =
        mapOf(
            "spring.datasource.url" to jdbcUrl(),
            "spring.datasource.username" to "nela_app",
            "spring.datasource.password" to "nela_app_dev",
            "spring.flyway.user" to "nela_owner",
            "spring.flyway.password" to "nela_owner_dev",
            "nela.storage.endpoint" to s3Endpoint,
            "nela.storage.access-key" to NELA_ACCESS_KEY,
            "nela.storage.secret-key" to NELA_SECRET_KEY,
            "nela.storage.bucket" to BUCKET,
            "nela.clamav.host" to clamav.host,
            "nela.clamav.port" to clamav.getMappedPort(CLAMAV_PORT).toString(),
            "spring.mail.host" to mailpit.host,
            "spring.mail.port" to mailpit.getMappedPort(SMTP_PORT).toString(),
            "spring.mail.properties[mail.smtp.starttls.enable]" to "false",
            "nela.identity.totp-encryption-key" to "ZGV2LW9ubHktbmVsYS10b3RwLWtleS0zMi1ieXRlcyE=",
            "nela.identity.secure-cookies" to "false",
            "server.servlet.session.cookie.secure" to "false",
            // Every test client has its own IP (X-Forwarded-For), but the whole suite signs in a lot.
            "nela.identity.login-rate-limit" to "1000",
            "nela.mail.webhook-secret" to MAIL_WEBHOOK_SECRET,
            "nela.management.metrics-token" to METRICS_TOKEN,
            // Low enough for StatementsIT to reach the daily email cap.
            "nela.statements.mails-per-day" to "3",
            // The breach check calls a public API; PasswordPolicyTest covers it with a local stand-in.
            "nela.passwords.breach-check" to "false",
        )

    fun register(registry: DynamicPropertyRegistry) {
        properties().forEach { (key, value) -> registry.add(key) { value } }
    }

    fun s3Client(
        accessKey: String,
        secretKey: String,
    ): S3Client =
        S3Client
            .builder()
            .region(Region.EU_CENTRAL_1)
            .endpointOverride(URI.create(s3Endpoint))
            .forcePathStyle(true)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secretKey)))
            .build()

    /** infra/local/seaweedfs/s3.json plus an ERIKA identity that may only reach ERIKA's bucket. */
    private fun s3ConfigWithErikaNeighbour(): Path {
        val json = JsonMapper.builder().build()
        val config = json.readTree(Path.of("../../infra/local/seaweedfs/s3.json").toFile()) as ObjectNode
        val erika =
            json.createObjectNode().apply {
                put("name", "erika-app")
                putArray("credentials").addObject().put("accessKey", ERIKA_ACCESS_KEY).put("secretKey", ERIKA_SECRET_KEY)
                putArray("actions").add("Read:$ERIKA_BUCKET").add("Write:$ERIKA_BUCKET").add("List:$ERIKA_BUCKET")
            }
        config.withArray("identities").add(erika)
        return Files.createTempFile("s3-config", ".json").also { Files.writeString(it, json.writeValueAsString(config)) }
    }

    private fun createBuckets() {
        // Admin key, as in infra/local/seaweedfs/init.sh; the app keys may not create buckets.
        s3Client("seaweed_admin", "seaweed_admin_dev").use { admin ->
            listOf(BUCKET, ERIKA_BUCKET).forEach { admin.createBucket(CreateBucketRequest.builder().bucket(it).build()) }
        }
    }

    private const val S3_PORT = 8333
    private const val READABLE = 420 // 0644
    private const val SMTP_PORT = 1025
    private const val MAILPIT_API_PORT = 8025
    const val MAIL_WEBHOOK_SECRET = "test-webhook-secret"
    const val METRICS_TOKEN = "test-metrics-token"
    private const val CLAMAV_PORT = 3310
}
