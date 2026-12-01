package io.ocpilite.simulator

data class Party(val countryCode: String, val partyId: String, val name: String = "Simulated CPO")

/** Runs the partner side of the OCPI credentials handshake and returns token C. */
class Handshake(private val http: OcpiHttp = OcpiHttp()) {

    fun register(platformVersionsUrl: String, tokenA: String, partner: PartnerPlatform, party: Party): String {
        // 1. Discover the platform's 2.2.1 credentials endpoint using token A.
        val versions = http.get(platformVersionsUrl, tokenA).expectOk("GET versions").data!!
        val v221 = versions.first { it["version"].asText() == "2.2.1" }["url"].asText()
        val endpoints = http.get(v221, tokenA).expectOk("GET version details").data!!["endpoints"]
        val credentialsUrl = endpoints.first { it["identifier"].asText() == "credentials" }["url"].asText()

        // 2. Send our token B + versions URL. The platform will call us back with B before answering.
        val reply = http.call(
            "POST", credentialsUrl, tokenA,
            mapOf(
                "token" to partner.tokenB,
                "url" to partner.versionsUrl,
                "roles" to listOf(
                    mapOf(
                        "role" to "CPO",
                        "party_id" to party.partyId,
                        "country_code" to party.countryCode,
                        "business_details" to mapOf("name" to party.name),
                    ),
                ),
            ),
        ).expectOk("POST credentials")
        return reply.data!!["token"].asText()
    }
}

fun OcpiReply.expectOk(what: String): OcpiReply {
    check(httpStatus in 200..299 && statusCode == 1000) { "$what failed: HTTP $httpStatus $body" }
    return this
}
