package io.ocpilite.sessions

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import io.ocpilite.common.Canonical
import java.time.Instant

/**
 * The in-memory state of one session: the merged document, the timestamp that last wrote each
 * top-level field, and the timestamp of the newest full PUT ("floor").
 */
class SessionState(
    val doc: ObjectNode = JsonNodeFactory.instance.objectNode(),
    val versions: MutableMap<String, Instant> = mutableMapOf(),
    var putFloor: Instant? = null,
) {
    val complete: Boolean get() = putFloor != null

    /** The document as partners should see it: no explicit nulls, last_updated = newest write. */
    fun render(): ObjectNode {
        val out = doc.deepCopy()
        out.properties().map { it.key }.filter { out.get(it).isNull }.forEach { out.remove(it) }
        newest()?.let { out.put(LAST_UPDATED, it.toString()) }
        return out
    }

    fun newest(): Instant? = (versions.values + listOfNotNull(putFloor)).maxOrNull()

    companion object {
        const val LAST_UPDATED = "last_updated"
    }
}

/**
 * Order-independent merge of OCPI Session PUTs and PATCHes: a per-field last-writer-wins map.
 *
 * Rule: for every top-level field, the final value is the one carried by the message with the
 * greatest `last_updated` that mentions that field. A PUT also "mentions" every field it leaves
 * out, as a deletion, because a PUT is the complete object.
 *
 * Because each field independently keeps the max-timestamp write, applying the same set of
 * messages in ANY order (with any duplicates) gives the same result. That's what lets us
 * accept retries, duplicates and reordering without corrupting a session, and it also handles
 * "PATCH arrives before its PUT" for free: the PATCH's fields simply wait in the state, and the
 * PUT later keeps them if they are newer.
 *
 * Ties (equal timestamps, different values) are broken deterministically: a value beats a
 * deletion, and otherwise the larger canonical JSON string wins.
 */
object SessionMerge {

    data class Result(val changedFields: Int)

    fun applyPut(state: SessionState, incoming: ObjectNode, ts: Instant): Result {
        val floor = state.putFloor
        // Invariant: every stored field version is >= putFloor, so an older PUT can't win anything.
        if (floor != null && ts.isBefore(floor)) return Result(0)

        var changed = 0
        incoming.properties().forEach { (field, value) ->
            if (field != SessionState.LAST_UPDATED && applyField(state, field, value, ts)) changed++
        }
        // Fields the PUT leaves out are deleted as of `ts`, unless something newer wrote them.
        val omitted = state.doc.properties().map { it.key }
            .filter { it != SessionState.LAST_UPDATED && !incoming.has(it) }
        omitted.forEach { field ->
            val version = state.versions[field]
            if (version == null || version.isBefore(ts)) {
                state.doc.remove(field)
                state.versions.remove(field)
                changed++
            }
        }
        if (floor == null || ts.isAfter(floor)) {
            state.putFloor = ts
            if (floor == null) changed++ // becoming complete is a change in itself
        }
        return Result(changed)
    }

    fun applyPatch(state: SessionState, incoming: ObjectNode, ts: Instant): Result {
        var changed = 0
        incoming.properties().forEach { (field, value) ->
            if (field != SessionState.LAST_UPDATED && applyField(state, field, value, ts)) changed++
        }
        return Result(changed)
    }

    /** Last-writer-wins for one field. Returns true if the stored value changed. */
    private fun applyField(state: SessionState, field: String, value: JsonNode, ts: Instant): Boolean {
        val current = state.versions[field]
        // A field we don't hold was, in effect, deleted by the newest PUT.
        val effective = current ?: state.putFloor
        val wins = when {
            effective == null -> true
            ts.isAfter(effective) -> true
            ts.isBefore(effective) -> false
            current == null -> !value.isNull // tie against a deletion: a real value wins
            else -> Canonical.string(value) > Canonical.string(state.doc.get(field) ?: return true)
        }
        if (!wins) return false
        val sameValue = state.doc.get(field) == value
        state.doc.set<JsonNode>(field, value)
        state.versions[field] = ts
        return !sameValue || current != ts
    }
}
