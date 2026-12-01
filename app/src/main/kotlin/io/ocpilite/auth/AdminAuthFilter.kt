package io.ocpilite.auth

import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.RequestFilter
import io.micronaut.http.annotation.ServerFilter
import io.ocpilite.config.OcpiConfig

/** The internal /admin API is not part of OCPI; it is protected by a single shared secret. */
@ServerFilter("/admin/**")
class AdminAuthFilter(private val config: OcpiConfig) {
    @RequestFilter
    fun check(request: HttpRequest<*>): HttpResponse<*>? =
        if (config.adminToken.isNotBlank() && Tokens.constantTimeEquals(request.headers.get("X-Admin-Token"), config.adminToken)) {
            null
        } else {
            HttpResponse.unauthorized<Any>()
        }
}
