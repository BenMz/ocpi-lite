package io.ocpilite.simulator

import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import kotlin.random.Random

/** One HTTP call the simulated CPO wants to make. `seq` is the order a perfect network would deliver in. */
data class Message(val seq: Int, val method: String, val path: String, val body: Map<String, Any?>, val kind: Kind) {
    enum class Kind { SESSION_PUT, SESSION_PATCH, CDR }
}

data class ExpectedSession(val id: String, val kwh: BigDecimal, val status: String)

/** Ground truth: what the platform must end up with if it handles the chaos correctly. */
data class Expected(
    val sessions: List<ExpectedSession>,
    val cdrCount: Int,
    val totalEnergy: BigDecimal,
    val costByCurrency: Map<String, BigDecimal>,
)

/**
 * Generates realistic charging sessions for one CPO party: each session is a PUT, a few kWh
 * PATCHes, a COMPLETED PATCH and finally a CDR. Deterministic for a given seed.
 */
class Scenario(private val party: Party, private val sessions: Int, seed: Long, private val start: Instant = Instant.now()) {
    private val random = Random(seed)
    private val prices = mapOf("EUR" to BigDecimal("0.39"), "DKK" to BigDecimal("2.95"))

    fun build(): Pair<List<Message>, Expected> {
        val messages = mutableListOf<Message>()
        val expectedSessions = mutableListOf<ExpectedSession>()
        var energy = BigDecimal.ZERO
        val cost = mutableMapOf<String, BigDecimal>()

        repeat(sessions) { n ->
            val id = "S%05d".format(n)
            val currency = if (random.nextInt(4) == 0) "DKK" else "EUR"
            val t0 = start.plusSeconds(n * 7L)
            var t = t0
            messages += msg(messages.size, "PUT", sessionPath(id), session(id, currency, t0, t, BigDecimal.ZERO, "ACTIVE"), Message.Kind.SESSION_PUT)

            var kwh = BigDecimal.ZERO
            repeat(random.nextInt(2, 7)) {
                t = t.plusSeconds(random.nextLong(30, 300))
                kwh = kwh + BigDecimal(random.nextDouble(0.5, 9.0)).setScale(3, RoundingMode.HALF_UP)
                messages += msg(messages.size, "PATCH", sessionPath(id), mapOf("kwh" to kwh, "last_updated" to t.toString()), Message.Kind.SESSION_PATCH)
            }
            t = t.plusSeconds(60)
            val total = (kwh * prices.getValue(currency)).setScale(2, RoundingMode.HALF_UP)
            messages += msg(messages.size, "PATCH", sessionPath(id), mapOf(
                "status" to "COMPLETED", "kwh" to kwh, "end_date_time" to t.toString(),
                "total_cost" to mapOf("excl_vat" to total), "last_updated" to t.toString(),
            ), Message.Kind.SESSION_PATCH)
            messages += msg(messages.size, "POST", "cdrs", cdr("C%05d".format(n), id, currency, t0, t, kwh, total), Message.Kind.CDR)

            expectedSessions += ExpectedSession(id, kwh, "COMPLETED")
            energy += kwh
            cost.merge(currency, total, BigDecimal::add)
        }
        return messages to Expected(expectedSessions, sessions, energy, cost)
    }

    private fun msg(seq: Int, method: String, path: String, body: Map<String, Any?>, kind: Message.Kind) =
        Message(seq, method, path, body, kind)

    private fun sessionPath(id: String) = "sessions/${party.countryCode}/${party.partyId}/$id"

    private fun token() = mapOf("uid" to "RFID-${random.nextInt(1000, 9999)}", "type" to "RFID",
        "contract_id" to "${party.countryCode}-${party.partyId}-C${random.nextInt(10000000, 99999999)}-X",
        "country_code" to party.countryCode, "party_id" to party.partyId)

    private fun session(id: String, currency: String, startTs: Instant, ts: Instant, kwh: BigDecimal, status: String) = mapOf(
        "country_code" to party.countryCode, "party_id" to party.partyId, "id" to id,
        "start_date_time" to startTs.toString(), "kwh" to kwh, "cdr_token" to token(), "auth_method" to "WHITELIST",
        "location_id" to "LOC-${random.nextInt(1, 20)}", "evse_uid" to "1", "connector_id" to "1",
        "currency" to currency, "status" to status, "last_updated" to ts.toString(),
    )

    private fun cdr(id: String, sessionId: String, currency: String, startTs: Instant, end: Instant, kwh: BigDecimal, total: BigDecimal) = mapOf(
        "country_code" to party.countryCode, "party_id" to party.partyId, "id" to id, "session_id" to sessionId,
        "start_date_time" to startTs.toString(), "end_date_time" to end.toString(),
        "cdr_token" to token(), "auth_method" to "WHITELIST",
        "cdr_location" to mapOf("id" to "LOC-1", "address" to "Main St 1", "city" to "Amsterdam", "country" to "NLD",
            "coordinates" to mapOf("latitude" to "52.37", "longitude" to "4.89"), "evse_uid" to "1", "evse_id" to "NL*SIM*E1",
            "connector_id" to "1", "connector_standard" to "IEC_62196_T2", "connector_format" to "SOCKET",
            "connector_power_type" to "AC_3_PHASE"),
        "currency" to currency,
        "charging_periods" to listOf(mapOf("start_date_time" to startTs.toString(),
            "dimensions" to listOf(mapOf("type" to "ENERGY", "volume" to kwh)))),
        "total_cost" to mapOf("excl_vat" to total), "total_energy" to kwh,
        "total_time" to BigDecimal(end.epochSecond - startTs.epochSecond).divide(BigDecimal(3600), 4, RoundingMode.HALF_UP),
        "last_updated" to end.toString(),
    )
}
