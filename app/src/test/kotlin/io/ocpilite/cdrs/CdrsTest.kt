package io.ocpilite.cdrs

import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.ocpilite.simulator.ocpiMapper
import io.ocpilite.support.Fixtures
import io.ocpilite.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.Executors

@MicronautTest
class CdrsTest : IntegrationTest() {

    private val cdrsUrl get() = "$baseUrl/ocpi/emsp/2.2.1/cdrs"

    private fun billed(p: Registered) =
        adminCall("GET", "/admin/billing/summary?country_code=${p.countryCode}&party_id=${p.partyId}").body!!["totals"]

    @Test
    fun `a new CDR is accepted with 201 and a Location header`() {
        val p = registeredPartner()
        val reply = http.call("POST", cdrsUrl, p.tokenC, Fixtures.cdr(p.countryCode, p.partyId, "C1", 10.0, 3.5))
        assertThat(reply.httpStatus).isEqualTo(201)
        assertThat(reply.header("Location")).endsWith("/cdrs/${p.countryCode}/${p.partyId}/C1")
        val fetched = http.get("$cdrsUrl/${p.countryCode}/${p.partyId}/C1", p.tokenC)
        assertThat(fetched.data!!["total_energy"].asDouble()).isEqualTo(10.0)
    }

    @Test
    fun `the same CDR twice is billed once`() {
        val p = registeredPartner()
        val cdr = Fixtures.cdr(p.countryCode, p.partyId, "C1", 10.0, 3.5)
        assertThat(http.call("POST", cdrsUrl, p.tokenC, cdr).httpStatus).isEqualTo(201)
        val again = http.call("POST", cdrsUrl, p.tokenC, cdr)
        assertThat(again.httpStatus).isEqualTo(200)
        assertThat(again.statusCode).describedAs("a duplicate is a success for the sender").isEqualTo(1000)

        assertThat(billed(p)[0]["cdr_count"].asInt()).isEqualTo(1)
        assertThat(billed(p)[0]["total_cost_excl_vat"].decimalValue()).isEqualByComparingTo("3.5")
    }

    @Test
    fun `a re-serialised retry (key order, 3_50 vs 3_5, fresh last_updated) is still a duplicate`() {
        val p = registeredPartner()
        val original = Fixtures.cdr(p.countryCode, p.partyId, "C1", 10.0, 3.5)
        http.call("POST", cdrsUrl, p.tokenC, original)

        val reordered = Fixtures.cdr(p.countryCode, p.partyId, "C1", 10.0, 3.5, lastUpdated = Instant.parse("2026-03-02T00:00:00Z"))
            .entries.reversed().associate { it.key to it.value }
        val json = ocpiMapper.writeValueAsString(reordered).replace("\"excl_vat\":3.5", "\"excl_vat\":3.50")
        val reply = http.call("POST", cdrsUrl, p.tokenC, json)
        assertThat(reply.httpStatus).isEqualTo(200)
        assertThat(billed(p)[0]["cdr_count"].asInt()).isEqualTo(1)
    }

    @Test
    fun `same id with different content is a 409 conflict, not a silent overwrite`() {
        val p = registeredPartner()
        http.call("POST", cdrsUrl, p.tokenC, Fixtures.cdr(p.countryCode, p.partyId, "C1", 10.0, 3.5))
        val reply = http.call("POST", cdrsUrl, p.tokenC, Fixtures.cdr(p.countryCode, p.partyId, "C1", 10.0, 9.99))
        assertThat(reply.httpStatus).isEqualTo(409)
        assertThat(billed(p)[0]["total_cost_excl_vat"].decimalValue()).isEqualByComparingTo("3.5")
    }

    @Test
    fun `20 concurrent copies of one CDR produce exactly one accepted`() {
        val p = registeredPartner()
        val cdr = Fixtures.cdr(p.countryCode, p.partyId, "RACE", 42.0, 12.6)
        val pool = Executors.newFixedThreadPool(20)
        val statuses = pool.invokeAll((1..20).map { Callable { http.call("POST", cdrsUrl, p.tokenC, cdr).httpStatus } }).map { it.get() }
        pool.shutdown()

        assertThat(statuses.count { it == 201 }).isEqualTo(1)
        assertThat(statuses.count { it == 200 }).isEqualTo(19)
        assertThat(billed(p)[0]["cdr_count"].asInt()).isEqualTo(1)
    }

    @Test
    fun `invalid CDRs are rejected with 2001`() {
        val p = registeredPartner()
        val reply = http.call("POST", cdrsUrl, p.tokenC, Fixtures.cdr(p.countryCode, p.partyId, "C1", 10.0, 3.5) - "total_cost")
        assertThat(reply.statusCode).isEqualTo(2001)
    }

    @Test
    fun `cannot post CDRs for a party you don't own`() {
        val owner = registeredPartner()
        val other = registeredPartner()
        val reply = http.call("POST", cdrsUrl, other.tokenC, Fixtures.cdr(owner.countryCode, owner.partyId, "C1", 1.0, 1.0))
        assertThat(reply.httpStatus).isEqualTo(403)
    }
}
