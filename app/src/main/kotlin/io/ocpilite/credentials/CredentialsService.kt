package io.ocpilite.credentials

import io.micronaut.http.HttpStatus
import io.ocpilite.auth.AuthenticatedPartner
import io.ocpilite.auth.PartyRole
import io.ocpilite.auth.TokenKind
import io.ocpilite.common.Json
import io.ocpilite.common.OcpiException
import io.ocpilite.common.OcpiStatus
import io.ocpilite.config.OcpiConfig
import io.ocpilite.partners.PartnerRepository
import io.ocpilite.partners.Registration
import jakarta.inject.Singleton
import org.slf4j.LoggerFactory

/**
 * The OCPI credentials handshake, from our side (we are the "server" being registered with):
 *
 *  1. Out of band, we give the partner token A (POST /admin/partners).
 *  2. Partner calls GET /ocpi/versions with token A, then POST /credentials with
 *     { token: B, url: <their versions URL>, roles }.
 *  3. We call THEIR versions URL with token B to prove it works and learn their endpoints.
 *  4. We burn token A, issue token C and return our credentials { token: C, url: <our versions URL> }.
 *
 * From then on: they call us with C, we call them with B.
 */
@Singleton
class CredentialsService(
    private val partners: PartnerRepository,
    private val client: PartnerApiClient,
    private val config: OcpiConfig,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun register(caller: AuthenticatedPartner, theirs: Credentials): Credentials {
        if (caller.tokenKind != TokenKind.A) {
            throw OcpiException(HttpStatus.METHOD_NOT_ALLOWED, OcpiStatus.CLIENT_ERROR, "Already registered: use PUT to update")
        }
        val registration = learnAbout(theirs) // network I/O happens BEFORE opening a DB transaction
        val tokenC = partners.completeRegistration(caller.partnerId, caller.tokenHash, registration)
        log.info("Partner {} registered roles {}", caller.partnerId, registration.roles)
        return ours(tokenC)
    }

    fun update(caller: AuthenticatedPartner, theirs: Credentials): Credentials {
        requireRegistered(caller)
        val registration = learnAbout(theirs)
        return ours(partners.updateRegistration(caller.partnerId, caller.tokenHash, registration))
    }

    fun unregister(caller: AuthenticatedPartner) {
        requireRegistered(caller)
        partners.unregister(caller.partnerId)
        log.info("Partner {} unregistered", caller.partnerId)
    }

    /** GET /credentials returns the credentials the caller should be using with us, i.e. their current token C. */
    fun current(caller: AuthenticatedPartner): Credentials {
        requireRegistered(caller)
        return ours(caller.presentedToken)
    }

    private fun learnAbout(theirs: Credentials): Registration {
        validate(theirs)
        val details = client.fetchVersionDetails(theirs.url, theirs.token)
        return Registration(
            outboundToken = theirs.token,
            versionsUrl = theirs.url,
            version = details.version,
            endpoints = Json.mapper.valueToTree(details.endpoints),
            roles = theirs.roles.map { PartyRole(it.countryCode, it.partyId, it.role) },
            businessName = theirs.roles.firstOrNull()?.businessDetails?.name,
        )
    }

    private fun validate(c: Credentials) {
        if (c.token.isBlank() || c.token.length > 64) throw OcpiException.invalid("token must be 1-64 characters")
        if (!c.url.startsWith("http")) throw OcpiException.invalid("url must be an absolute http(s) URL")
        if (c.roles.isEmpty()) throw OcpiException.invalid("At least one role is required")
        c.roles.forEach {
            if (!it.countryCode.matches(Regex("[A-Z]{2}"))) throw OcpiException.invalid("Invalid country_code ${it.countryCode}")
            if (!it.partyId.matches(Regex("[A-Z0-9]{3}"))) throw OcpiException.invalid("Invalid party_id ${it.partyId}")
            if (it.role !in ROLES) throw OcpiException.invalid("Invalid role ${it.role}")
        }
    }

    private fun requireRegistered(caller: AuthenticatedPartner) {
        if (caller.tokenKind != TokenKind.C) {
            throw OcpiException(HttpStatus.METHOD_NOT_ALLOWED, OcpiStatus.CLIENT_ERROR, "Not registered yet: use POST")
        }
    }

    private fun ours(token: String) = Credentials(
        token = token,
        url = config.versionsUrl,
        roles = listOf("CPO", "EMSP").map {
            CredentialsRole(it, BusinessDetails(config.businessName), config.partyId, config.countryCode)
        },
    )

    companion object {
        private val ROLES = setOf("CPO", "EMSP", "HUB", "NAP", "NSP", "OTHER", "SCSP")
    }
}
