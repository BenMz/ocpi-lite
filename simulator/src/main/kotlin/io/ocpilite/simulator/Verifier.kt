package io.ocpilite.simulator

import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

data class Verification(val passed: Boolean, val problems: List<String>, val billed: Map<String, BigDecimal>, val billedCount: Long, val billedEnergy: BigDecimal)

/** Asks the platform what it would bill and what each session looks like, and compares with ground truth. */
class Verifier(
    private val http: OcpiHttp,
    private val platformBaseUrl: String,
    private val adminToken: String,
    private val tokenC: String,
    private val party: Party,
) {
    fun verify(expected: Expected): Verification {
        val problems = mutableListOf<String>()

        val request = HttpRequest.newBuilder(URI.create("$platformBaseUrl/admin/billing/summary?country_code=${party.countryCode}&party_id=${party.partyId}"))
            .header("X-Admin-Token", adminToken).GET().build()
        val body = ocpiMapper.readTree(HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString()).body())
        val totals = body["totals"]
        val billed = totals.associate { it["currency"].asText() to it["total_cost_excl_vat"].decimalValue() }
        val billedCount = totals.sumOf { it["cdr_count"].asLong() }
        val billedEnergy = totals.fold(BigDecimal.ZERO) { acc, t -> acc + t["total_energy"].decimalValue() }

        if (billedCount != expected.cdrCount.toLong()) problems += "CDR count: billed $billedCount, expected ${expected.cdrCount}"
        if (billedEnergy.compareTo(expected.totalEnergy) != 0) problems += "Energy: billed $billedEnergy kWh, expected ${expected.totalEnergy}"
        expected.costByCurrency.forEach { (currency, amount) ->
            val got = billed[currency] ?: BigDecimal.ZERO
            if (got.compareTo(amount) != 0) problems += "$currency: billed $got, expected $amount"
        }

        expected.sessions.forEach { s ->
            val reply = http.get("$platformBaseUrl/ocpi/emsp/2.2.1/sessions/${party.countryCode}/${party.partyId}/${s.id}", tokenC)
            val data = reply.data
            when {
                data == null -> problems += "Session ${s.id}: not found (HTTP ${reply.httpStatus})"
                data["kwh"].decimalValue().compareTo(s.kwh) != 0 -> problems += "Session ${s.id}: kwh ${data["kwh"]} != ${s.kwh}"
                data["status"].asText() != s.status -> problems += "Session ${s.id}: status ${data["status"]} != ${s.status}"
            }
        }
        return Verification(problems.isEmpty(), problems, billed, billedCount, billedEnergy)
    }
}
