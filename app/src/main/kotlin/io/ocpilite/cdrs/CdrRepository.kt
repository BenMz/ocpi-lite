package io.ocpilite.cdrs

import com.fasterxml.jackson.databind.JsonNode
import io.ocpilite.common.Canonical
import io.ocpilite.db.Cdrs
import io.ocpilite.db.Db
import jakarta.inject.Singleton
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneOffset

enum class CdrOutcome { ACCEPTED, DUPLICATE, CONFLICT }

data class CdrKey(val countryCode: String, val partyId: String, val cdrId: String)

data class ValidCdr(
    val key: CdrKey,
    val sessionId: String?,
    val currency: String,
    val totalEnergy: BigDecimal,
    val totalCostExclVat: BigDecimal,
    val totalCostInclVat: BigDecimal?,
    val start: Instant,
    val end: Instant,
    val document: JsonNode,
)

data class CurrencyTotal(val currency: String, val cdrCount: Long, val totalEnergy: BigDecimal, val totalCostExclVat: BigDecimal)

@Singleton
class CdrRepository(private val db: Db) {

    /**
     * Idempotent insert. The UNIQUE (country_code, party_id, cdr_id) constraint decides: the first
     * writer inserts, and every later writer (retry, duplicate, a concurrent twin) inserts nothing.
     * We then compare content hashes to tell a harmless duplicate from a real conflict.
     */
    fun insert(cdr: ValidCdr): CdrOutcome = db.tx {
        val hash = contentHash(cdr.document)
        val inserted = Cdrs.insertIgnore {
            it[countryCode] = cdr.key.countryCode
            it[partyId] = cdr.key.partyId
            it[cdrId] = cdr.key.cdrId
            it[contentHash] = hash
            it[sessionId] = cdr.sessionId
            it[currency] = cdr.currency
            it[totalEnergy] = cdr.totalEnergy
            it[totalCostExclVat] = cdr.totalCostExclVat
            it[totalCostInclVat] = cdr.totalCostInclVat
            it[startDateTime] = cdr.start.atOffset(ZoneOffset.UTC)
            it[endDateTime] = cdr.end.atOffset(ZoneOffset.UTC)
            it[document] = cdr.document
            it[receivedAt] = Instant.now().atOffset(ZoneOffset.UTC)
        }.insertedCount
        if (inserted == 1) return@tx CdrOutcome.ACCEPTED

        val stored = Cdrs.select(Cdrs.contentHash).where { keyOp(cdr.key) }.single()[Cdrs.contentHash]
        if (stored == hash) CdrOutcome.DUPLICATE else CdrOutcome.CONFLICT
    }

    fun get(key: CdrKey): JsonNode? = db.tx {
        Cdrs.selectAll().where { keyOp(key) }.firstOrNull()?.get(Cdrs.document)
    }

    /** What we would invoice this party: one row per currency. */
    fun totals(countryCode: String, partyId: String): List<CurrencyTotal> = db.tx {
        val count = Cdrs.id.count()
        val energy = Cdrs.totalEnergy.sum()
        val cost = Cdrs.totalCostExclVat.sum()
        Cdrs.select(Cdrs.currency, count, energy, cost)
            .where { (Cdrs.countryCode eq countryCode) and (Cdrs.partyId eq partyId) }
            .groupBy(Cdrs.currency)
            .map { CurrencyTotal(it[Cdrs.currency], it[count], it[energy] ?: BigDecimal.ZERO, it[cost] ?: BigDecimal.ZERO) }
    }

    private fun keyOp(key: CdrKey) =
        (Cdrs.countryCode eq key.countryCode) and (Cdrs.partyId eq key.partyId) and (Cdrs.cdrId eq key.cdrId)

    companion object {
        /**
         * last_updated is left out of the hash: a sender that regenerates the same CDR on retry
         * (same charge, fresh timestamp) is still sending the same CDR.
         */
        fun contentHash(document: JsonNode): String {
            val copy = document.deepCopy<JsonNode>()
            (copy as? com.fasterxml.jackson.databind.node.ObjectNode)?.remove("last_updated")
            return Canonical.sha256(copy)
        }
    }
}
