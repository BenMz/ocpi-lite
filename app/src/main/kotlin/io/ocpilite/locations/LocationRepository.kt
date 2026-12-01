package io.ocpilite.locations

import com.fasterxml.jackson.databind.JsonNode
import io.ocpilite.common.OcpiException
import io.ocpilite.db.Connectors
import io.ocpilite.db.Db
import io.ocpilite.db.Evses
import io.ocpilite.db.Locations
import jakarta.inject.Singleton
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.notInList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import org.jetbrains.exposed.v1.jdbc.upsert
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

data class LocationKey(val countryCode: String, val partyId: String, val locationId: String)

data class Page<T>(val items: List<T>, val total: Long)

/**
 * Persistence for the Location -> EVSE -> Connector tree.
 *
 * Out-of-order protection: every write carries the sender's `last_updated`. A write whose
 * `last_updated` is older than what we already store is ignored. For PUTs that check is
 * part of the SQL itself (`INSERT ... ON CONFLICT DO UPDATE ... WHERE last_updated <= new`),
 * so it's atomic without an explicit lock.
 */
@Singleton
class LocationRepository(private val db: Db) {

    // ---------------------------------------------------------------- PUT

    fun putLocation(loc: Location): WriteOutcome = db.tx {
        val existed = findLocationPk(LocationKey(loc.countryCode, loc.partyId, loc.id)) != null
        val ts = loc.lastUpdated.utc()
        val applied = Locations.upsert(
            Locations.countryCode, Locations.partyId, Locations.locationId,
            where = { Locations.lastUpdated lessEq ts },
        ) {
            it[countryCode] = loc.countryCode
            it[partyId] = loc.partyId
            it[locationId] = loc.id
            it[publish] = loc.publish
            it[name] = loc.name
            it[address] = loc.address
            it[city] = loc.city
            it[postalCode] = loc.postalCode
            it[country] = loc.country
            it[latitude] = loc.coordinates.latitude
            it[longitude] = loc.coordinates.longitude
            it[timeZone] = loc.timeZone
            it[lastUpdated] = ts
        }.insertedCount > 0
        if (!applied) return@tx WriteOutcome.STALE_IGNORED

        // A PUT is the full object, so the EVSE list replaces what we had.
        val pk = findLocationPk(LocationKey(loc.countryCode, loc.partyId, loc.id))!!
        loc.evses.forEach { upsertEvseRow(pk, it) }
        Evses.deleteWhere { (Evses.locationPk eq pk) and (Evses.uid notInList loc.evses.map { it.uid }) }
        if (existed) WriteOutcome.UPDATED else WriteOutcome.CREATED
    }

    fun putEvse(key: LocationKey, evse: Evse): WriteOutcome = db.tx {
        val locPk = findLocationPk(key) ?: throw OcpiException.notFound("Unknown location ${key.locationId}")
        val existed = findEvsePk(locPk, evse.uid) != null
        if (!upsertEvseRow(locPk, evse)) return@tx WriteOutcome.STALE_IGNORED
        touchLocation(locPk, evse.lastUpdated)
        if (existed) WriteOutcome.UPDATED else WriteOutcome.CREATED
    }

    fun putConnector(key: LocationKey, evseUid: String, connector: Connector): WriteOutcome = db.tx {
        val locPk = findLocationPk(key) ?: throw OcpiException.notFound("Unknown location ${key.locationId}")
        val evsePk = findEvsePk(locPk, evseUid) ?: throw OcpiException.notFound("Unknown EVSE $evseUid")
        val existed = findConnectorPk(evsePk, connector.id) != null
        if (!upsertConnectorRow(evsePk, connector)) return@tx WriteOutcome.STALE_IGNORED
        touchEvse(evsePk, connector.lastUpdated)
        touchLocation(locPk, connector.lastUpdated)
        if (existed) WriteOutcome.UPDATED else WriteOutcome.CREATED
    }

    // ---------------------------------------------------------------- PATCH

    /**
     * A PATCH on an object we've never seen is rejected (404, 2003). The sender is expected
     * to follow up with a full PUT. Sessions (milestone 3) take a different approach,
     * because there a lost update means lost money.
     */
    fun patchLocation(key: LocationKey, patch: JsonNode): WriteOutcome = db.tx {
        val ts = requireLastUpdated(patch)
        val row = Locations.selectAll().where { keyOp(key) }.forUpdate().firstOrNull()
            ?: throw OcpiException.notFound("Unknown location ${key.locationId}")
        if (ts.isBefore(row[Locations.lastUpdated].toInstant())) return@tx WriteOutcome.STALE_IGNORED
        Locations.update({ Locations.id eq row[Locations.id] }) {
            patch.bool("publish")?.let { v -> it[publish] = v }
            patch.textOrNull("name")?.let { v -> it[name] = v }
            patch.textOrNull("address")?.let { v -> it[address] = v }
            patch.textOrNull("city")?.let { v -> it[city] = v }
            patch.textOrNull("postal_code")?.let { v -> it[postalCode] = v }
            patch.textOrNull("country")?.let { v -> it[country] = v }
            patch.textOrNull("time_zone")?.let { v -> it[timeZone] = v }
            patch.get("coordinates")?.let { c ->
                c.textOrNull("latitude")?.let { v -> it[latitude] = v }
                c.textOrNull("longitude")?.let { v -> it[longitude] = v }
            }
            it[lastUpdated] = ts.utc()
        }
        WriteOutcome.UPDATED
    }

    fun patchEvse(key: LocationKey, evseUid: String, patch: JsonNode): WriteOutcome = db.tx {
        val ts = requireLastUpdated(patch)
        val locPk = findLocationPk(key) ?: throw OcpiException.notFound("Unknown location ${key.locationId}")
        val row = Evses.selectAll().where { (Evses.locationPk eq locPk) and (Evses.uid eq evseUid) }
            .forUpdate().firstOrNull() ?: throw OcpiException.notFound("Unknown EVSE $evseUid")
        if (ts.isBefore(row[Evses.lastUpdated].toInstant())) return@tx WriteOutcome.STALE_IGNORED
        Evses.update({ Evses.id eq row[Evses.id] }) {
            patch.textOrNull("status")?.let { v -> it[status] = v }
            patch.textOrNull("evse_id")?.let { v -> it[evseId] = v }
            it[lastUpdated] = ts.utc()
        }
        touchLocation(locPk, ts)
        WriteOutcome.UPDATED
    }

    fun patchConnector(key: LocationKey, evseUid: String, connectorId: String, patch: JsonNode): WriteOutcome = db.tx {
        val ts = requireLastUpdated(patch)
        val locPk = findLocationPk(key) ?: throw OcpiException.notFound("Unknown location ${key.locationId}")
        val evsePk = findEvsePk(locPk, evseUid) ?: throw OcpiException.notFound("Unknown EVSE $evseUid")
        val row = Connectors.selectAll()
            .where { (Connectors.evsePk eq evsePk) and (Connectors.connectorId eq connectorId) }
            .forUpdate().firstOrNull() ?: throw OcpiException.notFound("Unknown connector $connectorId")
        if (ts.isBefore(row[Connectors.lastUpdated].toInstant())) return@tx WriteOutcome.STALE_IGNORED
        Connectors.update({ Connectors.id eq row[Connectors.id] }) {
            patch.textOrNull("standard")?.let { v -> it[standard] = v }
            patch.textOrNull("format")?.let { v -> it[format] = v }
            patch.textOrNull("power_type")?.let { v -> it[powerType] = v }
            patch.int("max_voltage")?.let { v -> it[maxVoltage] = v }
            patch.int("max_amperage")?.let { v -> it[maxAmperage] = v }
            patch.int("max_electric_power")?.let { v -> it[maxElectricPower] = v }
            it[lastUpdated] = ts.utc()
        }
        touchEvse(evsePk, ts)
        touchLocation(locPk, ts)
        WriteOutcome.UPDATED
    }

    // ---------------------------------------------------------------- reads

    fun get(key: LocationKey): Location? = db.tx {
        Locations.selectAll().where { keyOp(key) }.firstOrNull()?.let { assemble(listOf(it)).single() }
    }

    /**
     * One page of a party's locations, oldest change first. Three queries per page
     * (locations, their EVSEs, their connectors) instead of 1 + N + N*M.
     */
    fun page(
        countryCode: String,
        partyId: String,
        dateFrom: Instant?,
        dateTo: Instant?,
        offset: Long,
        limit: Int,
        publishedOnly: Boolean,
    ): Page<Location> = db.tx {
        val filter: Op<Boolean> = (Locations.countryCode eq countryCode) and (Locations.partyId eq partyId)
            .let { op -> if (publishedOnly) op and (Locations.publish eq true) else op }
            .let { op -> dateFrom?.let { op and (Locations.lastUpdated greaterEq it.utc()) } ?: op }
            .let { op -> dateTo?.let { op and (Locations.lastUpdated less it.utc()) } ?: op }
        val total = Locations.selectAll().where { filter }.count()
        val rows = Locations.selectAll().where { filter }
            .orderBy(Locations.lastUpdated to SortOrder.ASC, Locations.id to SortOrder.ASC)
            .limit(limit).offset(offset)
            .toList()
        Page(assemble(rows), total)
    }

    // ---------------------------------------------------------------- helpers

    private fun assemble(locationRows: List<ResultRow>): List<Location> {
        if (locationRows.isEmpty()) return emptyList()
        val locPks = locationRows.map { it[Locations.id].value }
        val evseRows = Evses.selectAll().where { Evses.locationPk inList locPks }
            .orderBy(Evses.uid to SortOrder.ASC).toList()
        val connectorsByEvse = if (evseRows.isEmpty()) {
            emptyMap()
        } else {
            Connectors.selectAll().where { Connectors.evsePk inList evseRows.map { it[Evses.id].value } }
                .orderBy(Connectors.connectorId to SortOrder.ASC)
                .groupBy({ it[Connectors.evsePk].value }, ::toConnector)
        }
        val evsesByLocation = evseRows.groupBy({ it[Evses.locationPk].value }) {
            toEvse(it, connectorsByEvse[it[Evses.id].value].orEmpty())
        }
        return locationRows.map { toLocation(it, evsesByLocation[it[Locations.id].value].orEmpty()) }
    }

    /** Returns true if the row was written (i.e. not stale). */
    private fun upsertEvseRow(locPk: Long, evse: Evse): Boolean {
        val ts = evse.lastUpdated.utc()
        val applied = Evses.upsert(Evses.locationPk, Evses.uid, where = { Evses.lastUpdated lessEq ts }) {
            it[locationPk] = locPk
            it[uid] = evse.uid
            it[evseId] = evse.evseId
            it[status] = evse.status
            it[lastUpdated] = ts
        }.insertedCount > 0
        if (applied) {
            val evsePk = findEvsePk(locPk, evse.uid)!!
            evse.connectors.forEach { upsertConnectorRow(evsePk, it) }
            Connectors.deleteWhere {
                (Connectors.evsePk eq evsePk) and (Connectors.connectorId notInList evse.connectors.map { it.id })
            }
        }
        return applied
    }

    private fun upsertConnectorRow(evsePk: Long, c: Connector): Boolean {
        val ts = c.lastUpdated.utc()
        return Connectors.upsert(
            Connectors.evsePk, Connectors.connectorId,
            where = { Connectors.lastUpdated lessEq ts },
        ) {
            it[Connectors.evsePk] = evsePk
            it[connectorId] = c.id
            it[standard] = c.standard
            it[format] = c.format
            it[powerType] = c.powerType
            it[maxVoltage] = c.maxVoltage
            it[maxAmperage] = c.maxAmperage
            it[maxElectricPower] = c.maxElectricPower
            it[lastUpdated] = ts
        }.insertedCount > 0
    }

    /** OCPI: when a child changes, the parent's last_updated must move forward too. */
    private fun touchLocation(locPk: Long, ts: Instant) {
        Locations.update({ (Locations.id eq locPk) and (Locations.lastUpdated less ts.utc()) }) {
            it[lastUpdated] = ts.utc()
        }
    }

    private fun touchEvse(evsePk: Long, ts: Instant) {
        Evses.update({ (Evses.id eq evsePk) and (Evses.lastUpdated less ts.utc()) }) { it[lastUpdated] = ts.utc() }
    }

    private fun keyOp(key: LocationKey): Op<Boolean> =
        (Locations.countryCode eq key.countryCode) and (Locations.partyId eq key.partyId) and
            (Locations.locationId eq key.locationId)

    private fun findLocationPk(key: LocationKey): Long? =
        Locations.select(Locations.id).where { keyOp(key) }.firstOrNull()?.get(Locations.id)?.value

    private fun findEvsePk(locPk: Long, uid: String): Long? =
        Evses.select(Evses.id).where { (Evses.locationPk eq locPk) and (Evses.uid eq uid) }
            .firstOrNull()?.get(Evses.id)?.value

    private fun findConnectorPk(evsePk: Long, id: String): Long? =
        Connectors.select(Connectors.id).where { (Connectors.evsePk eq evsePk) and (Connectors.connectorId eq id) }
            .firstOrNull()?.get(Connectors.id)?.value

    private fun toLocation(r: ResultRow, evses: List<Evse>) = Location(
        countryCode = r[Locations.countryCode],
        partyId = r[Locations.partyId],
        id = r[Locations.locationId],
        publish = r[Locations.publish],
        name = r[Locations.name],
        address = r[Locations.address],
        city = r[Locations.city],
        postalCode = r[Locations.postalCode],
        country = r[Locations.country],
        coordinates = GeoLocation(r[Locations.latitude], r[Locations.longitude]),
        timeZone = r[Locations.timeZone],
        evses = evses,
        lastUpdated = r[Locations.lastUpdated].toInstant(),
    )

    private fun toEvse(r: ResultRow, connectors: List<Connector>) = Evse(
        uid = r[Evses.uid],
        evseId = r[Evses.evseId],
        status = r[Evses.status],
        connectors = connectors,
        lastUpdated = r[Evses.lastUpdated].toInstant(),
    )

    private fun toConnector(r: ResultRow) = Connector(
        id = r[Connectors.connectorId],
        standard = r[Connectors.standard],
        format = r[Connectors.format],
        powerType = r[Connectors.powerType],
        maxVoltage = r[Connectors.maxVoltage],
        maxAmperage = r[Connectors.maxAmperage],
        maxElectricPower = r[Connectors.maxElectricPower],
        lastUpdated = r[Connectors.lastUpdated].toInstant(),
    )
}

internal fun Instant.utc(): OffsetDateTime = atOffset(ZoneOffset.UTC)

internal fun requireLastUpdated(patch: JsonNode): Instant {
    val raw = patch.textOrNull("last_updated") ?: throw OcpiException.invalid("PATCH must contain last_updated")
    return runCatching { Instant.parse(raw) }.getOrElse { throw OcpiException.invalid("Invalid last_updated: $raw") }
}

internal fun JsonNode.textOrNull(field: String): String? = get(field)?.takeUnless { it.isNull }?.asText()
internal fun JsonNode.bool(field: String): Boolean? = get(field)?.takeIf { it.isBoolean }?.booleanValue()
internal fun JsonNode.int(field: String): Int? = get(field)?.takeIf { it.isNumber }?.intValue()
