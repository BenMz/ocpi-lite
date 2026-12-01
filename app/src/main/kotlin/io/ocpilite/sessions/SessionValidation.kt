package io.ocpilite.sessions

import com.fasterxml.jackson.databind.node.ObjectNode
import io.ocpilite.common.OcpiException

object SessionValidation {
    private val REQUIRED = listOf(
        "country_code", "party_id", "id", "start_date_time", "kwh", "cdr_token", "auth_method",
        "location_id", "evse_uid", "connector_id", "currency", "status", "last_updated",
    )
    private val STATUSES = setOf("ACTIVE", "COMPLETED", "INVALID", "PENDING", "RESERVATION")

    fun validatePut(body: ObjectNode, key: SessionKey) {
        val missing = REQUIRED.filter { body.get(it) == null || body.get(it).isNull }
        if (missing.isNotEmpty()) throw OcpiException.invalid("Missing required fields: ${missing.joinToString()}")
        checkIdentity(body, key)
        checkValues(body)
    }

    fun validatePatch(body: ObjectNode, key: SessionKey) {
        checkIdentity(body, key)
        checkValues(body)
    }

    /** The business key can never change, neither by PUT nor by PATCH. */
    private fun checkIdentity(body: ObjectNode, key: SessionKey) {
        listOf("country_code" to key.countryCode, "party_id" to key.partyId, "id" to key.sessionId).forEach { (f, v) ->
            body.get(f)?.let { if (it.asText() != v) throw OcpiException.invalid("$f must match the URL") }
        }
    }

    private fun checkValues(body: ObjectNode) {
        body.get("kwh")?.let { if (!it.isNumber || it.decimalValue().signum() < 0) throw OcpiException.invalid("kwh must be a number >= 0") }
        body.get("status")?.let { if (it.asText() !in STATUSES) throw OcpiException.invalid("Invalid status ${it.asText()}") }
    }
}
