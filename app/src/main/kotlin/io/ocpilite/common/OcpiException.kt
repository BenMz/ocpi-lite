package io.ocpilite.common

import io.micronaut.context.annotation.Requires
import io.micronaut.http.HttpRequest
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Produces
import io.micronaut.http.server.exceptions.ExceptionHandler
import jakarta.inject.Singleton

/** Throw from anywhere in request handling; turned into an OCPI error envelope below. */
class OcpiException(
    val httpStatus: HttpStatus,
    val ocpiStatus: Int,
    message: String,
) : RuntimeException(message) {
    companion object {
        fun invalid(message: String) = OcpiException(HttpStatus.BAD_REQUEST, OcpiStatus.INVALID_PARAMETERS, message)
        fun notFound(message: String) = OcpiException(HttpStatus.NOT_FOUND, OcpiStatus.UNKNOWN_LOCATION, message)
        fun forbidden(message: String) = OcpiException(HttpStatus.FORBIDDEN, OcpiStatus.CLIENT_ERROR, message)
    }
}

@Produces
@Singleton
@Requires(classes = [OcpiException::class, ExceptionHandler::class])
class OcpiExceptionHandler : ExceptionHandler<OcpiException, HttpResponse<OcpiResponse<Nothing>>> {
    override fun handle(request: HttpRequest<*>, exception: OcpiException): HttpResponse<OcpiResponse<Nothing>> =
        HttpResponse.status<OcpiResponse<Nothing>>(exception.httpStatus)
            .body(OcpiResponse.error(exception.ocpiStatus, exception.message ?: "Error"))
}
