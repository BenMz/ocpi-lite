# ocpi-lite · Milestone 4: The Chaos Partner Simulator

---

## The Chaos Partner Simulator

A small Kotlin client that replays sessions and CDRs with retries, duplicates and reordering, and checks the bill to the cent.

> Speaker notes: Milestone 3 claims the platform is idempotent. This milestone proves it end to end, through the real HTTP stack and the real database, against a partner that behaves badly on purpose.

---

## Unit tests can’t prove a distributed property

Idempotency is only real when the messages actually arrive twice, late and at the same time.

- **REALISTIC · Same traffic as a CPO**: PUT, kWh PATCHes, COMPLETED, then the CDR. Two currencies, realistic prices.
- **HOSTILE · Every failure mode at once**: Duplicates, lost responses with retries, full shuffling and 16 concurrent senders.
- **CHECKED · Ground truth vs bill**: The simulator knows the right totals and compares them with what the platform would invoice.

> Speaker notes: The same simulator runs in three places: the Testcontainers test, make demo on your laptop, and as a load generator for the Grafana dashboard in milestone 5.

---

## Onboard, handshake, generate, deliver, verify

- **1 · Onboard**: POST /admin/partners → token A, like an operator emailing it to a new partner.
- **2 · Handshake**: Run the real milestone 1 credentials flow, with a JDK HttpServer serving our versions.
- **3 · Generate**: A seeded Scenario builds the messages AND the expected end state.
- **4 · Deliver & verify**: ChaosSender delivers badly; Verifier reads the bill and every session back.

> Speaker notes: Nothing is mocked. The platform can’t tell the simulator from a real CPO: it goes through the same filter, the same role checks and the same database constraints.

---

## Generate the traffic and the answer together

- Every session ends with a COMPLETED PATCH and a CDR whose totals we record as the expected bill.
- ✅ Seeded Random: a failing run is reproducible with the same --seed.
- ✅ BigDecimal throughout, so the comparison is exact to the cent.
- ⚠️ Our scenario only, not real partner data. Real CDR samples would be a good addition.

`simulator/Scenario.kt`

```kotlin
repeat(sessions) { n ->
    val id = "S%05d".format(n)
    messages += put(sessionPath(id), session(id, ..., "ACTIVE"))
    var kwh = BigDecimal.ZERO
    repeat(random.nextInt(2, 7)) {
        t = t.plusSeconds(random.nextLong(30, 300))
        kwh += BigDecimal(random.nextDouble(0.5, 9.0))
            .setScale(3, HALF_UP)
        messages += patch(sessionPath(id), kwh, t)
    }
    val total = (kwh * prices.getValue(currency))
        .setScale(2, HALF_UP)
    messages += patch(.., "COMPLETED", kwh, total, t + 60s)
    messages += post("cdrs", cdr("C%05d".format(n), kwh, total))
    expectedSessions += ExpectedSession(id, kwh, "COMPLETED")
    cost.merge(currency, total, BigDecimal::add)
}
```

> Speaker notes: Lightly abridged for the slide. The important thing is that ground truth is computed from the same random draws that produce the messages, so the two can’t drift apart.

---

## Duplicate, shuffle, then send in parallel

- Duplicates are added to the plan, then the whole plan is shuffled, so PATCH-before-PUT happens all the time.
- ✅ Parallel workers make duplicates of one CDR race each other for real.
- ✅ --rate turns it into a steady load generator for dashboards.
- ⚠️ A full shuffle is harsher than real networks, which reorder within seconds. Harsher is the safe side.

`simulator/ChaosSender.kt`

```kotlin
val plan = buildList {
    messages.forEach { m ->
        add(m)
        if (random.nextDouble() < config.duplicateRate) {
            add(m); stats.duplicatesInjected.incrementAndGet()
        }
    }
}.let { if (config.reorder) it.shuffled(random) else it }

val pool = Executors.newFixedThreadPool(config.concurrency)
plan.forEachIndexed { i, m ->
    pace(i)                                    // optional --rate
    val lose = random.nextDouble() < config.lostResponseRate
    pool.submit { sendWithRetry(m, lose, stats) }
}
pool.shutdown()
pool.awaitTermination(10, TimeUnit.MINUTES)
```

> Speaker notes: The lost-response decision is drawn on the main thread, before the work is handed to the pool. That keeps the random sequence, and therefore the run, deterministic for a given seed.

---

## Lost responses and backoff with jitter

- A ‘lost response’ means the platform DID commit the request, but we act as if it timed out and send it again.
- ✅ This is the hardest duplicate: it arrives after the original succeeded.
- ✅ Full-jitter exponential backoff, the pattern real clients should use.
- ⚠️ 4xx is never retried, so a validation bug shows up as an outcome, not a hang.

`simulator/ChaosSender.kt`

```kotlin
while (true) {
    attempt++
    try {
        val reply = http.call(m.method, url(m), tokenC, m.body)
        if (loseNext) {        // committed, but we "timed out"
            loseNext = false
            stats.lostResponses.incrementAndGet(); continue
        }
        if (reply.httpStatus >= 500 || reply.httpStatus == 429)
            throw IOException("HTTP ${reply.httpStatus}")
        stats.record("${m.kind}:${reply.httpStatus}"); return
    } catch (e: Exception) {
        if (attempt >= config.maxAttempts) { giveUp(m); return }
        val backoff = (25L shl (attempt - 1)).coerceAtMost(2_000)
        Thread.sleep(backoff + Random.nextLong(0, backoff + 1))
    }
}
```

> Speaker notes: Why jitter? Without it, every client that failed at the same moment retries at the same moment too, a thundering herd. Spreading retries randomly over the backoff window flattens the spike.

---

## One test, the whole story

- The app boots on a free port against Postgres 16 in Testcontainers; the simulator is a test dependency.
- ✅ It also checks the chaos really happened (>50 duplicates, >20 lost responses), so it can’t pass vacuously.
- ⚠️ About 5 s per run, slower than unit tests. Worth it: it’s the test that matters.

`app/src/test/.../ChaosReplayTest.kt`

```kotlin
@Test
fun `totals stay exact under duplicates, retries, reorder`() {
    val report = Simulation(SimulationConfig(
        platformUrl = baseUrl, adminToken = ADMIN_TOKEN,
        sessions = 150, seed = 7, partyId = uniquePartyId(),
        chaos = ChaosConfig(duplicateRate = 0.3,
            lostResponseRate = 0.15, reorder = true,
            concurrency = 16),
    )).run()

    assertThat(report.stats.duplicatesInjected.get())
        .describedAs("the network really was hostile")
        .isGreaterThan(50)
    assertThat(report.stats.lostResponses.get()).isGreaterThan(20)
    assertThat(report.stats.failures.get()).isZero()
    assertThat(report.verification.problems).isEmpty()
}
```

> Speaker notes: Verification goes through the API (the billing summary and GET session), not straight to the database. That checks what a partner or the finance team would actually see.

---

## 1,558 deliveries, exactly 150 bills

**EUR 902.42 · DKK 2118.88**

- 1,067 unique messages · 305 injected duplicates · 186 lost responses retried
- CDR POSTs: 125 × 201 Created + 62 × 200 Duplicate (and 25 more whose 201 we ‘lost’)
- Expected bill = platform bill, to the cent · 0 failed deliveries

> Speaker notes: These numbers are from the actual test run (seed 7). 212 CDR deliveries were made for 150 real CDRs, and the platform billed exactly 150. A naive receiver would have overbilled by about 40%.

---

## A bug the simulator flushed out

Running the whole suite exposed a configuration bug that every earlier test had hidden by luck.

- **SYMPTOM · 30 tests: ConnectException**: After the tests moved off the fixed port 8080, the handshake started failing.
- **CAUSE · base-url ≠ the real port**: Versions URLs and Link headers come from ocpi.base-url, which still said localhost:8080.
- **FIX · Pick the port first**: The test base picks a free port, then sets both micronaut.server.port and ocpi.base-url.

> Speaker notes: The production lesson: a service that advertises its own URLs must be told its public address explicitly. In Kubernetes that’s the ingress URL, never the pod’s own idea of host and port.

---

## Choices made in this milestone

| Decision                      | Why                                         | Cost                                    |
| ----------------------------- | ------------------------------------------- | --------------------------------------- |
| Plain Kotlin, no framework    | Usable as a CLI, a library and a Docker job | Hand-written flag parsing               |
| JDK HttpServer as the partner | Zero dependencies, enough for /versions     | Not a full CPO implementation           |
| Seeded randomness             | Failures can be replayed with --seed        | Thread timing is still nondeterministic |
| Verify via the API            | Checks what consumers actually see          | Needs the admin billing endpoint        |
| Full shuffle + 16 threads     | Worst case, not average case                | Less like real-world timing             |

> Speaker notes: A good follow-up: the simulator should also run against staging continuously, as a canary partner, so idempotency regressions show up before a real partner finds them.

---

## Questions you should expect

**Q: How do you know your idempotency actually works?**  
A seeded chaos replay through real HTTP and real Postgres, compared with ground truth to the cent, and it fails if the chaos didn’t happen.

**Q: Why retry with jitter?**  
Synchronised retries make a thundering herd. Random spread keeps a recovering service from being knocked over again.

**Q: What would you add at production's scale?**  
Run it as a canary partner in staging, replay anonymised production CDR shapes, and add clock-skew and slow-partner scenarios.

> Speaker notes: If asked about property-based testing: the merge has a property test (milestone 3); the simulator is the end-to-end version of the same idea.
