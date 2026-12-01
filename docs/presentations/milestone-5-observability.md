# ocpi-lite · Milestone 5: Observability


---

## Observability

Making the idempotency visible: every duplicate we suppress is a double bill we can count.


> Speaker notes: Milestones 3 and 4 made the platform correct. This one makes it observable, so an on-call engineer can see within seconds whether the roaming pipeline is healthy and whether partners are misbehaving.


---

## Three questions the dashboard must answer

Technical metrics say whether the service is up. Business metrics say whether it’s doing the right thing.

- **THROUGHPUT · Is traffic flowing?**: Sessions started per minute, and CDR and session messages per minute by outcome.
- **CORRECTNESS · Are we protecting billing?**: Duplicates suppressed, PATCHes buffered or stale, and CDR conflicts (must be 0).
- **LATENCY · Are partners waiting?**: p95 per OCPI route from histogram buckets, plus request rate by HTTP status.

> Speaker notes: The conflicts panel is the alarm. A duplicate is a partner retrying, which is normal. A conflict means a partner sent two different bills under one id, and a human has to look.


---

## Count what requests mean, not just that they happened

- Controllers call metrics.cdr(outcome) after the repository decides. The outcome enum becomes a tag.
- ✅ Low-cardinality tags (outcome, method): a handful of series, cheap to store.
- ✅ rate() of a counter gives per-minute views; increase() gives totals.
- ⚠️ No per-partner tag. Cardinality grows with partners; use logs or exemplars for drill-down.

`metrics/OcpiMetrics.kt`

```kotlin
@Singleton
class OcpiMetrics(private val registry: MeterRegistry) {

    fun session(method: String, outcome: SessionOutcome) {
        registry.counter("ocpi.sessions.messages",
            "method", method,
            "outcome", outcome.name.lowercase()).increment()
        if (outcome == SessionOutcome.CREATED)
            registry.counter("ocpi.sessions.started").increment()
    }

    fun cdr(outcome: CdrOutcome) {
        registry.counter("ocpi.cdrs",
            "outcome", outcome.name.lowercase()).increment()
    }
}
```

> Speaker notes: Micrometer names use dots; the Prometheus registry turns ocpi.cdrs into ocpi_cdrs_total. The _total suffix is Prometheus’ convention for counters.


---

## Histograms, not pre-computed percentiles

- Micronaut times every request as http.server.requests, tagged with the route TEMPLATE (not the raw path).
- ✅ histogram: true publishes buckets, so PromQL can compute a correct p95 across all pods.
- ✅ Route templates keep cardinality fixed: /sessions/{countryCode}/… is one series.
- ⚠️ Buckets add series. Client-side percentiles are cheaper but can’t be averaged across pods.

`app/src/main/resources/application.yml`

```yaml
micronaut:
  metrics:
    enabled: true
    export:
      prometheus:
        enabled: true
        step: PT1M
    binders:
      web:
        server:
          histogram: true      # buckets -> cross-pod p95
          percentiles: "0.5,0.95,0.99"
endpoints:
  prometheus:
    sensitive: false           # scraped at /prometheus
```

> Speaker notes: Averaging p95s from two pods is mathematically wrong; summing bucket counts and then taking the quantile is right. That’s why the dashboard uses histogram_quantile over summed buckets.


---

## Live: a chaotic partner replay

![Grafana dashboard: sessions started per minute, CDRs accepted, duplicates suppressed, zero conflicts, CDR and session outcome rates, p95 latency per OCPI route, and request rate by status](../grafana-dashboard.png)

> Speaker notes: Point out the yellow duplicate band riding on top of accepted CDRs, the conflicts tile staying green at 0, and the p95 per route. The credentials POST is slowest because it makes an outbound call to the partner.


---

## Each panel is one query

| Panel | Query (abridged) |
|---|---|
| Sessions started / min | sum(rate(ocpi_sessions_started_total[1m])) * 60 |
| Duplicates suppressed | sum(increase(ocpi_cdrs_total{outcome="duplicate"}[$__range])) |
| CDR conflicts | sum(increase(ocpi_cdrs_total{outcome="conflict"}[$__range])) or vector(0) |
| Session outcomes / min | sum by (method, outcome) (rate(ocpi_sessions_messages_total[1m])) * 60 |
| p95 by route | histogram_quantile(0.95, sum by (le, method, uri) (rate(…_bucket[1m]))) |

> Speaker notes: or vector(0) makes the conflicts tile show 0 instead of No data when the series doesn’t exist yet, because a counter only appears after its first increment.


---

## Metrics are behaviour too, so they get a test

- Scrape /prometheus, send one CDR twice, scrape again, and assert the deltas.
- ✅ Catches renamed metrics before they silently break the dashboard.
- ⚠️ Asserts on Prometheus text format. Simple, but string-based.

`app/src/test/.../MetricsTest.kt`

```kotlin
val before = scrape()
http.call("POST", cdrsUrl, p.tokenC, cdr)
http.call("POST", cdrsUrl, p.tokenC, cdr)       // duplicate
val after = scrape()

val accepted = "ocpi_cdrs_total{outcome=\"accepted\"}"
val duplicate = "ocpi_cdrs_total{outcome=\"duplicate\"}"
assertThat(value(after, accepted) - value(before, accepted))
    .isEqualTo(1.0)
assertThat(value(after, duplicate) - value(before, duplicate))
    .isEqualTo(1.0)
assertThat(after).contains("http_server_requests_seconds_bucket")
assertThat(after).contains("uri=\"/ocpi/emsp/2.2.1/cdrs\"")
```

> Speaker notes: Deltas, not absolute values: the Postgres container and the app context are shared across test classes, so counters already hold values from earlier tests.


---

## The dashboard explains the system

- Under a full shuffle, ‘PATCH buffered’ (2,865) was almost 4× ‘PATCH updated’ (757): most PATCHes beat their PUT
- ‘no_change’ (2,469 PATCH + 376 PUT) = duplicates and stale updates absorbed by the merge
- Screenshot moment: 790 CDRs billed, 338 duplicate deliveries suppressed, 0 conflicts
- The slowest route is POST /credentials: it calls the partner back before answering

> Speaker notes: These numbers are from the local Docker Compose run. A dashboard that tells you something you didn’t already know is doing its job: the first bullet is a real insight into how often reordering happens under this chaos profile.


---

## Choices made in this milestone

| Decision | Why | Cost |
|---|---|---|
| Counters tagged by outcome | One metric family answers many questions | Outcome enums are now a public contract |
| No partner/party tag | Bounded cardinality | Per-partner drill-down needs logs |
| Histogram buckets | Correct p95 across replicas | More series per route |
| Dashboard as JSON in git | Reviewed, versioned, reproducible | Clicked edits must be exported back |
| Pull (scrape) model | Prometheus-native; k8s annotations | Short-lived jobs need a Pushgateway |

> Speaker notes: Next steps at scale: alerting rules (conflicts > 0, p95 > 500 ms for 5 min, duplicate ratio spike per partner), plus tracing with X-Correlation-ID propagated as a span attribute.


---

## Questions you should expect

**Q: Why not put partner_id on every metric?**  
Each label value is a new time series. With hundreds of partners, times routes and outcomes, Prometheus memory grows fast. Use logs or exemplars to drill down.

**Q: How do you compute p95 across pods?**  
Sum the histogram buckets across pods, then histogram_quantile. Averaging per-pod percentiles is wrong.

**Q: What would you alert on?**  
Any CDR conflict, a sustained p95 breach, CDR rate dropping to zero for an active partner, and a duplicate-ratio spike, which signals a partner retry storm.


> Speaker notes: Tie it back: the duplicates-suppressed number is the 2% → 0% story as a live graph.

