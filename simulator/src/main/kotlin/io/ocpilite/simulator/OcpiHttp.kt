package io.ocpilite.simulator

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.PropertyNamingStrategies
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Base64
import java.util.UUID

val ocpiMapper: ObjectMapper = jacksonObjectMapper()
    .registerModule(JavaTimeModule())
    .setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
    .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)

data class OcpiReply(val httpStatus: Int, val body: JsonNode?, val headers: Map<String, List<String>>) {
    val statusCode: Int get() = body?.path("status_code")?.asInt() ?: -1
    val data: JsonNode? get() = body?.get("data")
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull()
}

/** Minimal OCPI HTTP client: adds the `Authorization: Token <base64>` header and parses the envelope. */
class OcpiHttp(private val timeout: Duration = Duration.ofSeconds(10)) {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()

    fun call(method: String, url: String, token: String?, body: Any? = null, rawToken: Boolean = false): OcpiReply {
        val builder = HttpRequest.newBuilder(URI.create(url))
            .timeout(timeout)
            .header("Content-Type", "application/json")
            .header("X-Request-ID", UUID.randomUUID().toString())
        if (token != null) builder.header("Authorization", "Token " + if (rawToken) token else encode(token))
        val publisher = if (body == null) {
            HttpRequest.BodyPublishers.noBody()
        } else {
            HttpRequest.BodyPublishers.ofString(if (body is String) body else ocpiMapper.writeValueAsString(body))
        }
        val response = client.send(builder.method(method, publisher).build(), HttpResponse.BodyHandlers.ofString())
        val json = response.body().takeIf { it.isNotBlank() }?.let { runCatching { ocpiMapper.readTree(it) }.getOrNull() }
        return OcpiReply(response.statusCode(), json, response.headers().map())
    }

    fun get(url: String, token: String?) = call("GET", url, token)

    companion object {
        fun encode(token: String): String = Base64.getEncoder().encodeToString(token.toByteArray())
    }
}
