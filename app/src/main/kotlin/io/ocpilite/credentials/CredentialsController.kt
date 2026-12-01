package io.ocpilite.credentials

import io.micronaut.http.annotation.Body
import io.micronaut.http.annotation.Controller
import io.micronaut.http.annotation.Delete
import io.micronaut.http.annotation.Get
import io.micronaut.http.annotation.Post
import io.micronaut.http.annotation.Put
import io.micronaut.http.annotation.RequestAttribute
import io.micronaut.scheduling.TaskExecutors
import io.micronaut.scheduling.annotation.ExecuteOn
import io.ocpilite.auth.AuthenticatedPartner
import io.ocpilite.common.OcpiResponse

@Controller("/ocpi/2.2.1/credentials")
@ExecuteOn(TaskExecutors.BLOCKING) // JDBC and outbound HTTP are blocking calls
class CredentialsController(private val service: CredentialsService) {

    @Get
    fun get(@RequestAttribute(AuthenticatedPartner.ATTRIBUTE) caller: AuthenticatedPartner) =
        OcpiResponse.ok(service.current(caller))

    @Post
    fun register(@RequestAttribute(AuthenticatedPartner.ATTRIBUTE) caller: AuthenticatedPartner, @Body body: Credentials) =
        OcpiResponse.ok(service.register(caller, body))

    @Put
    fun update(@RequestAttribute(AuthenticatedPartner.ATTRIBUTE) caller: AuthenticatedPartner, @Body body: Credentials) =
        OcpiResponse.ok(service.update(caller, body))

    @Delete
    fun delete(@RequestAttribute(AuthenticatedPartner.ATTRIBUTE) caller: AuthenticatedPartner): OcpiResponse<Nothing> {
        service.unregister(caller)
        return OcpiResponse.ok(null)
    }
}
