package io.ocpilite.sessions

import com.fasterxml.jackson.databind.node.ObjectNode
import io.ocpilite.common.Json
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import kotlin.random.Random

/** Pure unit tests of the merge: no Micronaut, no database, milliseconds to run. */
class SessionMergeTest {

    private val t0 = Instant.parse("2026-03-01T12:00:00Z")
    private fun t(s: Long) = t0.plusSeconds(s)
    private fun obj(vararg pairs: Pair<String, Any?>): ObjectNode = Json.mapper.valueToTree(mapOf(*pairs))

    private fun fullSession(ts: Instant, kwh: Number, status: String, extra: Map<String, Any?> = emptyMap()) = obj(
        "id" to "S1", "country_code" to "NL", "party_id" to "SIM", "kwh" to kwh, "status" to status,
        "currency" to "EUR", "last_updated" to ts.toString(), *extra.toList().toTypedArray(),
    )

    private sealed interface Msg { val ts: Instant; val body: ObjectNode }
    private data class Put(override val ts: Instant, override val body: ObjectNode) : Msg
    private data class Patch(override val ts: Instant, override val body: ObjectNode) : Msg

    private fun replay(messages: List<Msg>): ObjectNode {
        val state = SessionState()
        messages.forEach {
            when (it) {
                is Put -> SessionMerge.applyPut(state, it.body, it.ts)
                is Patch -> SessionMerge.applyPatch(state, it.body, it.ts)
            }
        }
        return state.render()
    }

    @Test
    fun `PATCH arriving before its PUT is kept if it is newer`() {
        val put = Put(t(0), fullSession(t(0), kwh = 0, status = "ACTIVE"))
        val patch = Patch(t(60), obj("kwh" to 7.5, "last_updated" to t(60).toString()))

        val result = replay(listOf(patch, put))

        assertThat(result["kwh"].asDouble()).isEqualTo(7.5)
        assertThat(result["status"].asText()).isEqualTo("ACTIVE")
        assertThat(result["last_updated"].asText()).isEqualTo(t(60).toString())
    }

    @Test
    fun `an older PATCH arriving after a newer PUT is ignored`() {
        val result = replay(listOf(
            Put(t(100), fullSession(t(100), kwh = 20, status = "COMPLETED")),
            Patch(t(50), obj("kwh" to 10, "status" to "ACTIVE", "last_updated" to t(50).toString())),
        ))
        assertThat(result["kwh"].asInt()).isEqualTo(20)
        assertThat(result["status"].asText()).isEqualTo("COMPLETED")
    }

    @Test
    fun `a newer PUT removes optional fields it no longer contains`() {
        val result = replay(listOf(
            Put(t(0), fullSession(t(0), 1, "ACTIVE", mapOf("total_cost" to mapOf("excl_vat" to 1.0)))),
            Put(t(10), fullSession(t(10), 2, "ACTIVE")),
        ))
        assertThat(result.has("total_cost")).isFalse()
    }

    @Test
    fun `an exact duplicate changes nothing`() {
        val state = SessionState()
        val body = fullSession(t(0), 3, "ACTIVE")
        SessionMerge.applyPut(state, body, t(0))
        assertThat(SessionMerge.applyPut(state, body.deepCopy(), t(0)).changedFields).isZero()
    }

    /**
     * The property that matters: for random sessions (PUTs, PATCHes, colliding timestamps,
     * optional fields coming and going) every permutation of the messages, with duplicates mixed in,
     * converges to the same document.
     */
    @Test
    fun `any delivery order converges to the same session`() {
        val random = Random(42)
        repeat(300) { round ->
            val messages = randomHistory(random)
            val expected = replay(messages.sortedBy { it.ts }) // in-order delivery = ground truth
            repeat(30) {
                val delivered = (messages + messages.filter { random.nextInt(3) == 0 }).shuffled(random)
                assertThat(replay(delivered)).describedAs("round $round, order $delivered").isEqualTo(expected)
            }
        }
    }

    private fun randomHistory(random: Random): List<Msg> {
        val statuses = listOf("PENDING", "ACTIVE", "COMPLETED")
        val n = random.nextInt(2, 8)
        return (0 until n).map { i ->
            // Small time range on purpose, to force timestamp ties between messages.
            val ts = t(random.nextLong(0, 6))
            if (i == 0 || random.nextInt(4) == 0) {
                val extra = if (random.nextBoolean()) mapOf("end_date_time" to ts.toString()) else emptyMap()
                Put(ts, fullSession(ts, random.nextInt(0, 50), statuses.random(random), extra))
            } else {
                val fields = buildMap<String, Any?> {
                    if (random.nextBoolean()) put("kwh", random.nextInt(0, 50))
                    if (random.nextBoolean()) put("status", statuses.random(random))
                    if (random.nextInt(4) == 0) put("end_date_time", ts.toString())
                    put("last_updated", ts.toString())
                }
                Patch(ts, obj(*fields.toList().toTypedArray()))
            }
        }
    }
}
