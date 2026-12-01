package io.ocpilite.simulator

import kotlin.system.exitProcess

/**
 * CLI:  ./gradlew :simulator:run --args="--sessions 500 --duplicate-rate 0.3"
 * Flags (all optional): --platform-url --admin-token --sessions --seed --country-code --party-id
 *   --partner-port --partner-public-url --duplicate-rate --lost-response-rate --no-reorder
 *   --concurrency --rate --rounds (repeat with new parties; 0 = forever, for dashboards)
 */
fun main(args: Array<String>) {
    val flags = parse(args)
    fun str(name: String, env: String, default: String) = flags[name] ?: System.getenv(env) ?: default

    val base = SimulationConfig(
        platformUrl = str("platform-url", "PLATFORM_URL", "http://localhost:8080"),
        adminToken = str("admin-token", "OCPI_ADMIN_TOKEN", "dev-admin-token"),
        sessions = str("sessions", "SESSIONS", "200").toInt(),
        seed = str("seed", "SEED", "42").toLong(),
        countryCode = str("country-code", "COUNTRY_CODE", "NL"),
        partyId = flags["party-id"],
        partnerPort = str("partner-port", "PARTNER_PORT", "0").toInt(),
        partnerPublicUrl = flags["partner-public-url"] ?: System.getenv("PARTNER_PUBLIC_URL"),
        chaos = ChaosConfig(
            duplicateRate = str("duplicate-rate", "DUPLICATE_RATE", "0.2").toDouble(),
            lostResponseRate = str("lost-response-rate", "LOST_RESPONSE_RATE", "0.1").toDouble(),
            reorder = "no-reorder" !in flags,
            concurrency = str("concurrency", "CONCURRENCY", "8").toInt(),
            ratePerSecond = str("rate", "RATE", "0").toInt(),
        ),
    )
    val rounds = str("rounds", "ROUNDS", "1").toInt()

    var round = 0
    var allPassed = true
    while (rounds == 0 || round < rounds) {
        val report = Simulation(base.copy(seed = base.seed + round)).run()
        println(report.summary())
        allPassed = allPassed && report.verification.passed
        round++
    }
    exitProcess(if (allPassed) 0 else 1)
}

private fun parse(args: Array<String>): Map<String, String> {
    val out = mutableMapOf<String, String>()
    var i = 0
    while (i < args.size) {
        val key = args[i].removePrefix("--")
        if (i + 1 < args.size && !args[i + 1].startsWith("--")) {
            out[key] = args[i + 1]; i += 2
        } else {
            out[key] = "true"; i += 1
        }
    }
    return out
}
