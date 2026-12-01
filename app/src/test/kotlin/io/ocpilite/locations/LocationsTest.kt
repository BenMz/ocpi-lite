package io.ocpilite.locations

import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.ocpilite.config.OcpiConfig
import io.ocpilite.support.IntegrationTest
import jakarta.inject.Inject
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant

@MicronautTest
class LocationsTest : IntegrationTest() {

    @Inject lateinit var repo: LocationRepository
    @Inject lateinit var config: OcpiConfig

    private val t0 = Instant.parse("2026-01-01T10:00:00Z")

    private fun url(p: Registered, path: String) = "$baseUrl/ocpi/emsp/2.2.1/locations/${p.countryCode}/${p.partyId}/$path"

    private fun connector(id: String, ts: Instant = t0) = mapOf(
        "id" to id, "standard" to "IEC_62196_T2", "format" to "SOCKET", "power_type" to "AC_3_PHASE",
        "max_voltage" to 400, "max_amperage" to 32, "max_electric_power" to 22000, "last_updated" to ts.toString(),
    )

    private fun evse(uid: String, status: String = "AVAILABLE", ts: Instant = t0) = mapOf(
        "uid" to uid, "evse_id" to "NL*SIM*E$uid", "status" to status,
        "connectors" to listOf(connector("1", ts)), "last_updated" to ts.toString(),
    )

    private fun location(p: Registered, id: String, ts: Instant = t0, name: String = "Station $id", evses: List<Any> = listOf(evse("1"), evse("2"))) = mapOf(
        "country_code" to p.countryCode, "party_id" to p.partyId, "id" to id, "publish" to true, "name" to name,
        "address" to "Main St 1", "city" to "Amsterdam", "postal_code" to "1011", "country" to "NLD",
        "coordinates" to mapOf("latitude" to "52.370216", "longitude" to "4.895168"), "time_zone" to "Europe/Amsterdam",
        "evses" to evses, "last_updated" to ts.toString(),
    )

    @Test
    fun `PUT a location tree and read it back`() {
        val p = registeredPartner()
        val put = http.call("PUT", url(p, "LOC1"), p.tokenC, location(p, "LOC1"))
        assertThat(put.statusCode).isEqualTo(1000)

        val got = http.get(url(p, "LOC1"), p.tokenC).data!!
        assertThat(got["name"].asText()).isEqualTo("Station LOC1")
        assertThat(got["evses"].map { it["uid"].asText() }).containsExactly("1", "2")
        assertThat(got["evses"][0]["connectors"][0]["max_electric_power"].asInt()).isEqualTo(22000)
    }

    @Test
    fun `an older PUT arriving late is ignored`() {
        val p = registeredPartner()
        http.call("PUT", url(p, "LOC1"), p.tokenC, location(p, "LOC1", ts = t0.plusSeconds(60), name = "new"))
        val late = http.call("PUT", url(p, "LOC1"), p.tokenC, location(p, "LOC1", ts = t0, name = "old"))

        assertThat(late.statusCode).isEqualTo(1000)
        assertThat(late.body!!["status_message"].asText()).contains("Ignored")
        assertThat(http.get(url(p, "LOC1"), p.tokenC).data!!["name"].asText()).isEqualTo("new")
    }

    @Test
    fun `PATCH an EVSE status bumps the location's last_updated`() {
        val p = registeredPartner()
        http.call("PUT", url(p, "LOC1"), p.tokenC, location(p, "LOC1"))
        val later = t0.plusSeconds(300).toString()
        val patch = http.call("PATCH", url(p, "LOC1/2"), p.tokenC, mapOf("status" to "CHARGING", "last_updated" to later))
        assertThat(patch.statusCode).isEqualTo(1000)

        val got = http.get(url(p, "LOC1"), p.tokenC).data!!
        assertThat(got["evses"][1]["status"].asText()).isEqualTo("CHARGING")
        assertThat(got["last_updated"].asText()).isEqualTo(later)
    }

    @Test
    fun `a stale PATCH does not overwrite newer state`() {
        val p = registeredPartner()
        val newer = t0.plusSeconds(100)
        http.call("PUT", url(p, "LOC1"), p.tokenC, location(p, "LOC1", ts = newer, evses = listOf(evse("1", ts = newer))))
        http.call("PATCH", url(p, "LOC1/1"), p.tokenC, mapOf("status" to "OUTOFORDER", "last_updated" to t0.toString()))
        assertThat(http.get(url(p, "LOC1/1"), p.tokenC).data!!["status"].asText()).isEqualTo("AVAILABLE")
    }

    @Test
    fun `PATCH before PUT is rejected with 2003 so the sender re-sends the full object`() {
        val p = registeredPartner()
        val reply = http.call("PATCH", url(p, "NOPE"), p.tokenC, mapOf("name" to "x", "last_updated" to t0.toString()))
        assertThat(reply.httpStatus).isEqualTo(404)
        assertThat(reply.statusCode).isEqualTo(2003)
    }

    @Test
    fun `PATCH without last_updated is invalid`() {
        val p = registeredPartner()
        http.call("PUT", url(p, "LOC1"), p.tokenC, location(p, "LOC1"))
        val reply = http.call("PATCH", url(p, "LOC1"), p.tokenC, mapOf("name" to "x"))
        assertThat(reply.statusCode).isEqualTo(2001)
    }

    @Test
    fun `a partner cannot write another party's locations`() {
        val owner = registeredPartner()
        val intruder = registeredPartner()
        val reply = http.call("PUT", url(owner, "LOC1"), intruder.tokenC, location(owner, "LOC1"))
        assertThat(reply.httpStatus).isEqualTo(403)
    }

    @Test
    fun `body ids must match the URL`() {
        val p = registeredPartner()
        val reply = http.call("PUT", url(p, "LOC1"), p.tokenC, location(p, "OTHER"))
        assertThat(reply.statusCode).isEqualTo(2001)
    }

    @Test
    fun `a newer PUT with fewer EVSEs removes the missing ones`() {
        val p = registeredPartner()
        http.call("PUT", url(p, "LOC1"), p.tokenC, location(p, "LOC1"))
        http.call("PUT", url(p, "LOC1"), p.tokenC, location(p, "LOC1", ts = t0.plusSeconds(1), evses = listOf(evse("2", ts = t0.plusSeconds(1)))))
        assertThat(http.get(url(p, "LOC1"), p.tokenC).data!!["evses"].map { it["uid"].asText() }).containsExactly("2")
    }

    @Test
    fun `sender GET paginates with Link headers until the last page`() {
        // Our own locations live in a unique time window so this test is isolated from others.
        val windowStart = Instant.parse("2001-01-01T00:00:00Z")
        repeat(25) { i ->
            repo.putLocation(ownLocation("PAGE-$i", windowStart.plusSeconds(i.toLong())))
        }
        repo.putLocation(ownLocation("HIDDEN", windowStart.plusSeconds(5), publish = false))

        val p = registeredPartner()
        var next: String? = "$baseUrl/ocpi/cpo/2.2.1/locations?date_from=2001-01-01T00:00:00Z&date_to=2001-01-02T00:00:00Z&limit=10"
        val pageSizes = mutableListOf<Int>()
        val ids = mutableListOf<String>()
        while (next != null) {
            val reply = http.get(next, p.tokenC)
            assertThat(reply.header("X-Total-Count")).isEqualTo("25")
            assertThat(reply.header("X-Limit")).isEqualTo("10")
            pageSizes += reply.data!!.size()
            ids += reply.data!!.map { it["id"].asText() }
            next = reply.header("Link")?.let { Regex("<([^>]+)>; rel=\"next\"").find(it)!!.groupValues[1] }
                ?.replace(config.baseUrl, baseUrl)
        }
        assertThat(pageSizes).containsExactly(10, 10, 5)
        assertThat(ids).doesNotContain("HIDDEN").hasSize(25).doesNotHaveDuplicates()
    }

    @Test
    fun `server caps the page size and reports it in X-Limit`() {
        val p = registeredPartner()
        val reply = http.get("$baseUrl/ocpi/cpo/2.2.1/locations?limit=100000", p.tokenC)
        assertThat(reply.header("X-Limit")).isEqualTo(config.maxPageSize.toString())
    }

    private fun ownLocation(id: String, ts: Instant, publish: Boolean = true) = Location(
        countryCode = config.countryCode, partyId = config.partyId, id = id, publish = publish, name = id,
        address = "Vesterbrogade 1", city = "Copenhagen", country = "DNK",
        coordinates = GeoLocation("55.6761", "12.5683"), timeZone = "Europe/Copenhagen",
        evses = listOf(Evse(uid = "1", status = "AVAILABLE", lastUpdated = ts,
            connectors = listOf(Connector("1", "IEC_62196_T2_COMBO", "CABLE", "DC", 920, 400, 350000, ts)))),
        lastUpdated = ts,
    )
}
