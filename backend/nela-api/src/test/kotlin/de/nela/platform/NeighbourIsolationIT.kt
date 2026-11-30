package de.nela.platform

import de.nela.support.TestInfrastructure
import org.junit.jupiter.api.Test
import software.amazon.awssdk.core.sync.RequestBody
import software.amazon.awssdk.services.s3.model.GetObjectRequest
import software.amazon.awssdk.services.s3.model.PutObjectRequest
import software.amazon.awssdk.services.s3.model.S3Exception
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * NELA runs beside ERIKA on the same PostgreSQL server and object storage but keeps its own
 * database and bucket with separate credentials (Software Design §2, §9). The test containers
 * host a simulated ERIKA set up the way ERIKA's own bootstrap does it; neither app's
 * credentials may open the other's data (build plan Stage 1 exit gate).
 */
class NeighbourIsolationIT {
    private val infra = TestInfrastructure

    @Test
    fun `ERIKA's database role cannot connect to the nela database`() {
        assertFailsWith<SQLException> { DriverManager.getConnection(infra.jdbcUrl("nela"), "erika_app", "erika_app_dev").close() }
    }

    @Test
    fun `NELA's database roles cannot connect to ERIKA's database`() {
        listOf("nela_app" to "nela_app_dev", "nela_owner" to "nela_owner_dev").forEach { (user, password) ->
            assertFailsWith<SQLException>("$user must not reach erika") {
                DriverManager.getConnection(infra.jdbcUrl("erika"), user, password).close()
            }
        }
    }

    @Test
    fun `NELA's own roles can connect to the nela database`() {
        DriverManager.getConnection(infra.jdbcUrl("nela"), "nela_app", "nela_app_dev").use { connection ->
            connection.createStatement().executeQuery("SELECT current_database()").use { rs ->
                rs.next()
                assertEquals("nela", rs.getString(1))
            }
        }
    }

    @Test
    fun `NELA's storage key cannot read or write ERIKA's bucket`() {
        infra.s3Client(TestInfrastructure.NELA_ACCESS_KEY, TestInfrastructure.NELA_SECRET_KEY).use { nela ->
            assertDenied { nela.putObject(put(TestInfrastructure.ERIKA_BUCKET, "x"), RequestBody.fromString("x")) }
            assertDenied { nela.getObject(get(TestInfrastructure.ERIKA_BUCKET, "x")) }
        }
    }

    @Test
    fun `ERIKA's storage key cannot read or write the nela bucket`() {
        infra.s3Client(TestInfrastructure.NELA_ACCESS_KEY, TestInfrastructure.NELA_SECRET_KEY).use { nela ->
            nela.putObject(put(TestInfrastructure.BUCKET, "isolation/probe"), RequestBody.fromString("nela"))
        }
        infra.s3Client(TestInfrastructure.ERIKA_ACCESS_KEY, TestInfrastructure.ERIKA_SECRET_KEY).use { erika ->
            assertDenied { erika.getObject(get(TestInfrastructure.BUCKET, "isolation/probe")) }
            assertDenied { erika.putObject(put(TestInfrastructure.BUCKET, "isolation/erika"), RequestBody.fromString("x")) }
        }
    }

    private fun assertDenied(call: () -> Unit) {
        val e = assertFailsWith<S3Exception> { call() }
        assertEquals(403, e.statusCode(), "expected AccessDenied, got ${e.awsErrorDetails()?.errorCode()}")
    }

    private fun put(
        bucket: String,
        key: String,
    ) = PutObjectRequest
        .builder()
        .bucket(bucket)
        .key(key)
        .build()

    private fun get(
        bucket: String,
        key: String,
    ) = GetObjectRequest
        .builder()
        .bucket(bucket)
        .key(key)
        .build()
}
