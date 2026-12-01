package io.ocpilite.sessions

import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import io.ocpilite.db.Db
import io.ocpilite.db.Sessions
import jakarta.inject.Singleton
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

data class SessionKey(val countryCode: String, val partyId: String, val sessionId: String)

enum class SessionOutcome {
    /** First full PUT: the session now exists for readers. */
    CREATED,
    UPDATED,
    /** PATCH for a session whose PUT hasn't arrived yet: held in the merge state. */
    BUFFERED,
    /** Nothing changed: an exact duplicate, or every field was already newer. */
    NO_CHANGE,
}

@Singleton
class SessionRepository(private val db: Db) {

    fun put(key: SessionKey, body: ObjectNode, ts: Instant): SessionOutcome =
        mutate(key) { state -> SessionMerge.applyPut(state, body, ts) }

    fun patch(key: SessionKey, body: ObjectNode, ts: Instant): SessionOutcome =
        mutate(key) { state -> SessionMerge.applyPatch(state, body, ts) }

    /** Null if unknown, or if we only have PATCHes so far (no complete object to show). */
    fun get(key: SessionKey): ObjectNode? = db.tx {
        Sessions.selectAll().where { keyOp(key) }.firstOrNull()
            ?.let { toState(it[Sessions.document], it[Sessions.fieldVersions], it[Sessions.putFloor]) }
            ?.takeIf { it.complete }
            ?.render()
    }

    /**
     * Read-modify-write under a row lock. The INSERT ... ON CONFLICT DO NOTHING makes sure the row
     * exists, so two concurrent first messages can't both "create" the session; then
     * SELECT ... FOR UPDATE serialises all writers of this one session.
     */
    private fun mutate(key: SessionKey, merge: (SessionState) -> SessionMerge.Result): SessionOutcome = db.tx {
        val now = OffsetDateTime.now(ZoneOffset.UTC)
        Sessions.insertIgnore {
            it[countryCode] = key.countryCode
            it[partyId] = key.partyId
            it[sessionId] = key.sessionId
            it[document] = JsonNodeFactory.instance.objectNode()
            it[fieldVersions] = JsonNodeFactory.instance.objectNode()
            it[lastUpdated] = now
            it[updatedAt] = now
        }
        val row = Sessions.selectAll().where { keyOp(key) }.forUpdate().single()
        val state = toState(row[Sessions.document], row[Sessions.fieldVersions], row[Sessions.putFloor])
        val wasComplete = state.complete

        val result = merge(state)
        if (result.changedFields == 0) {
            return@tx if (state.complete) SessionOutcome.NO_CHANGE else SessionOutcome.BUFFERED
        }

        val rendered = state.render()
        Sessions.update({ Sessions.id eq row[Sessions.id] }) {
            it[document] = state.doc
            it[fieldVersions] = JsonNodeFactory.instance.objectNode().apply {
                state.versions.forEach { (k, v) -> put(k, v.toString()) }
            }
            it[putFloor] = state.putFloor?.atOffset(ZoneOffset.UTC)
            it[lastUpdated] = (state.newest() ?: now.toInstant()).atOffset(ZoneOffset.UTC)
            it[status] = rendered.get("status")?.asText()
            it[kwh] = rendered.get("kwh")?.takeIf { n -> n.isNumber }?.decimalValue()?.let(::scale4)
            it[updatedAt] = now
        }
        when {
            !state.complete -> SessionOutcome.BUFFERED
            !wasComplete -> SessionOutcome.CREATED
            else -> SessionOutcome.UPDATED
        }
    }

    private fun toState(document: com.fasterxml.jackson.databind.JsonNode,
                        versions: com.fasterxml.jackson.databind.JsonNode,
                        putFloor: OffsetDateTime?): SessionState = SessionState(
        doc = (document as ObjectNode).deepCopy(),
        versions = versions.properties().associate { it.key to Instant.parse(it.value.asText()) }.toMutableMap(),
        putFloor = putFloor?.toInstant(),
    )

    private fun keyOp(key: SessionKey) =
        (Sessions.countryCode eq key.countryCode) and (Sessions.partyId eq key.partyId) and
            (Sessions.sessionId eq key.sessionId)

    private fun scale4(d: BigDecimal) = d.setScale(4, java.math.RoundingMode.HALF_UP)
}
