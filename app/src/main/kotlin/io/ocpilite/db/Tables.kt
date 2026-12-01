package io.ocpilite.db

import com.fasterxml.jackson.databind.JsonNode
import io.ocpilite.common.Json
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.dao.id.LongIdTable
import org.jetbrains.exposed.v1.javatime.timestampWithTimeZone
import org.jetbrains.exposed.v1.json.jsonb

/*
 * Exposed table mirrors. Flyway owns the real schema (src/main/resources/db/migration);
 * these objects only describe it to Exposed so queries are type-safe. We never call
 * SchemaUtils.create in production code.
 */

internal fun Table.jsonNode(name: String) = jsonb<JsonNode>(name, { Json.write(it) }, { Json.read(it) })

object Partners : LongIdTable("partners") {
    val name = text("name")
    val status = text("status")
    val versionsUrl = text("versions_url").nullable()
    val outboundToken = text("outbound_token").nullable()
    val ocpiVersion = text("ocpi_version").nullable()
    val endpoints = jsonNode("endpoints").nullable()
    val createdAt = timestampWithTimeZone("created_at")
    val updatedAt = timestampWithTimeZone("updated_at")
}

object PartnerRoles : Table("partner_roles") {
    val partnerId = reference("partner_id", Partners, onDelete = ReferenceOption.CASCADE)
    val countryCode = varchar("country_code", 2)
    val partyId = varchar("party_id", 3)
    val role = text("role")
    val businessName = text("business_name").nullable()
    override val primaryKey = PrimaryKey(partnerId, countryCode, partyId, role)
}

object PartnerTokens : Table("partner_tokens") {
    val tokenHash = varchar("token_hash", 64)
    val partnerId = reference("partner_id", Partners, onDelete = ReferenceOption.CASCADE)
    val kind = char("kind")
    val createdAt = timestampWithTimeZone("created_at")
    val revokedAt = timestampWithTimeZone("revoked_at").nullable()
    override val primaryKey = PrimaryKey(tokenHash)
}

object Locations : LongIdTable("locations") {
    val countryCode = varchar("country_code", 2)
    val partyId = varchar("party_id", 3)
    val locationId = varchar("location_id", 36)
    val publish = bool("publish")
    val name = varchar("name", 255).nullable()
    val address = varchar("address", 45)
    val city = varchar("city", 45)
    val postalCode = varchar("postal_code", 10).nullable()
    val country = varchar("country", 3)
    val latitude = varchar("latitude", 10)
    val longitude = varchar("longitude", 11)
    val timeZone = varchar("time_zone", 255)
    val lastUpdated = timestampWithTimeZone("last_updated")
}

object Evses : LongIdTable("evses") {
    val locationPk = reference("location_pk", Locations, onDelete = ReferenceOption.CASCADE)
    val uid = varchar("uid", 36)
    val evseId = varchar("evse_id", 48).nullable()
    val status = varchar("status", 16)
    val lastUpdated = timestampWithTimeZone("last_updated")
}

object Connectors : LongIdTable("connectors") {
    val evsePk = reference("evse_pk", Evses, onDelete = ReferenceOption.CASCADE)
    val connectorId = varchar("connector_id", 36)
    val standard = varchar("standard", 32)
    val format = varchar("format", 8)
    val powerType = varchar("power_type", 16)
    val maxVoltage = integer("max_voltage")
    val maxAmperage = integer("max_amperage")
    val maxElectricPower = integer("max_electric_power").nullable()
    val lastUpdated = timestampWithTimeZone("last_updated")
}

object Sessions : LongIdTable("sessions") {
    val countryCode = varchar("country_code", 2)
    val partyId = varchar("party_id", 3)
    val sessionId = varchar("session_id", 36)
    val document = jsonNode("document")
    val fieldVersions = jsonNode("field_versions")
    val putFloor = timestampWithTimeZone("put_floor").nullable()
    val lastUpdated = timestampWithTimeZone("last_updated")
    val status = varchar("status", 16).nullable()
    val kwh = decimal("kwh", 18, 4).nullable()
    val updatedAt = timestampWithTimeZone("updated_at")
}

object Cdrs : LongIdTable("cdrs") {
    val countryCode = varchar("country_code", 2)
    val partyId = varchar("party_id", 3)
    val cdrId = varchar("cdr_id", 39)
    val contentHash = varchar("content_hash", 64)
    val sessionId = varchar("session_id", 36).nullable()
    val currency = varchar("currency", 3)
    val totalEnergy = decimal("total_energy", 18, 4)
    val totalCostExclVat = decimal("total_cost_excl_vat", 18, 4)
    val totalCostInclVat = decimal("total_cost_incl_vat", 18, 4).nullable()
    val startDateTime = timestampWithTimeZone("start_date_time")
    val endDateTime = timestampWithTimeZone("end_date_time")
    val document = jsonNode("document")
    val receivedAt = timestampWithTimeZone("received_at")
}
