package io.ocpilite.support

import java.time.Instant

object Fixtures {
    fun session(cc: String, party: String, id: String, ts: Instant, kwh: Number = 0, status: String = "ACTIVE") = mapOf(
        "country_code" to cc, "party_id" to party, "id" to id,
        "start_date_time" to "2026-03-01T12:00:00Z", "kwh" to kwh,
        "cdr_token" to mapOf("uid" to "TOKEN1", "type" to "RFID", "contract_id" to "NL-SIM-C12345678-X",
            "country_code" to cc, "party_id" to party),
        "auth_method" to "WHITELIST", "location_id" to "LOC1", "evse_uid" to "1", "connector_id" to "1",
        "currency" to "EUR", "status" to status, "last_updated" to ts.toString(),
    )

    fun cdr(cc: String, party: String, id: String, kwh: Double, costExclVat: Double, lastUpdated: Instant = Instant.parse("2026-03-01T14:00:00Z")) = mapOf(
        "country_code" to cc, "party_id" to party, "id" to id, "session_id" to "S-$id",
        "start_date_time" to "2026-03-01T12:00:00Z", "end_date_time" to "2026-03-01T13:00:00Z",
        "cdr_token" to mapOf("uid" to "TOKEN1", "type" to "RFID", "contract_id" to "NL-SIM-C12345678-X",
            "country_code" to cc, "party_id" to party),
        "auth_method" to "WHITELIST",
        "cdr_location" to mapOf("id" to "LOC1", "address" to "Main St 1", "city" to "Amsterdam", "country" to "NLD",
            "coordinates" to mapOf("latitude" to "52.37", "longitude" to "4.89"), "evse_uid" to "1",
            "evse_id" to "NL*SIM*E1", "connector_id" to "1", "connector_standard" to "IEC_62196_T2",
            "connector_format" to "SOCKET", "connector_power_type" to "AC_3_PHASE"),
        "currency" to "EUR",
        "charging_periods" to listOf(mapOf("start_date_time" to "2026-03-01T12:00:00Z",
            "dimensions" to listOf(mapOf("type" to "ENERGY", "volume" to kwh)))),
        "total_cost" to mapOf("excl_vat" to costExclVat, "incl_vat" to costExclVat * 1.21),
        "total_energy" to kwh, "total_time" to 1.0, "last_updated" to lastUpdated.toString(),
    )
}
