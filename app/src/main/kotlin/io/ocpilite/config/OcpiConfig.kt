package io.ocpilite.config

import io.micronaut.context.annotation.ConfigurationProperties

/** Our own identity as an OCPI platform, bound from the `ocpi.*` block in application.yml. */
@ConfigurationProperties("ocpi")
class OcpiConfig {
    /** Public base URL partners use to reach us. Used to build versions URLs and Link headers. */
    var baseUrl: String = "http://localhost:8080"
    var countryCode: String = "DK"
    var partyId: String = "OCL"
    var businessName: String = "ocpi-lite"
    /** Shared secret for the internal /admin API (onboarding partners, billing summary). */
    var adminToken: String = ""
    var maxPageSize: Int = 100

    val versionsUrl: String get() = "$baseUrl/ocpi/versions"
    fun moduleUrl(path: String) = "$baseUrl/ocpi/$path"
}
