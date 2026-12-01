package io.ocpilite.credentials

import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.ocpilite.simulator.Handshake
import io.ocpilite.simulator.PartnerPlatform
import io.ocpilite.simulator.Party
import io.ocpilite.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

@MicronautTest
class CredentialsHandshakeTest : IntegrationTest() {

    private val versionsUrl get() = "$baseUrl/ocpi/versions"
    private val credentialsUrl get() = "$baseUrl/ocpi/2.2.1/credentials"

    @Test
    fun `requests without a valid token are rejected with 401`() {
        assertThat(http.get(versionsUrl, null).httpStatus).isEqualTo(401)
        val reply = http.get(versionsUrl, "not-a-real-token")
        assertThat(reply.httpStatus).isEqualTo(401)
        assertThat(reply.statusCode).isEqualTo(2000)
    }

    @Test
    fun `token A can read versions but cannot reach business modules`() {
        val tokenA = onboardPartner()
        val versions = http.get(versionsUrl, tokenA)
        assertThat(versions.httpStatus).isEqualTo(200)
        assertThat(versions.data!![0]["version"].asText()).isEqualTo("2.2.1")
        assertThat(http.get("$baseUrl/ocpi/cpo/2.2.1/locations", tokenA).httpStatus).isEqualTo(401)
    }

    @Test
    fun `full handshake swaps tokens and burns token A`() {
        val tokenA = onboardPartner()
        PartnerPlatform().use { partner ->
            val tokenC = Handshake(http).register(versionsUrl, tokenA, partner, Party("NL", uniquePartyId()))

            assertThat(tokenC).isNotEqualTo(tokenA)
            assertThat(partner.versionCalls).describedAs("we must call the partner back with token B").isGreaterThanOrEqualTo(2)
            assertThat(http.get(versionsUrl, tokenC).httpStatus).isEqualTo(200)
            assertThat(http.get(versionsUrl, tokenA).httpStatus).describedAs("token A is single-use").isEqualTo(401)

            val current = http.get(credentialsUrl, tokenC)
            assertThat(current.data!!["token"].asText()).isEqualTo(tokenC)
            assertThat(current.data!!["url"].asText()).isEqualTo(versionsUrl)
        }
    }

    @Test
    fun `POST with token C is refused with 405 - use PUT instead`() {
        PartnerPlatform().use { partner ->
            val tokenC = Handshake(http).register(versionsUrl, onboardPartner(), partner, Party("NL", uniquePartyId()))
            val reply = http.call("POST", credentialsUrl, tokenC, credentialsBody(partner, uniquePartyId()))
            assertThat(reply.httpStatus).isEqualTo(405)
        }
    }

    @Test
    fun `PUT rotates token C and DELETE unregisters`() {
        PartnerPlatform().use { partner ->
            val party = uniquePartyId()
            val tokenC = Handshake(http).register(versionsUrl, onboardPartner(), partner, Party("NL", party))

            val rotated = http.call("PUT", credentialsUrl, tokenC, credentialsBody(partner, party)).data!!["token"].asText()
            assertThat(rotated).isNotEqualTo(tokenC)
            assertThat(http.get(versionsUrl, tokenC).httpStatus).isEqualTo(401)
            assertThat(http.get(versionsUrl, rotated).httpStatus).isEqualTo(200)

            assertThat(http.call("DELETE", credentialsUrl, rotated).httpStatus).isEqualTo(200)
            assertThat(http.get(versionsUrl, rotated).httpStatus).isEqualTo(401)
        }
    }

    @Test
    fun `registration fails with 3001 when the partner's versions URL is unusable`() {
        val tokenA = onboardPartner()
        val body = mapOf(
            "token" to "whatever",
            "url" to "http://localhost:1/ocpi/versions",
            "roles" to listOf(role(uniquePartyId())),
        )
        val reply = http.call("POST", credentialsUrl, tokenA, body)
        assertThat(reply.statusCode).isEqualTo(3001)
        assertThat(http.get(versionsUrl, tokenA).httpStatus).describedAs("token A survives a failed attempt").isEqualTo(200)
    }

    @Test
    fun `a party already owned by another platform cannot be claimed`() {
        val party = uniquePartyId()
        PartnerPlatform().use { p1 ->
            PartnerPlatform().use { p2 ->
                Handshake(http).register(versionsUrl, onboardPartner(), p1, Party("NL", party))
                val reply = http.call("POST", credentialsUrl, onboardPartner(), credentialsBody(p2, party))
                assertThat(reply.statusCode).isEqualTo(2001)
            }
        }
    }

    @Test
    fun `raw (non-base64) tokens from OCPI 2_1_1 clients are accepted too`() {
        val tokenA = onboardPartner()
        assertThat(http.call("GET", versionsUrl, tokenA, rawToken = true).httpStatus).isEqualTo(200)
    }

    @Test
    fun `X-Request-ID is echoed back`() {
        val reply = http.get(versionsUrl, onboardPartner())
        assertThat(reply.header("X-Request-ID")).isNotBlank()
        assertThat(reply.header("X-Correlation-ID")).isNotBlank()
    }

    private fun role(partyId: String) = mapOf(
        "role" to "CPO", "party_id" to partyId, "country_code" to "NL", "business_details" to mapOf("name" to "x"),
    )

    private fun credentialsBody(partner: PartnerPlatform, partyId: String) =
        mapOf("token" to partner.tokenB, "url" to partner.versionsUrl, "roles" to listOf(role(partyId)))
}
