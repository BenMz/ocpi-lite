package io.ocpilite.sessions

import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.ocpilite.support.Fixtures
import io.ocpilite.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@MicronautTest
class SessionsTest : IntegrationTest() {

    private val t0 = Instant.parse("2026-03-01T12:00:00Z")
    private fun url(p: Registered, id: String) = "$baseUrl/ocpi/emsp/2.2.1/sessions/${p.countryCode}/${p.partyId}/$id"

    @Test
    fun `PATCH before PUT is buffered and survives the PUT`() {
        val p = registeredPartner()
        val patch = http.call("PATCH", url(p, "S1"), p.tokenC, mapOf("kwh" to 12.5, "last_updated" to t0.plusSeconds(60).toString()))
        assertThat(patch.statusCode).isEqualTo(1000)
        assertThat(patch.body!!["status_message"].asText()).contains("waiting")
        assertThat(http.get(url(p, "S1"), p.tokenC).httpStatus).describedAs("no full object yet").isEqualTo(404)

        http.call("PUT", url(p, "S1"), p.tokenC, Fixtures.session(p.countryCode, p.partyId, "S1", t0, kwh = 0))

        val session = http.get(url(p, "S1"), p.tokenC).data!!
        assertThat(session["kwh"].asDouble()).isEqualTo(12.5)
        assertThat(session["last_updated"].asText()).isEqualTo(t0.plusSeconds(60).toString())
    }

    @Test
    fun `out-of-order PATCHes never move a session backwards`() {
        val p = registeredPartner()
        http.call("PUT", url(p, "S1"), p.tokenC, Fixtures.session(p.countryCode, p.partyId, "S1", t0))
        http.call("PATCH", url(p, "S1"), p.tokenC, mapOf("kwh" to 30, "status" to "COMPLETED", "last_updated" to t0.plusSeconds(300).toString()))
        http.call("PATCH", url(p, "S1"), p.tokenC, mapOf("kwh" to 10, "status" to "ACTIVE", "last_updated" to t0.plusSeconds(100).toString()))

        val session = http.get(url(p, "S1"), p.tokenC).data!!
        assertThat(session["kwh"].asInt()).isEqualTo(30)
        assertThat(session["status"].asText()).isEqualTo("COMPLETED")
    }

    @Test
    fun `concurrent PATCHes to one session serialise on the row lock`() {
        val p = registeredPartner()
        http.call("PUT", url(p, "S1"), p.tokenC, Fixtures.session(p.countryCode, p.partyId, "S1", t0))
        val pool = Executors.newFixedThreadPool(16)
        (1..64).shuffled().forEach { i ->
            pool.submit { http.call("PATCH", url(p, "S1"), p.tokenC, mapOf("kwh" to i, "last_updated" to t0.plusSeconds(i.toLong()).toString())) }
        }
        pool.shutdown()
        pool.awaitTermination(60, TimeUnit.SECONDS)
        assertThat(http.get(url(p, "S1"), p.tokenC).data!!["kwh"].asInt()).isEqualTo(64)
    }

    @Test
    fun `PUT missing required fields is rejected`() {
        val p = registeredPartner()
        val reply = http.call("PUT", url(p, "S1"), p.tokenC, Fixtures.session(p.countryCode, p.partyId, "S1", t0) - "kwh")
        assertThat(reply.statusCode).isEqualTo(2001)
        assertThat(reply.body!!["status_message"].asText()).contains("kwh")
    }

    @Test
    fun `PATCH cannot change the session id`() {
        val p = registeredPartner()
        val reply = http.call("PATCH", url(p, "S1"), p.tokenC, mapOf("id" to "OTHER", "last_updated" to t0.toString()))
        assertThat(reply.statusCode).isEqualTo(2001)
    }

    @Test
    fun `another party's sessions are off limits`() {
        val owner = registeredPartner()
        val other = registeredPartner()
        val reply = http.call("PUT", url(owner, "S1"), other.tokenC, Fixtures.session(owner.countryCode, owner.partyId, "S1", t0))
        assertThat(reply.httpStatus).isEqualTo(403)
    }
}
