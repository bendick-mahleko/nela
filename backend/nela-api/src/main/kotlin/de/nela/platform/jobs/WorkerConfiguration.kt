package de.nela.platform.jobs

// Adapted from ERIKA de/erika/platform/jobs/WorkerConfiguration.kt (ADR 0002): keep behaviour in step when either side changes.

import de.nela.platform.runtime.RuntimeInstance
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

@Configuration(proxyBeanMethods = false)
@Profile(RuntimeInstance.PROFILE_WORKER)
@EnableScheduling
class WorkerConfiguration

/** Polls the job table; drains it while there is work, then waits `nela.jobs.poll-interval`. */
@Component
@Profile(RuntimeInstance.PROFILE_WORKER)
@ConditionalOnBooleanProperty(name = ["nela.jobs.polling-enabled"], matchIfMissing = true)
class JobPoller(
    private val worker: JobWorker,
) {
    @Scheduled(fixedDelayString = "\${nela.jobs.poll-interval:1s}")
    fun poll() {
        while (worker.runOnce() > 0) {
            // keep draining
        }
    }
}
