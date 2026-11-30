package de.nela

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.ConfigurationPropertiesScan
import org.springframework.boot.runApplication

/**
 * NELA back end. One artefact, two runtime roles selected by Spring profile:
 * `api` (container nela-api: REST API, runs database migrations) and `worker` (container
 * nela-worker: background jobs such as PDFs and mail). See docs/adr/0001-modular-monolith.md.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
class NelaApplication

fun main(args: Array<String>) {
    runApplication<NelaApplication>(*args)
}
