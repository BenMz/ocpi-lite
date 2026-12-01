package io.ocpilite.simulator

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.time.Instant
import java.util.Base64

/**
 * The "other side" of the roaming relationship: a tiny CPO platform that only serves its
 * /versions endpoints. That is all the handshake needs, because our backend calls
 * these with token B to verify the partner before it issues token C.
 */
class PartnerPlatform(
    port: Int = 0,
    private val publicBaseUrl: String? = null,
    val tokenB: String = "sim-token-b-" + System.nanoTime(),
) : AutoCloseable {
    private val server = HttpServer.create(InetSocketAddress(port), 0)
    @Volatile var versionCalls = 0
        private set

    val baseUrl: String get() = publicBaseUrl ?: "http://localhost:${server.address.port}"
    val versionsUrl: String get() = "$baseUrl/ocpi/versions"

    init {
        server.createContext("/ocpi/versions") { ex ->
            respond(ex) { listOf(mapOf("version" to "2.2.1", "url" to "$baseUrl/ocpi/2.2.1")) }
        }
        server.createContext("/ocpi/2.2.1") { ex ->
            respond(ex) {
                mapOf(
                    "version" to "2.2.1",
                    "endpoints" to listOf(
                        mapOf("identifier" to "credentials", "role" to "RECEIVER", "url" to "$baseUrl/ocpi/2.2.1/credentials"),
                        mapOf("identifier" to "locations", "role" to "SENDER", "url" to "$baseUrl/ocpi/cpo/2.2.1/locations"),
                    ),
                )
            }
        }
        server.start()
    }

    private fun respond(ex: HttpExchange, data: () -> Any) {
        versionCalls++
        val auth = ex.requestHeaders.getFirst("Authorization")?.removePrefix("Token ")
        val ok = auth != null && (auth == tokenB || runCatching { String(Base64.getDecoder().decode(auth)) }.getOrNull() == tokenB)
        val (status, body) = if (ok) {
            200 to mapOf("data" to data(), "status_code" to 1000, "timestamp" to Instant.now().toString())
        } else {
            401 to mapOf("status_code" to 2000, "status_message" to "bad token", "timestamp" to Instant.now().toString())
        }
        val bytes = ocpiMapper.writeValueAsBytes(body)
        ex.responseHeaders.add("Content-Type", "application/json")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    override fun close() = server.stop(0)
}
