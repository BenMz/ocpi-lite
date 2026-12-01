package io.ocpilite.simulator

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.random.Random

data class SimulationConfig(
    val platformUrl: String = "http://localhost:8080",
    val adminToken: String = "dev-admin-token",
    val sessions: Int = 200,
    val seed: Long = 42,
    val countryCode: String = "NL",
    /** null = random, so repeated demo runs don't collide on an already-registered party. */
    val partyId: String? = null,
    val partnerPort: Int = 0,
    /** How the platform reaches our fake /versions endpoint (e.g. http://simulator:9090 in Docker). */
    val partnerPublicUrl: String? = null,
    val chaos: ChaosConfig = ChaosConfig(),
)

data class SimulationReport(val party: Party, val messages: Int, val stats: SendStats, val expected: Expected, val verification: Verification) {
    fun summary(): String = buildString {
        appendLine("=== ocpi-lite partner simulator ===")
        appendLine("party            ${party.countryCode}/${party.partyId}")
        appendLine("unique messages  $messages (${expected.sessions.size} sessions, ${expected.cdrCount} CDRs)")
        appendLine("delivery         $stats")
        appendLine("expected bill    ${expected.costByCurrency.toSortedMap()}  energy=${expected.totalEnergy} kWh  cdrs=${expected.cdrCount}")
        appendLine("platform bill    ${verification.billed.toSortedMap()}  energy=${verification.billedEnergy} kWh  cdrs=${verification.billedCount}")
        if (verification.passed) {
            appendLine("RESULT           PASS: totals match exactly despite duplicates, retries and reordering")
        } else {
            appendLine("RESULT           FAIL")
            verification.problems.take(20).forEach { appendLine("  - $it") }
        }
    }
}

/** End to end: onboard → handshake → generate → chaotic delivery → verify. */
class Simulation(private val config: SimulationConfig) {
    private val http = OcpiHttp()

    fun run(): SimulationReport {
        val party = Party(config.countryCode, config.partyId ?: randomPartyId())
        val tokenA = onboard()
        PartnerPlatform(config.partnerPort, config.partnerPublicUrl).use { partner ->
            val tokenC = Handshake(http).register("${config.platformUrl}/ocpi/versions", tokenA, partner, party)
            val (messages, expected) = Scenario(party, config.sessions, config.seed).build()
            val stats = ChaosSender(http, "${config.platformUrl}/ocpi/emsp/2.2.1", tokenC, config.chaos, config.seed).deliver(messages)
            val verification = Verifier(http, config.platformUrl, config.adminToken, tokenC, party).verify(expected)
            return SimulationReport(party, messages.size, stats, expected, verification)
        }
    }

    private fun onboard(): String {
        val request = HttpRequest.newBuilder(URI.create("${config.platformUrl}/admin/partners"))
            .header("X-Admin-Token", config.adminToken)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString("""{"name":"simulator"}""")).build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() == 201) { "Onboarding failed: HTTP ${response.statusCode()} ${response.body()}" }
        return ocpiMapper.readTree(response.body())["token_a"].asText()
    }

    private fun randomPartyId(): String {
        val alphabet = ('A'..'Z') + ('0'..'9')
        return "S" + (1..2).map { alphabet[Random.nextInt(alphabet.size)] }.joinToString("")
    }
}
