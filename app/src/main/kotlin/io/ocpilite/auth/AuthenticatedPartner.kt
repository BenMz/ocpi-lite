package io.ocpilite.auth

enum class TokenKind { A, C }

data class PartyRole(val countryCode: String, val partyId: String, val role: String)

/** The caller of an /ocpi request, resolved from its token by [OcpiAuthFilter]. */
data class AuthenticatedPartner(
    val partnerId: Long,
    val tokenKind: TokenKind,
    val tokenHash: String,
    /** The plaintext token the caller presented. We need it for GET /credentials because we only store hashes. */
    val presentedToken: String,
    val roles: List<PartyRole>,
) {
    fun owns(countryCode: String, partyId: String): Boolean =
        roles.any { it.countryCode == countryCode && it.partyId == partyId }

    companion object {
        const val ATTRIBUTE = "ocpi.partner"
    }
}
