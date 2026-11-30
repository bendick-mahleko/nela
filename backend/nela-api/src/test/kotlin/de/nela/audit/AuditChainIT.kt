package de.nela.audit

import de.nela.support.ApiIntegrationTest
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessException
import tools.jackson.databind.json.JsonMapper
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** Software Design §8: the audit log is append-only and hash-chained per account. */
class AuditChainIT : ApiIntegrationTest() {
    private val json = JsonMapper.builder().build()

    @Test
    fun `every entry's hash covers the previous one and its own fields`() {
        val owner = accounts.owner("chain")
        owner.client.create(
            "/api/v1/properties",
            mapOf(
                "street" to "Weg 3",
                "postalCode" to "01067",
                "city" to "Dresden",
                "totalLivingArea" to "90",
            ),
        )
        val accountId =
            UUID.fromString(
                owner.client
                    .get("/api/v1/auth/session")
                    .tree
                    .path("account")
                    .path("id")
                    .asString(),
            )

        val rows =
            inAccount(accountId) {
                jdbc
                    .sql(
                        "SELECT seq, at, actor, action, payload::text AS payload, prev_hash, hash FROM audit_log WHERE account_id = :a ORDER BY seq",
                    ).param("a", accountId)
                    .query { rs, _ ->
                        @Suppress("UNCHECKED_CAST")
                        val details = json.readValue(rs.getString("payload"), Map::class.java) as Map<String, String>
                        Triple(
                            AuditEntry(
                                accountId,
                                rs.getLong("seq"),
                                rs.getObject("at", OffsetDateTime::class.java).toInstant(),
                                rs.getObject("actor", UUID::class.java),
                                rs.getString("action"),
                                details,
                            ),
                            rs.getBytes("prev_hash"),
                            rs.getBytes("hash"),
                        )
                    }.list()
            }
        assertTrue(rows.size >= 4, "found ${rows.size} entries")
        var previous = AuditEntry.GENESIS
        rows.forEachIndexed { i, (entry, prev, hash) ->
            assertEquals(i + 1L, entry.seq, "no gaps")
            assertContentEquals(previous, prev, "entry ${entry.seq} points to its predecessor")
            assertContentEquals(entry.hash(prev), hash, "entry ${entry.seq} hash")
            previous = hash
        }
    }

    @Test
    fun `the app role can't change or delete audit entries`() {
        val owner = accounts.owner("append")
        val accountId =
            UUID.fromString(
                owner.client
                    .get("/api/v1/auth/session")
                    .tree
                    .path("account")
                    .path("id")
                    .asString(),
            )
        assertFailsWith<DataAccessException> { inAccount(accountId) { jdbc.sql("UPDATE audit_log SET action = 'x'").update() } }
        assertFailsWith<DataAccessException> { inAccount(accountId) { jdbc.sql("DELETE FROM audit_log").update() } }
    }

    private fun <T> inAccount(
        accountId: UUID,
        block: () -> T,
    ): T =
        tx.execute {
            jdbc
                .sql("SELECT set_config('app.account_id', :a, true)")
                .param("a", accountId.toString())
                .query(String::class.java)
                .single()
            block()
        }!!
}
