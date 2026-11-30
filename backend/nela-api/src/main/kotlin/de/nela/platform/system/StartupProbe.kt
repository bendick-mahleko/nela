package de.nela.platform.system

// Adapted from ERIKA de/erika/platform/system/StartupProbe.kt (ADR 0002): keep behaviour in step when either side changes.

import de.nela.platform.jobs.JobContext
import de.nela.platform.jobs.JobHandler
import de.nela.platform.jobs.JobQueue
import de.nela.platform.runtime.RuntimeInstance
import de.nela.platform.storage.ObjectKeys
import de.nela.platform.storage.ObjectStorage
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.context.event.ApplicationReadyEvent
import org.springframework.context.annotation.Profile
import org.springframework.context.event.EventListener
import org.springframework.stereotype.Component
import tools.jackson.databind.json.JsonMapper
import java.time.Instant

/**
 * End-to-end probe of the walking skeleton (build plan Stage 1 exit gate): every API start
 * queues one job in the `nela` database; the worker runs it, writes a probe object into the
 * `nela` bucket and records a heartbeat. "Startup probe … processed" in the worker log after a
 * deploy proves nela-api → database → nela-worker → bucket works.
 */
data class StartupProbe(
    val apiInstance: String,
    val version: String,
    val startedAt: Instant,
)

@Component
@Profile(RuntimeInstance.PROFILE_API)
class StartupProbeEnqueuer(
    private val jobs: JobQueue,
    private val instance: RuntimeInstance,
    @param:Value("\${nela.version}") private val version: String,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    @EventListener(ApplicationReadyEvent::class)
    fun enqueue() {
        val id = jobs.enqueue(StartupProbeJobHandler.TYPE, StartupProbe(instance.id, version, Instant.now()), maxAttempts = 3)
        log.info("Queued startup probe job {}", id)
    }
}

@Component
class StartupProbeJobHandler(
    private val heartbeats: HeartbeatRepository,
    private val storage: ObjectStorage,
    private val instance: RuntimeInstance,
    private val json: JsonMapper,
) : JobHandler<StartupProbe> {
    private val log = LoggerFactory.getLogger(javaClass)

    override val type = TYPE
    override val payloadType = StartupProbe::class.java

    override fun handle(
        payload: StartupProbe,
        context: JobContext,
    ) {
        // Idempotent: the same job always writes the same key with the same content.
        storage.put(
            ObjectKeys.system("probe/${context.jobId}.json"),
            json.writeValueAsBytes(mapOf("apiInstance" to payload.apiInstance, "version" to payload.version, "worker" to instance.id)),
            "application/json",
        )
        heartbeats.beat(HeartbeatRepository.WORKER, instance.id)
        log.info(
            "Startup probe from API instance {} (version {}, started {}) processed by {}",
            payload.apiInstance,
            payload.version,
            payload.startedAt,
            instance.id,
        )
    }

    companion object {
        const val TYPE = "system.startup-probe"
    }
}
