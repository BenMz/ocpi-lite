package io.ocpilite.auth

import io.micronaut.http.HttpHeaders
import io.micronaut.http.HttpMethod
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.MutableHttpResponse
import io.micronaut.http.annotation.RequestFilter
import io.micronaut.http.annotation.ResponseFilter
import io.micronaut.http.annotation.ServerFilter
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.ocpilite.common.OcpiResponse
import io.ocpilite.common.OcpiStatus
import io.ocpilite.partners.PartnerRepository
import java.util.UUID

/**
 * Guards every /ocpi/ route. The token decides who the caller is (partner + token kind);
 * the controllers then decide what that caller may touch.
 *
 * Token A (registration) may only reach the version endpoints and POST /credentials.
 * Token C (credentials) may reach everything.
 */
@ServerFilter("/ocpi/**")
class OcpiAuthFilter(private val partners: PartnerRepository) {

    @RequestFilter
    @ExecuteOn(TaskExecutors.BLOCKING) // token lookup hits the DB: keep it off the Netty event loop
    fun authenticate(request: HttpRequest<*>): HttpResponse<*>? {
        val candidates = Tokens.candidatesFromHeader(request.headers.get(HttpHeaders.AUTHORIZATION))
        val partner = partners.authenticate(candidates)
            ?: return error(HttpStatus.UNAUTHORIZED, "Missing or invalid Authorization token")

        if (partner.tokenKind == TokenKind.A && !allowedWithRegistrationToken(request)) {
            return error(HttpStatus.UNAUTHORIZED, "Registration token can only be used for the credentials handshake")
        }
        request.setAttribute(AuthenticatedPartner.ATTRIBUTE, partner)
        return null // continue down the chain
    }

    /** OCPI asks both parties to echo the request/correlation IDs for end-to-end tracing. */
    @ResponseFilter
    fun echoTraceHeaders(request: HttpRequest<*>, response: MutableHttpResponse<*>) {
        response.header(REQUEST_ID, request.headers.get(REQUEST_ID) ?: UUID.randomUUID().toString())
        response.header(CORRELATION_ID, request.headers.get(CORRELATION_ID) ?: UUID.randomUUID().toString())
    }

    private fun allowedWithRegistrationToken(request: HttpRequest<*>): Boolean = when (request.path) {
        "/ocpi/versions", "/ocpi/2.2.1" -> request.method == HttpMethod.GET
        "/ocpi/2.2.1/credentials" -> request.method == HttpMethod.POST
        else -> false
    }

    private fun error(status: HttpStatus, message: String): HttpResponse<*> =
        HttpResponse.status<Any>(status).body(OcpiResponse.error(OcpiStatus.CLIENT_ERROR, message))

    companion object {
        const val REQUEST_ID = "X-Request-ID"
        const val CORRELATION_ID = "X-Correlation-ID"
    }
}
