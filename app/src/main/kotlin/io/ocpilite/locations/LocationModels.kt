package io.ocpilite.locations

import java.time.Instant

/*
 * A deliberately "lite" subset of the OCPI 2.2.1 Location object: enough to describe where a
 * charger is and what plugs it has. Unknown JSON fields from partners are ignored rather than
 * rejected (Jackson FAIL_ON_UNKNOWN_PROPERTIES is off in Micronaut), which is how OCPI expects
 * receivers to behave: be lenient in what you accept.
 */

data class GeoLocation(val latitude: String, val longitude: String)

data class Connector(
    val id: String,
    val standard: String,
    val format: String,
    val powerType: String,
    val maxVoltage: Int,
    val maxAmperage: Int,
    val maxElectricPower: Int? = null,
    val lastUpdated: Instant,
)

data class Evse(
    val uid: String,
    val evseId: String? = null,
    val status: String,
    val connectors: List<Connector> = emptyList(),
    val lastUpdated: Instant,
)

data class Location(
    val countryCode: String,
    val partyId: String,
    val id: String,
    val publish: Boolean = true,
    val name: String? = null,
    val address: String,
    val city: String,
    val postalCode: String? = null,
    val country: String,
    val coordinates: GeoLocation,
    val timeZone: String,
    val evses: List<Evse> = emptyList(),
    val lastUpdated: Instant,
)

/** Outcome of a PUT/PATCH, reported to metrics and (as a message) to the caller. */
enum class WriteOutcome { CREATED, UPDATED, STALE_IGNORED }
