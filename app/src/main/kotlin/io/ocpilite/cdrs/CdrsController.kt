package io.ocpilite.cdrs

import com.fasterxml.jackson.databind.JsonNode
import io.micronaut.http.HttpResponse
import io.micronaut.http.HttpStatus
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.RequestAttribute
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.ocpilite.auth.AuthenticatedPartner
import io.ocpilite.common.OcpiException
import io.ocpilite.common.OcpiResponse
import io.ocpilite.common.OcpiStatus
import io.ocpilite.config.OcpiConfig
import io.ocpilite.metrics.OcpiMetrics
import java.math.BigDecimal
import java.time.Instant

/**
 * Receiver interface for CDRs: the CPO POSTs the final, billable record of a session.
 * Retries and duplicates are expected and harmless; they never produce a second bill.
 */
@Controller("/ocpi/emsp/2.2.1/cdrs")
@ExecuteOn(TaskExecutors.BLOCKING)
class CdrsController(
    private val repo: CdrRepository,
    private val metrics: OcpiMetrics,
    private val config: OcpiConfig,
) {

    @Post
    fun post(@RequestAttribute(AuthenticatedPartner.ATTRIBUTE) caller: AuthenticatedPartner,
             @Body body: JsonNode): HttpResponse<OcpiResponse<Nothing>> {
        val cdr = validate(body)
        if (!caller.owns(cdr.key.countryCode, cdr.key.partyId)) {
            throw OcpiException.forbidden("You do not own party ${cdr.key.countryCode}/${cdr.key.partyId}")
        }
        val outcome = repo.insert(cdr)
        metrics.cdr(outcome)
        val location = config.moduleUrl("emsp/2.2.1/cdrs/${cdr.key.countryCode}/${cdr.key.partyId}/${cdr.key.cdrId}")
        return when (outcome) {
            CdrOutcome.ACCEPTED -> HttpResponse.status<OcpiResponse<Nothing>>(HttpStatus.CREATED)
                .body(OcpiResponse.ok(null, "CDR accepted")).header("Location", location)
            // Same CDR again: answer exactly like the first time (success), so the sender stops retrying.
            CdrOutcome.DUPLICATE -> HttpResponse.ok(OcpiResponse.ok<Nothing>(null, "Duplicate CDR ignored"))
                .header("Location", location)
            CdrOutcome.CONFLICT -> HttpResponse.status<OcpiResponse<Nothing>>(HttpStatus.CONFLICT).body(
                OcpiResponse.error(OcpiStatus.INVALID_PARAMETERS,
                    "CDR ${cdr.key.cdrId} already exists with different content; CDRs are immutable, send a credit CDR"),
            )
        }
    }

    @Get("/{countryCode}/{partyId}/{cdrId}")
    fun get(@RequestAttribute(AuthenticatedPartner.ATTRIBUTE) caller: AuthenticatedPartner,
            @PathVariable countryCode: String, @PathVariable partyId: String, @PathVariable cdrId: String): OcpiResponse<JsonNode> {
        if (!caller.owns(countryCode, partyId)) throw OcpiException.forbidden("You do not own party $countryCode/$partyId")
        return OcpiResponse.ok(repo.get(CdrKey(countryCode, partyId, cdrId)) ?: throw OcpiException.notFound("Unknown CDR $cdrId"))
    }

    private fun validate(body: JsonNode): ValidCdr {
        fun text(f: String) = body.get(f)?.takeIf { it.isTextual }?.asText()
            ?: throw OcpiException.invalid("Missing or invalid $f")
        fun number(node: JsonNode?, f: String): BigDecimal = node?.takeIf { it.isNumber }?.decimalValue()
            ?.also { if (it.signum() < 0) throw OcpiException.invalid("$f must be >= 0") }
            ?: throw OcpiException.invalid("Missing or invalid $f")
        fun instant(f: String) = runCatching { Instant.parse(text(f)) }.getOrElse { throw OcpiException.invalid("Invalid $f") }

        listOf("cdr_token", "cdr_location", "charging_periods", "total_cost", "auth_method").forEach {
            if (body.get(it) == null || body.get(it).isNull) throw OcpiException.invalid("Missing $it")
        }
        val totalCost = body.get("total_cost")
        val cdr = ValidCdr(
            key = CdrKey(text("country_code"), text("party_id"), text("id")),
            sessionId = body.get("session_id")?.takeIf { it.isTextual }?.asText(),
            currency = text("currency"),
            totalEnergy = number(body.get("total_energy"), "total_energy"),
            totalCostExclVat = number(totalCost.get("excl_vat"), "total_cost.excl_vat"),
            totalCostInclVat = totalCost.get("incl_vat")?.let { number(it, "total_cost.incl_vat") },
            start = instant("start_date_time"),
            end = instant("end_date_time"),
            document = body,
        )
        instant("last_updated")
        if (cdr.end.isBefore(cdr.start)) throw OcpiException.invalid("end_date_time is before start_date_time")
        return cdr
    }
}
