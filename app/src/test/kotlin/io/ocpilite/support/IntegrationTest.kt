package io.ocpilite.support

import io.micronaut.runtime.server.EmbeddedServer
import io.micronaut.test.support.TestPropertyProvider
import io.ocpilite.simulator.OcpiHttp
import io.ocpilite.simulator.OcpiReply
import io.ocpilite.simulator.ocpiMapper
import jakarta.inject.Inject
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.PostgreSQLContainer
import java.util.concurrent.atomic.AtomicInteger

/**
 * Base class for tests that boot the real app against a real PostgreSQL in Docker.
 * The container is started once per JVM and shared by every test class (reuse = speed);
 * tests isolate themselves by using unique party IDs instead of truncating tables.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class IntegrationTest : TestPropertyProvider {

    @Inject
    lateinit var server: EmbeddedServer

    val http = OcpiHttp()
    val baseUrl: String get() = server.url.toString().trimEnd('/')

    override fun getProperties(): Map<String, String> = mapOf(
        "datasources.default.url" to postgres.jdbcUrl,
        "datasources.default.username" to postgres.username,
        "datasources.default.password" to postgres.password,
        "ocpi.admin-token" to ADMIN_TOKEN,
        // A free port picked up front, so ocpi.base-url (used in versions URLs and Link headers)
        // points at the port the test server really listens on.
        "micronaut.server.port" to port.toString(),
        "ocpi.base-url" to "http://localhost:$port",
    )

    private val port: Int by lazy { java.net.ServerSocket(0).use { it.localPort } }

    /** A partner that completed the handshake: its token C and the party it owns. */
    data class Registered(val tokenC: String, val countryCode: String, val partyId: String)

    fun registeredPartner(countryCode: String = "NL"): Registered {
        val partyId = uniquePartyId()
        val tokenC = io.ocpilite.simulator.PartnerPlatform().use { partner ->
            io.ocpilite.simulator.Handshake(http).register(
                "$baseUrl/ocpi/versions", onboardPartner(), partner,
                io.ocpilite.simulator.Party(countryCode, partyId),
            )
        }
        return Registered(tokenC, countryCode, partyId)
    }

    /** POST /admin/partners and return token A. */
    fun onboardPartner(name: String = "partner"): String {
        val reply = adminCall("POST", "/admin/partners", mapOf("name" to name))
        check(reply.httpStatus == 201) { "onboarding failed: $reply" }
        return reply.body!!["token_a"].asText()
    }

    fun adminCall(method: String, path: String, body: Any? = null): OcpiReply {
        val request = java.net.http.HttpRequest.newBuilder(java.net.URI.create(baseUrl + path))
            .header("X-Admin-Token", ADMIN_TOKEN)
            .header("Content-Type", "application/json")
            .method(
                method,
                body?.let { java.net.http.HttpRequest.BodyPublishers.ofString(ocpiMapper.writeValueAsString(it)) }
                    ?: java.net.http.HttpRequest.BodyPublishers.noBody(),
            ).build()
        val response = java.net.http.HttpClient.newHttpClient().send(request, java.net.http.HttpResponse.BodyHandlers.ofString())
        return OcpiReply(response.statusCode(), response.body().takeIf { it.isNotBlank() }?.let(ocpiMapper::readTree), response.headers().map())
    }

    companion object {
        const val ADMIN_TOKEN = "test-admin-token"
        private val partyCounter = AtomicInteger()

        /** Unique 3-char party IDs (A00, A01, ...) so tests never collide on shared tables. */
        fun uniquePartyId(): String {
            val n = partyCounter.getAndIncrement()
            return "" + ('A' + (n / 100) % 26) + "%02d".format(n % 100)
        }

        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:16-alpine").apply { start() }
    }
}
