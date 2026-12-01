package io.ocpilite.versions

import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.ocpilite.common.OcpiResponse
import io.ocpilite.config.OcpiConfig

data class Version(val version: String, val url: String)
data class Endpoint(val identifier: String, val role: String, val url: String)
data class VersionDetails(val version: String, val endpoints: List<Endpoint>)

/**
 * Step 1 of every OCPI relationship: "which versions do you speak, and where are your modules?"
 * We act as a CPO (we publish our own Locations) and as an eMSP-side receiver
 * (partners push their Locations, Sessions and CDRs to us).
 */
@Controller("/ocpi")
class VersionsController(private val config: OcpiConfig) {

    @Get("/versions")
    fun versions(): OcpiResponse<List<Version>> =
        OcpiResponse.ok(listOf(Version("2.2.1", config.moduleUrl("2.2.1"))))

    @Get("/2.2.1")
    fun details(): OcpiResponse<VersionDetails> = OcpiResponse.ok(
        VersionDetails(
            version = "2.2.1",
            endpoints = listOf(
                Endpoint("credentials", "SENDER", config.moduleUrl("2.2.1/credentials")),
                Endpoint("credentials", "RECEIVER", config.moduleUrl("2.2.1/credentials")),
                Endpoint("locations", "SENDER", config.moduleUrl("cpo/2.2.1/locations")),
                Endpoint("locations", "RECEIVER", config.moduleUrl("emsp/2.2.1/locations")),
                Endpoint("sessions", "RECEIVER", config.moduleUrl("emsp/2.2.1/sessions")),
                Endpoint("cdrs", "RECEIVER", config.moduleUrl("emsp/2.2.1/cdrs")),
            ),
        ),
    )
}
