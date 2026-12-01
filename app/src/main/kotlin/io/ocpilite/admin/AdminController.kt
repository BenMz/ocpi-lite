package io.ocpilite.admin

import io.micronaut.http.HttpResponse
import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.PathVariable
import io.micronaut.http.annotation.Post
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.micronaut.http.annotation.QueryValue
import io.ocpilite.cdrs.CdrRepository
import io.ocpilite.cdrs.CurrencyTotal
import io.ocpilite.config.OcpiConfig
import io.ocpilite.partners.PartnerRepository
import io.ocpilite.partners.PartnerView

data class NewPartner(val name: String)
data class PartnerOnboarding(val partnerId: Long, val tokenA: String, val versionsUrl: String)
data class BillingSummary(val countryCode: String, val partyId: String, val totals: List<CurrencyTotal>)

/** Internal operator API (not OCPI). Onboarding a partner = minting their one-time token A. */
@Controller("/admin")
@ExecuteOn(TaskExecutors.BLOCKING)
class AdminController(
    private val partners: PartnerRepository,
    private val cdrs: CdrRepository,
    private val config: OcpiConfig,
) {

    @Post("/partners")
    fun create(@Body body: NewPartner): HttpResponse<PartnerOnboarding> {
        val (id, tokenA) = partners.createPending(body.name)
        return HttpResponse.created(PartnerOnboarding(id, tokenA, config.versionsUrl))
    }

    @Get("/partners/{id}")
    fun get(@PathVariable id: Long): HttpResponse<PartnerView> =
        partners.find(id)?.let { HttpResponse.ok(it) } ?: HttpResponse.notFound()

    /** What we would invoice a party, straight from the CDR table. The simulator checks this. */
    @Get("/billing/summary")
    fun billing(@QueryValue("country_code") countryCode: String, @QueryValue("party_id") partyId: String) =
        BillingSummary(countryCode, partyId, cdrs.totals(countryCode, partyId))
}
