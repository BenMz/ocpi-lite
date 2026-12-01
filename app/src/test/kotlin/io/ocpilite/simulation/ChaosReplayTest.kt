package io.ocpilite.simulation

import io.micronaut.test.extensions.junit5.annotation.MicronautTest
import io.ocpilite.simulator.ChaosConfig
import io.ocpilite.simulator.Simulation
import io.ocpilite.simulator.SimulationConfig
import io.ocpilite.support.IntegrationTest
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * The headline test: a partner replays sessions and CDRs through a hostile network
 * (duplicates, lost responses + retries, full reordering, 16 concurrent senders) and the
 * platform's bill still matches the ground truth to the cent.
 */
@MicronautTest
class ChaosReplayTest : IntegrationTest() {

    @Test
    fun `totals stay exact under duplicates, retries and reordering`() {
        val report = Simulation(
            SimulationConfig(
                platformUrl = baseUrl,
                adminToken = ADMIN_TOKEN,
                sessions = 150,
                seed = 7,
                partyId = uniquePartyId(),
                chaos = ChaosConfig(duplicateRate = 0.3, lostResponseRate = 0.15, reorder = true, concurrency = 16),
            ),
        ).run()
        println(report.summary())

        assertThat(report.stats.duplicatesInjected.get()).describedAs("the network really was hostile").isGreaterThan(50)
        assertThat(report.stats.lostResponses.get()).isGreaterThan(20)
        assertThat(report.stats.failures.get()).isZero()
        assertThat(report.verification.problems).isEmpty()
        assertThat(report.verification.billedCount).isEqualTo(150)
    }

    @Test
    fun `a naive receiver would have overbilled - the duplicates really reached the CDR endpoint`() {
        val report = Simulation(
            SimulationConfig(
                platformUrl = baseUrl, adminToken = ADMIN_TOKEN, sessions = 60, seed = 11, partyId = uniquePartyId(),
                chaos = ChaosConfig(duplicateRate = 0.5, lostResponseRate = 0.2, concurrency = 8),
            ),
        ).run()
        val cdrPostsAccepted = report.stats.byOutcome["CDR:201"]?.get() ?: 0
        val cdrPostsDeduped = report.stats.byOutcome["CDR:200"]?.get() ?: 0
        // Lost responses don't show up in byOutcome (we "never saw" them), so count what we did see.
        assertThat(cdrPostsAccepted + cdrPostsDeduped).isGreaterThan(60)
        assertThat(report.verification.passed).isTrue()
    }
}
