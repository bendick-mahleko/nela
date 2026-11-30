package de.nela.platform.jobs

// Adapted from ERIKA de/erika/platform/jobs/JobQueue.kt (ADR 0002): keep behaviour in step when either side changes.

import org.springframework.beans.factory.ObjectProvider
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.sql.Types
import java.time.Duration
import java.util.UUID

/**
 * Writes jobs into the PostgreSQL `job` table (ADR 0001; same design as ERIKA ADR 0010).
 *
 * `enqueue` joins the caller's transaction when one is active, so a job is
 * queued if and only if the caller's own writes commit (e.g. "finalise a statement
 * version and queue its PDF jobs in the same transaction", Software Design Flow D).
 */
@Component
class JobQueue(
    private val jdbc: JdbcClient,
    private val jsonMapper: JsonMapper,
    private val properties: JobProperties,
    handlers: ObjectProvider<JobHandler<*>>,
) {
    // Looked up lazily: handlers may themselves queue jobs (e.g. a finalised statement queues its mail job),
    // so resolving them while this bean is created would be a dependency cycle.
    private val knownTypes: Set<String> by lazy {
        handlers
            .orderedStream()
            .map { it.type }
            .toList()
            .toSet()
    }

    fun enqueue(
        type: String,
        payload: Any,
        accountId: UUID? = null,
        delay: Duration = Duration.ZERO,
        maxAttempts: Int = properties.defaultMaxAttempts,
    ): UUID {
        require(type in knownTypes) { "No JobHandler registered for job type '$type'" }
        require(maxAttempts >= 1) { "maxAttempts must be at least 1" }
        val id = UUID.randomUUID()
        jdbc
            .sql(
                """
                INSERT INTO job (id, type, payload, account_id, run_at, max_attempts)
                VALUES (:id, :type, CAST(:payload AS jsonb), :accountId,
                        now() + make_interval(secs => :delaySeconds), :maxAttempts)
                """.trimIndent(),
            ).param("id", id)
            .param("type", type)
            .param("payload", jsonMapper.writeValueAsString(payload))
            .param("accountId", accountId, Types.OTHER)
            .param("delaySeconds", delay.toMillis() / 1000.0)
            .param("maxAttempts", maxAttempts)
            .update()
        return id
    }
}
