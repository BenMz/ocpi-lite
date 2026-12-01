package io.ocpilite.common

import java.time.Instant
import java.time.temporal.ChronoUnit

/** OCPI status codes (OCPI 2.2.1, section 5 "Status codes"). */
object OcpiStatus {
    const val SUCCESS = 1000
    const val CLIENT_ERROR = 2000
    const val INVALID_PARAMETERS = 2001
    const val NOT_ENOUGH_INFORMATION = 2002
    const val UNKNOWN_LOCATION = 2003
    const val SERVER_ERROR = 3000
    const val UNABLE_TO_USE_CLIENT_API = 3001
    const val UNSUPPORTED_VERSION = 3002
    const val NO_MATCHING_ENDPOINTS = 3003
}

/**
 * Every OCPI response body is wrapped in this envelope. The HTTP status says whether the
 * transport worked, and `status_code` says whether the business operation worked.
 */
data class OcpiResponse<T>(
    val data: T?,
    val statusCode: Int,
    val statusMessage: String?,
    val timestamp: Instant = Instant.now().truncatedTo(ChronoUnit.SECONDS),
) {
    companion object {
        fun <T> ok(data: T?, message: String = "Success") = OcpiResponse(data, OcpiStatus.SUCCESS, message)
        fun error(code: Int, message: String) = OcpiResponse<Nothing>(null, code, message)
    }
}
