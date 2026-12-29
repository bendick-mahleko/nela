package de.nela.platform.jobs

import de.nela.platform.runtime.RuntimeInstance
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.annotation.Transactional

/**
 * Deletes finished jobs (NELA's own, security review Dec 2026). Job payloads hold names and email
 * addresses (invitations, reminders, closure mails), many without an account id, so `delete_account`
 * doesn't reach them. Succeeded jobs go after 7 days, failed ones after 30 (time to look into them).
 * The figure `jobs_past_retention` in `ops_metrics()` shows when the daily run stops.
 */
@Component
class JobRetention(
    private val jdbc: JdbcClient,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @Transactional
    fun purge(): Int {
        val deleted =
            jdbc
                .sql(
                    """
                    DELETE FROM job
                     WHERE (state = 'SUCCEEDED' AND finished_at < now() - interval '7 days')
                        OR (state = 'FAILED' AND finished_at < now() - interval '30 days')
                    """.trimIndent(),
                ).update()
        log.info("Purged {} finished jobs", deleted)
        return deleted
    }
}

@Component
@Profile(RuntimeInstance.PROFILE_WORKER)
internal class JobRetentionSchedule(
    private val retention: JobRetention,
) {
    @Scheduled(cron = "\${nela.jobs.retention-cron:0 15 3 * * *}", zone = "Europe/Berlin")
    fun daily() {
        retention.purge()
    }
}
