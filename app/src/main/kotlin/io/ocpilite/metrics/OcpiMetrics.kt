package io.ocpilite.metrics

import io.micrometer.core.instrument.MeterRegistry
import io.ocpilite.cdrs.CdrOutcome
import io.ocpilite.sessions.SessionOutcome
import jakarta.inject.Singleton

/**
 * Business metrics. HTTP latency (p95 etc.) comes for free from Micronaut's
 * `http.server.requests` timer; these counters say what the requests MEANT.
 */
@Singleton
class OcpiMetrics(private val registry: MeterRegistry) {

    fun session(method: String, outcome: SessionOutcome) {
        registry.counter("ocpi.sessions.messages", "method", method, "outcome", outcome.name.lowercase()).increment()
        if (outcome == SessionOutcome.CREATED) registry.counter("ocpi.sessions.started").increment()
    }

    fun cdr(outcome: CdrOutcome) {
        registry.counter("ocpi.cdrs", "outcome", outcome.name.lowercase()).increment()
    }
}
