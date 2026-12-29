package de.nela.platform

import de.nela.platform.jobs.JobRetention
import de.nela.support.ApiIntegrationTest
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Finished jobs (payloads with names and addresses) are purged: succeeded after 7 days, failed after 30. */
class JobRetentionIT : ApiIntegrationTest() {
    @Autowired
    lateinit var retention: JobRetention

    @Test
    fun `old finished jobs are purged, recent ones and open ones stay, and the figure shows what is left`() {
        val oldSucceeded = job("SUCCEEDED", daysAgo = 8)
        val recentSucceeded = job("SUCCEEDED", daysAgo = 1)
        val recentFailed = job("FAILED", daysAgo = 8)
        val oldFailed = job("FAILED", daysAgo = 31)
        val queued = job("QUEUED", daysAgo = null)
        assertTrue(pastRetention() >= 2.0)

        retention.purge()

        assertEquals(setOf(recentSucceeded, recentFailed, queued), existing(oldSucceeded, recentSucceeded, recentFailed, oldFailed, queued))
        assertEquals(0.0, pastRetention())
        jdbc.sql("DELETE FROM job WHERE id IN (:ids)").param("ids", listOf(recentSucceeded, recentFailed, queued)).update()
    }

    private fun job(
        state: String,
        daysAgo: Int?,
    ): UUID {
        val id = UUID.randomUUID()
        jdbc
            .sql(
                """
                INSERT INTO job (id, type, payload, state, run_at, finished_at)
                VALUES (:id, 'test.retention', '{"to":"someone@example.org"}', :state,
                        now() + interval '1 day',
                        CASE WHEN :days::int IS NULL THEN NULL ELSE now() - make_interval(days => :days::int) END)
                """.trimIndent(),
            ).param("id", id)
            .param("state", state)
            .param("days", daysAgo)
            .update()
        return id
    }

    private fun existing(vararg ids: UUID): Set<UUID> =
        jdbc
            .sql("SELECT id FROM job WHERE id IN (:ids)")
            .param("ids", ids.toList())
            .query(UUID::class.java)
            .list()
            .filterNotNull()
            .toSet()

    private fun pastRetention(): Double =
        jdbc
            .sql("SELECT value FROM ops_metrics() WHERE metric = 'jobs_past_retention'")
            .query(Double::class.java)
            .single()
}
