package io.ocpilite.locations

import io.micronaut.core.annotation.Nullable
import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.QueryValue
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.ocpilite.common.OcpiException
import io.ocpilite.common.OcpiResponse
import io.ocpilite.config.OcpiConfig
import java.net.URLEncoder
import java.time.Instant

/**
 * Sender interface: partners (eMSPs) pull OUR chargers. OCPI pagination (§4.1.3):
 *  - request: ?date_from&date_to&offset&limit
 *  - response headers: X-Total-Count, X-Limit and `Link: <next-url>; rel="next"`
 * The client just follows `Link` until it's absent, so it never builds URLs itself.
 */
@Controller("/ocpi/cpo/2.2.1/locations")
@ExecuteOn(TaskExecutors.BLOCKING)
class LocationsSenderController(private val repo: LocationRepository, private val config: OcpiConfig) {

    @Get
    fun list(
        @Nullable @QueryValue("date_from") dateFrom: String?,
        @Nullable @QueryValue("date_to") dateTo: String?,
        @Nullable @QueryValue("offset") offset: Long?,
        @Nullable @QueryValue("limit") limit: Int?,
    ): HttpResponse<OcpiResponse<List<Location>>> {
        val from = dateFrom?.let(::parseInstant)
        val to = dateTo?.let(::parseInstant)
        val off = (offset ?: 0).also { if (it < 0) throw OcpiException.invalid("offset must be >= 0") }
        // The server may lower the client's limit; it tells the client via X-Limit.
        val lim = (limit ?: config.maxPageSize).coerceIn(1, config.maxPageSize)

        val page = repo.page(config.countryCode, config.partyId, from, to, off, lim, publishedOnly = true)
        val response = HttpResponse.ok(OcpiResponse.ok(page.items))
            .header("X-Total-Count", page.total.toString())
            .header("X-Limit", lim.toString())
        if (off + page.items.size < page.total) {
            response.header("Link", "<${nextUrl(from, to, off + lim, lim)}>; rel=\"next\"")
        }
        return response
    }

    @Get("/{locationId}")
    fun get(@PathVariable locationId: String): OcpiResponse<Location> {
        val loc = repo.get(LocationKey(config.countryCode, config.partyId, locationId))
            ?.takeIf { it.publish } ?: throw OcpiException.notFound("Unknown location $locationId")
        return OcpiResponse.ok(loc)
    }

    private fun nextUrl(from: Instant?, to: Instant?, offset: Long, limit: Int): String {
        val params = buildList {
            from?.let { add("date_from=" + enc(it.toString())) }
            to?.let { add("date_to=" + enc(it.toString())) }
            add("offset=$offset")
            add("limit=$limit")
        }
        return config.moduleUrl("cpo/2.2.1/locations") + "?" + params.joinToString("&")
    }

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8)

    private fun parseInstant(raw: String): Instant =
        runCatching { Instant.parse(raw) }.getOrElse { throw OcpiException.invalid("Invalid date: $raw") }
}
