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

/**
 * PostgreSQL and S3 (SeaweedFS) containers shared by all integration tests in a JVM.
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
            .withCopyFileToContainer(MountableFile.forHostPath(s3ConfigWithErikaNeighbour()), "/etc/seaweedfs/s3.json")
            .withExposedPorts(S3_PORT)
            .waitingFor(Wait.forHttp("/healthz").forPort(S3_PORT))

    init {
        Startables.deepStart(postgres, s3).join()
        createBuckets()
    }

    private val host: String get() = postgres.host
    private val pgPort: Int get() = postgres.getMappedPort(5432)

    fun jdbcUrl(database: String = "nela"): String =
        "jdbc:postgresql://$host:$pgPort/$database" + if (database == "nela") "?currentSchema=nela" else ""

    val s3Endpoint: String
        get() = "http://${s3.host}:${s3.getMappedPort(S3_PORT)}"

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
}
