package io.ocpilite.credentials

data class BusinessDetails(val name: String, val website: String? = null)

data class CredentialsRole(
    val role: String,
    val businessDetails: BusinessDetails,
    val partyId: String,
    val countryCode: String,
)

/** The object both sides swap during the handshake: "here's a token to call me, and where I live". */
data class Credentials(
    val token: String,
    val url: String,
    val roles: List<CredentialsRole>,
)
