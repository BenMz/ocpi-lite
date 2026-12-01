package io.ocpilite.simulator

import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

data class ChaosConfig(
    /** Probability that a message is sent twice (e.g. queue redelivery). */
    val duplicateRate: Double = 0.2,
    /** Probability that the platform processed a request but we "lost" the response, so we retry it. */
    val lostResponseRate: Double = 0.1,
    /** Shuffle delivery order (true = fully random, which includes PATCH-before-PUT). */
    val reorder: Boolean = true,
    /** Parallel senders: duplicates of the same message can race each other. */
    val concurrency: Int = 8,
    val maxAttempts: Int = 6,
    /** Messages per second across all senders; 0 = as fast as possible. */
    val ratePerSecond: Int = 0,
)

class SendStats {
    val attempts = AtomicInteger()
    val retries = AtomicInteger()
    val duplicatesInjected = AtomicInteger()
    val lostResponses = AtomicInteger()
    val failures = AtomicInteger()
    val byOutcome = ConcurrentHashMap<String, AtomicInteger>()

    fun record(key: String) { byOutcome.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet() }

    override fun toString() = buildString {
        append("attempts=${attempts.get()} retries=${retries.get()} duplicates=${duplicatesInjected.get()} ")
        append("lostResponses=${lostResponses.get()} failures=${failures.get()} outcomes=${byOutcome.toSortedMap()}")
    }
}

/**
 * Delivers messages the way a real, imperfect network does: out of order, sometimes twice, sometimes
 * concurrently, and with retries (exponential backoff + jitter) on timeouts and 5xx responses.
 */
class ChaosSender(
    private val http: OcpiHttp,
    private val moduleBaseUrl: String, // e.g. http://host/ocpi/emsp/2.2.1
    private val tokenC: String,
    private val config: ChaosConfig,
    seed: Long,
) {
    private val random = Random(seed)

    fun deliver(messages: List<Message>): SendStats {
        val stats = SendStats()
        val plan = buildList {
            messages.forEach { m ->
                add(m)
                if (random.nextDouble() < config.duplicateRate) { add(m); stats.duplicatesInjected.incrementAndGet() }
            }
        }.let { if (config.reorder) it.shuffled(random) else it }

        val pool = Executors.newFixedThreadPool(config.concurrency)
        val pacingNanos = if (config.ratePerSecond > 0) 1_000_000_000L / config.ratePerSecond else 0L
        val startNanos = System.nanoTime()
        plan.forEachIndexed { i, m ->
            if (pacingNanos > 0) {
                val due = startNanos + i * pacingNanos
                val wait = due - System.nanoTime()
                if (wait > 0) TimeUnit.NANOSECONDS.sleep(wait)
            }
            // Decide "lost response" up-front so the decision is reproducible per seed.
            val loseFirstResponse = random.nextDouble() < config.lostResponseRate
            pool.submit { sendWithRetry(m, loseFirstResponse, stats) }
        }
        pool.shutdown()
        pool.awaitTermination(10, TimeUnit.MINUTES)
        return stats
    }

    private fun sendWithRetry(m: Message, loseFirstResponse: Boolean, stats: SendStats) {
        var attempt = 0
        var loseNext = loseFirstResponse
        while (true) {
            attempt++
            stats.attempts.incrementAndGet()
            try {
                val reply = http.call(m.method, "$moduleBaseUrl/${m.path}", tokenC, m.body)
                if (loseNext) {
                    // The platform DID process this request; we just never saw the answer. Retry it.
                    loseNext = false
                    stats.lostResponses.incrementAndGet()
                    stats.retries.incrementAndGet()
                    continue
                }
                if (reply.httpStatus >= 500 || reply.httpStatus == 429) throw IOException("HTTP ${reply.httpStatus}")
                stats.record("${m.kind}:${reply.httpStatus}")
                return
            } catch (e: Exception) {
                if (attempt >= config.maxAttempts) {
                    stats.failures.incrementAndGet()
                    stats.record("${m.kind}:gave-up")
                    return
                }
                stats.retries.incrementAndGet()
                val backoff = (25L shl (attempt - 1)).coerceAtMost(2_000)
                Thread.sleep(backoff + Random.nextLong(0, backoff + 1)) // full jitter
            }
        }
    }
}
