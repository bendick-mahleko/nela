package de.nela.platform.system

import de.nela.platform.runtime.RuntimeInstance
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.MultiGauge
import io.micrometer.core.instrument.Tags
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.Profile
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.scheduling.annotation.EnableScheduling
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

/** The API refreshes the operational figures on a schedule (the worker has its own scheduling). */
@Configuration(proxyBeanMethods = false)
@Profile(RuntimeInstance.PROFILE_API)
@EnableScheduling
class ApiScheduling

/**
 * NF-07: figures for NELA's alerts on ERIKA's monitoring stack, read from `ops_metrics()` (counts
 * only, no account data) and exposed on the API's actuator as `nela_*` gauges: failed and retrying
 * jobs by type (PDFs, mails, receipts, reminders), the age of the oldest waiting job, the PDF render
 * time, mail bounces, reminders that should have gone out, and Stripe events not yet applied.
 */
@Component
@Profile(RuntimeInstance.PROFILE_API)
class OpsMetrics(
    private val jdbc: JdbcClient,
    registry: MeterRegistry,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val gauges =
        METRICS.associateWith { name ->
            MultiGauge.builder("nela.$name").description("NELA operational figure $name").register(registry)
        }

    @Scheduled(fixedDelayString = "\${nela.ops.metrics-interval:60s}", initialDelayString = "\${nela.ops.metrics-initial-delay:5s}")
    fun refresh() {
        try {
            val rows =
                jdbc
                    .sql("SELECT metric, label, value FROM ops_metrics()")
                    .query { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getDouble(3)) }
                    .list()
            gauges.forEach { (name, gauge) ->
                val mine = rows.filter { it.first == name }
                val values = if (mine.isEmpty() && name !in LABELLED) listOf(Triple(name, "", 0.0)) else mine
                gauge.register(
                    values.map { (_, label, value) ->
                        MultiGauge.Row.of(if (name in LABELLED) Tags.of("type", label) else Tags.empty(), value)
                    },
                    true,
                )
            }
        } catch (
            @Suppress("TooGenericExceptionCaught") e: RuntimeException,
        ) {
            log.warn("Operational figures not available: {}", e.javaClass.simpleName)
        }
    }

    companion object {
        val METRICS =
            listOf(
                "jobs_failed_24h",
                "jobs_retrying",
                "job_queue_oldest_seconds",
                "pdf_render_p95_seconds",
                "mail_bounces_24h",
                "deadline_reminders_overdue",
                "stripe_events_pending",
                "first_statement_median_minutes",
                "beta_comparisons_open",
                "reproducibility_differences",
                "reproducibility_last_run_age_seconds",
                "reproducibility_checked",
                "paying_accounts",
                "statements_delivered_365d",
                "statements_disputed_365d",
                "support_requests_30d",
                "jobs_past_retention",
            )
        private val LABELLED = setOf("jobs_failed_24h", "jobs_retrying")
    }
}
