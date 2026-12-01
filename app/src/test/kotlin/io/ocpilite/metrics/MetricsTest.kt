package io.ocpilite.metrics

import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.ocpilite.support.Fixtures
import io.ocpilite.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant

@MicronautTest
class MetricsTest : IntegrationTest() {

    private fun scrape(): String = HttpClient.newHttpClient()
        .send(HttpRequest.newBuilder(URI.create("$baseUrl/prometheus")).build(), HttpResponse.BodyHandlers.ofString())
        .body()

    private fun value(text: String, series: String): Double =
        text.lines().firstOrNull { it.startsWith(series) }?.substringAfterLast(' ')?.toDouble() ?: 0.0

    @Test
    fun `business counters and the latency histogram are exported for Prometheus`() {
        val p = registeredPartner()
        val before = scrape()
        val cdr = Fixtures.cdr(p.countryCode, p.partyId, "M1", 5.0, 2.0)
        http.call("POST", "$baseUrl/ocpi/emsp/2.2.1/cdrs", p.tokenC, cdr)
        http.call("POST", "$baseUrl/ocpi/emsp/2.2.1/cdrs", p.tokenC, cdr)
        http.call("PUT", "$baseUrl/ocpi/emsp/2.2.1/sessions/${p.countryCode}/${p.partyId}/M1", p.tokenC,
            Fixtures.session(p.countryCode, p.partyId, "M1", Instant.parse("2026-03-01T12:00:00Z")))
        val after = scrape()

        val accepted = "ocpi_cdrs_total{outcome=\"accepted\"}"
        val duplicate = "ocpi_cdrs_total{outcome=\"duplicate\"}"
        assertThat(value(after, accepted) - value(before, accepted)).isEqualTo(1.0)
        assertThat(value(after, duplicate) - value(before, duplicate)).isEqualTo(1.0)
        assertThat(value(after, "ocpi_sessions_started_total") - value(before, "ocpi_sessions_started_total")).isEqualTo(1.0)
        // Histogram buckets are what make a cross-pod p95 possible in PromQL.
        assertThat(after).contains("http_server_requests_seconds_bucket")
        assertThat(after).contains("uri=\"/ocpi/emsp/2.2.1/cdrs\"")
    }
}
