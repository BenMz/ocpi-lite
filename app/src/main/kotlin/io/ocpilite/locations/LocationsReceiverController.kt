package io.ocpilite.locations

import com.fasterxml.jackson.databind.JsonNode
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Patch
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Put
import io.micronaut.http.annotation.RequestAttribute
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.ocpilite.auth.AuthenticatedPartner
import io.ocpilite.common.OcpiException
import io.ocpilite.common.OcpiResponse

/**
 * Receiver interface: a partner CPO pushes ITS locations to us, so drivers on our network can
 * find its chargers. URL shape (OCPI 2.2.1 §8.2.2):
 *   {base}/{country_code}/{party_id}/{location_id}[/{evse_uid}[/{connector_id}]]
 */
@Controller("/ocpi/emsp/2.2.1/locations/{countryCode}/{partyId}/{locationId}")
@ExecuteOn(TaskExecutors.BLOCKING)
class LocationsReceiverController(private val repo: LocationRepository) {

    @Get
    fun getLocation(@RequestAttribute(ATTR) caller: AuthenticatedPartner, @PathVariable countryCode: String,
                    @PathVariable partyId: String, @PathVariable locationId: String): OcpiResponse<Location> {
        val key = authorize(caller, countryCode, partyId, locationId)
        return OcpiResponse.ok(repo.get(key) ?: throw OcpiException.notFound("Unknown location $locationId"))
    }

    @Get("/{evseUid}")
    fun getEvse(@RequestAttribute(ATTR) caller: AuthenticatedPartner, @PathVariable countryCode: String,
                @PathVariable partyId: String, @PathVariable locationId: String, @PathVariable evseUid: String): OcpiResponse<Evse> {
        val loc = repo.get(authorize(caller, countryCode, partyId, locationId))
        return OcpiResponse.ok(loc?.evses?.firstOrNull { it.uid == evseUid } ?: throw OcpiException.notFound("Unknown EVSE $evseUid"))
    }

    @Get("/{evseUid}/{connectorId}")
    fun getConnector(@RequestAttribute(ATTR) caller: AuthenticatedPartner, @PathVariable countryCode: String,
                     @PathVariable partyId: String, @PathVariable locationId: String, @PathVariable evseUid: String,
                     @PathVariable connectorId: String): OcpiResponse<Connector> {
        val loc = repo.get(authorize(caller, countryCode, partyId, locationId))
        val connector = loc?.evses?.firstOrNull { it.uid == evseUid }?.connectors?.firstOrNull { it.id == connectorId }
        return OcpiResponse.ok(connector ?: throw OcpiException.notFound("Unknown connector $connectorId"))
    }

    @Put
    fun putLocation(@RequestAttribute(ATTR) caller: AuthenticatedPartner, @PathVariable countryCode: String,
                    @PathVariable partyId: String, @PathVariable locationId: String, @Body body: Location): OcpiResponse<Nothing> {
        authorize(caller, countryCode, partyId, locationId)
        if (body.countryCode != countryCode || body.partyId != partyId || body.id != locationId) {
            throw OcpiException.invalid("Body country_code/party_id/id must match the URL")
        }
        return result(repo.putLocation(body))
    }

    @Put("/{evseUid}")
    fun putEvse(@RequestAttribute(ATTR) caller: AuthenticatedPartner, @PathVariable countryCode: String,
                @PathVariable partyId: String, @PathVariable locationId: String, @PathVariable evseUid: String,
                @Body body: Evse): OcpiResponse<Nothing> {
        val key = authorize(caller, countryCode, partyId, locationId)
        if (body.uid != evseUid) throw OcpiException.invalid("Body uid must match the URL")
        return result(repo.putEvse(key, body))
    }

    @Put("/{evseUid}/{connectorId}")
    fun putConnector(@RequestAttribute(ATTR) caller: AuthenticatedPartner, @PathVariable countryCode: String,
                     @PathVariable partyId: String, @PathVariable locationId: String, @PathVariable evseUid: String,
                     @PathVariable connectorId: String, @Body body: Connector): OcpiResponse<Nothing> {
        val key = authorize(caller, countryCode, partyId, locationId)
        if (body.id != connectorId) throw OcpiException.invalid("Body id must match the URL")
        return result(repo.putConnector(key, evseUid, body))
    }

    @Patch
    fun patchLocation(@RequestAttribute(ATTR) caller: AuthenticatedPartner, @PathVariable countryCode: String,
                      @PathVariable partyId: String, @PathVariable locationId: String, @Body body: JsonNode) =
        result(repo.patchLocation(authorize(caller, countryCode, partyId, locationId), body))

    @Patch("/{evseUid}")
    fun patchEvse(@RequestAttribute(ATTR) caller: AuthenticatedPartner, @PathVariable countryCode: String,
                  @PathVariable partyId: String, @PathVariable locationId: String, @PathVariable evseUid: String,
                  @Body body: JsonNode) =
        result(repo.patchEvse(authorize(caller, countryCode, partyId, locationId), evseUid, body))

    @Patch("/{evseUid}/{connectorId}")
    fun patchConnector(@RequestAttribute(ATTR) caller: AuthenticatedPartner, @PathVariable countryCode: String,
                       @PathVariable partyId: String, @PathVariable locationId: String, @PathVariable evseUid: String,
                       @PathVariable connectorId: String, @Body body: JsonNode) =
        result(repo.patchConnector(authorize(caller, countryCode, partyId, locationId), evseUid, connectorId, body))

    /** A partner may only write objects of parties it registered during the handshake. */
    private fun authorize(caller: AuthenticatedPartner, countryCode: String, partyId: String, locationId: String): LocationKey {
        if (!caller.owns(countryCode, partyId)) throw OcpiException.forbidden("You do not own party $countryCode/$partyId")
        return LocationKey(countryCode, partyId, locationId)
    }

    private fun result(outcome: WriteOutcome): OcpiResponse<Nothing> = OcpiResponse.ok(
        null,
        if (outcome == WriteOutcome.STALE_IGNORED) "Ignored: older than stored last_updated" else "Success",
    )

    private companion object {
        const val ATTR = AuthenticatedPartner.ATTRIBUTE
    }
}
