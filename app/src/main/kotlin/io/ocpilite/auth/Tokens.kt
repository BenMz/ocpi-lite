package io.ocpilite.auth

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

object Tokens {
    private val random = SecureRandom()

    /** 256 bits of randomness, URL-safe so partners can paste it anywhere. */
    fun generate(): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(random::nextBytes))

    fun hash(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }

    /**
     * OCPI 2.2.1 says the token in `Authorization: Token <x>` is Base64-encoded, but many
     * 2.1.1-era implementations still send it raw. We accept both and try each candidate.
     */
    fun candidatesFromHeader(header: String?): List<String> {
        if (header == null || !header.startsWith("Token ")) return emptyList()
        val raw = header.removePrefix("Token ").trim()
        if (raw.isEmpty()) return emptyList()
        val decoded = runCatching { String(Base64.getDecoder().decode(raw), Charsets.UTF_8) }.getOrNull()
            ?.takeIf { s -> s.isNotBlank() && s.all { it.code in 0x21..0x7e } }
        return listOfNotNull(decoded, raw).distinct()
    }

    /** Header value for OUTGOING calls (always the 2.2.1 Base64 form). */
    fun header(token: String): String = "Token " + Base64.getEncoder().encodeToString(token.toByteArray())

    fun constantTimeEquals(a: String?, b: String): Boolean =
        a != null && MessageDigest.isEqual(a.toByteArray(), b.toByteArray())
}
