package io.ocpilite.credentials

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.micronaut.http.HttpStatus
import io.ocpilite.auth.Tokens
import io.ocpilite.common.OcpiException
import io.ocpilite.common.OcpiStatus
import io.ocpilite.versions.Version
import io.ocpilite.versions.VersionDetails
import jakarta.inject.Singleton
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Outbound calls to a partner. It uses the JDK HttpClient: partner URLs are only known at
 * runtime, so there is no fixed base URL for a declarative Micronaut @Client.
 */
@Singleton
class PartnerApiClient(private val mapper: ObjectMapper) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    /** Walks their /versions list, picks 2.2.1, and returns its module endpoints. */
    fun fetchVersionDetails(versionsUrl: String, token: String): VersionDetails {
        val versions = get(versionsUrl, token).map { mapper.treeToValue(it, Version::class.java) }
        val v221 = versions.firstOrNull { it.version == "2.2.1" }
            ?: throw OcpiException(HttpStatus.BAD_REQUEST, OcpiStatus.UNSUPPORTED_VERSION, "No mutual OCPI version (need 2.2.1)")
        val details = mapper.treeToValue(get(v221.url, token), VersionDetails::class.java)
        if (details.endpoints.isEmpty()) {
            throw OcpiException(HttpStatus.BAD_REQUEST, OcpiStatus.NO_MATCHING_ENDPOINTS, "Partner exposes no endpoints")
        }
        return details
    }

    private fun get(url: String, token: String): JsonNode {
        val request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", Tokens.header(token))
            .GET().build()
        val response = try {
            http.send(request, HttpResponse.BodyHandlers.ofString())
        } catch (e: Exception) {
            throw unusable("Could not reach $url: ${e.message}")
        }
        if (response.statusCode() !in 200..299) throw unusable("GET $url returned HTTP ${response.statusCode()}")
        val body = runCatching { mapper.readTree(response.body()) }.getOrNull() ?: throw unusable("GET $url returned invalid JSON")
        if (body.path("status_code").asInt() != OcpiStatus.SUCCESS) throw unusable("GET $url returned status ${body.path("status_code")}")
        return body.path("data")
    }

    private fun unusable(message: String) =
        OcpiException(HttpStatus.BAD_REQUEST, OcpiStatus.UNABLE_TO_USE_CLIENT_API, message)
}
