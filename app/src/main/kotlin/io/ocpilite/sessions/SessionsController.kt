package io.ocpilite.sessions

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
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
import io.ocpilite.locations.requireLastUpdated
import io.ocpilite.metrics.OcpiMetrics

/** Receiver interface for Sessions: the CPO pushes session state while the car charges. */
@Controller("/ocpi/emsp/2.2.1/sessions/{countryCode}/{partyId}/{sessionId}")
@ExecuteOn(TaskExecutors.BLOCKING)
class SessionsController(private val repo: SessionRepository, private val metrics: OcpiMetrics) {

    @Get
    fun get(@RequestAttribute(ATTR) caller: AuthenticatedPartner, @PathVariable countryCode: String,
            @PathVariable partyId: String, @PathVariable sessionId: String): OcpiResponse<JsonNode> {
        val key = authorize(caller, countryCode, partyId, sessionId)
        return OcpiResponse.ok(repo.get(key) ?: throw OcpiException.notFound("Unknown session $sessionId"))
    }

    @Put
    fun put(@RequestAttribute(ATTR) caller: AuthenticatedPartner, @PathVariable countryCode: String,
            @PathVariable partyId: String, @PathVariable sessionId: String, @Body body: JsonNode): OcpiResponse<Nothing> {
        val key = authorize(caller, countryCode, partyId, sessionId)
        val obj = body as? ObjectNode ?: throw OcpiException.invalid("Session must be a JSON object")
        SessionValidation.validatePut(obj, key)
        val outcome = repo.put(key, obj, requireLastUpdated(obj))
        metrics.session("PUT", outcome)
        return OcpiResponse.ok(null, message(outcome))
    }

    @Patch
    fun patch(@RequestAttribute(ATTR) caller: AuthenticatedPartner, @PathVariable countryCode: String,
              @PathVariable partyId: String, @PathVariable sessionId: String, @Body body: JsonNode): OcpiResponse<Nothing> {
        val key = authorize(caller, countryCode, partyId, sessionId)
        val obj = body as? ObjectNode ?: throw OcpiException.invalid("PATCH must be a JSON object")
        SessionValidation.validatePatch(obj, key)
        val outcome = repo.patch(key, obj, requireLastUpdated(obj))
        metrics.session("PATCH", outcome)
        return OcpiResponse.ok(null, message(outcome))
    }

    private fun authorize(caller: AuthenticatedPartner, countryCode: String, partyId: String, sessionId: String): SessionKey {
        if (!caller.owns(countryCode, partyId)) throw OcpiException.forbidden("You do not own party $countryCode/$partyId")
        return SessionKey(countryCode, partyId, sessionId)
    }

    private fun message(outcome: SessionOutcome) = when (outcome) {
        SessionOutcome.CREATED -> "Session created"
        SessionOutcome.UPDATED -> "Session updated"
        SessionOutcome.BUFFERED -> "Accepted; waiting for the full Session object (PUT)"
        SessionOutcome.NO_CHANGE -> "Accepted; no change (duplicate or older than stored data)"
    }

    private companion object {
        const val ATTR = AuthenticatedPartner.ATTRIBUTE
    }
}
