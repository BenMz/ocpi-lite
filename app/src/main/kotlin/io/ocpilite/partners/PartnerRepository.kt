package io.ocpilite.partners

import com.fasterxml.jackson.databind.JsonNode
import io.micronaut.http.HttpStatus
import io.ocpilite.auth.AuthenticatedPartner
import io.ocpilite.auth.PartyRole
import io.ocpilite.auth.TokenKind
import io.ocpilite.auth.Tokens
import io.ocpilite.common.OcpiException
import io.ocpilite.common.OcpiStatus
import io.ocpilite.db.Db
import io.ocpilite.db.PartnerRoles
import io.ocpilite.db.PartnerTokens
import io.ocpilite.db.Partners
import jakarta.inject.Singleton
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertAndGetId
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.time.OffsetDateTime

data class Registration(
    val outboundToken: String,
    val versionsUrl: String,
    val version: String,
    val endpoints: JsonNode,
    val roles: List<PartyRole>,
    val businessName: String?,
)

data class PartnerView(
    val id: Long,
    val name: String,
    val status: String,
    val versionsUrl: String?,
    val roles: List<PartyRole>,
)

@Singleton
class PartnerRepository(private val db: Db) {

    /** Admin onboarding: create a PENDING partner and hand out a one-time token A. */
    fun createPending(name: String): Pair<Long, String> = db.tx {
        val now = OffsetDateTime.now()
        val id = Partners.insertAndGetId {
            it[Partners.name] = name
            it[status] = "PENDING"
            it[createdAt] = now
            it[updatedAt] = now
        }.value
        val tokenA = Tokens.generate()
        insertToken(id, tokenA, TokenKind.A, now)
        id to tokenA
    }

    /** Resolve a presented token (any of the header candidates) to a partner. Null = unauthorized. */
    fun authenticate(candidates: List<String>): AuthenticatedPartner? {
        if (candidates.isEmpty()) return null
        val byHash = candidates.associateBy(Tokens::hash)
        return db.tx {
            val row = (PartnerTokens innerJoin Partners)
                .selectAll()
                .where {
                    (PartnerTokens.tokenHash inList byHash.keys) and
                        PartnerTokens.revokedAt.isNull() and
                        (Partners.status neq "UNREGISTERED")
                }
                .firstOrNull() ?: return@tx null
            val partnerId = row[PartnerTokens.partnerId].value
            val hash = row[PartnerTokens.tokenHash]
            AuthenticatedPartner(
                partnerId = partnerId,
                tokenKind = TokenKind.valueOf(row[PartnerTokens.kind].toString()),
                tokenHash = hash,
                presentedToken = byHash.getValue(hash),
                roles = rolesOf(partnerId),
            )
        }
    }

    /**
     * Second half of the handshake: atomically burn token A, store what we learned about the
     * partner, and issue token C. Revoking A with `WHERE revoked_at IS NULL` means two
     * concurrent POSTs with the same token A cannot both succeed.
     */
    fun completeRegistration(partnerId: Long, tokenAHash: String, reg: Registration): String = db.tx {
        val now = OffsetDateTime.now()
        val burned = PartnerTokens.update({
            (PartnerTokens.tokenHash eq tokenAHash) and PartnerTokens.revokedAt.isNull()
        }) { it[revokedAt] = now }
        if (burned != 1) {
            throw OcpiException(HttpStatus.METHOD_NOT_ALLOWED, OcpiStatus.CLIENT_ERROR, "Token A already used")
        }
        saveRegistration(partnerId, reg, now)
        Tokens.generate().also { insertToken(partnerId, it, TokenKind.C, now) }
    }

    /** PUT /credentials: refresh what we know about them and rotate token C. */
    fun updateRegistration(partnerId: Long, oldTokenCHash: String, reg: Registration): String = db.tx {
        val now = OffsetDateTime.now()
        PartnerTokens.update({ PartnerTokens.tokenHash eq oldTokenCHash }) { it[revokedAt] = now }
        saveRegistration(partnerId, reg, now)
        Tokens.generate().also { insertToken(partnerId, it, TokenKind.C, now) }
    }

    /** DELETE /credentials: revoke everything. The partner needs a fresh token A to come back. */
    fun unregister(partnerId: Long) = db.tx {
        val now = OffsetDateTime.now()
        PartnerTokens.update({ (PartnerTokens.partnerId eq partnerId) and PartnerTokens.revokedAt.isNull() }) {
            it[revokedAt] = now
        }
        PartnerRoles.deleteWhere { PartnerRoles.partnerId eq partnerId }
        Partners.update({ Partners.id eq partnerId }) {
            it[status] = "UNREGISTERED"
            it[outboundToken] = null
            it[updatedAt] = now
        }
    }

    fun find(partnerId: Long): PartnerView? = db.tx {
        Partners.selectAll().where { Partners.id eq partnerId }.firstOrNull()?.let {
            PartnerView(partnerId, it[Partners.name], it[Partners.status], it[Partners.versionsUrl], rolesOf(partnerId))
        }
    }

    private fun JdbcTransaction.saveRegistration(partnerId: Long, reg: Registration, now: OffsetDateTime) {
        // Claiming a party that another platform already owns would let one partner overwrite
        // another's sessions and CDRs, so refuse it.
        val taken = PartnerRoles.selectAll().where { PartnerRoles.partnerId neq partnerId }.any { row ->
            reg.roles.any {
                it.countryCode == row[PartnerRoles.countryCode] && it.partyId == row[PartnerRoles.partyId] &&
                    it.role == row[PartnerRoles.role]
            }
        }
        if (taken) throw OcpiException.invalid("One of the roles is already registered by another platform")

        Partners.update({ Partners.id eq partnerId }) {
            it[status] = "REGISTERED"
            it[outboundToken] = reg.outboundToken
            it[versionsUrl] = reg.versionsUrl
            it[ocpiVersion] = reg.version
            it[endpoints] = reg.endpoints
            it[updatedAt] = now
        }
        PartnerRoles.deleteWhere { PartnerRoles.partnerId eq partnerId }
        PartnerRoles.batchInsert(reg.roles) { r ->
            this[PartnerRoles.partnerId] = partnerId
            this[PartnerRoles.countryCode] = r.countryCode
            this[PartnerRoles.partyId] = r.partyId
            this[PartnerRoles.role] = r.role
            this[PartnerRoles.businessName] = reg.businessName
        }
    }

    private fun insertToken(partnerId: Long, token: String, kind: TokenKind, now: OffsetDateTime) {
        PartnerTokens.insert {
            it[tokenHash] = Tokens.hash(token)
            it[PartnerTokens.partnerId] = partnerId
            it[PartnerTokens.kind] = kind.name.single()
            it[createdAt] = now
        }
    }

    private fun rolesOf(partnerId: Long): List<PartyRole> =
        PartnerRoles.selectAll().where { PartnerRoles.partnerId eq partnerId }.map {
            PartyRole(it[PartnerRoles.countryCode], it[PartnerRoles.partyId], it[PartnerRoles.role])
        }
}
