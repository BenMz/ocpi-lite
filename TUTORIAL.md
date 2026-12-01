# Build an OCPI backend in Kotlin: a follow-along tutorial

This tutorial rebuilds **ocpi-lite** from an empty folder, one milestone at a time. By the end you
will have a roaming backend that:

- performs the OCPI credentials handshake and authenticates every request,
- publishes and receives charging locations with spec-compliant pagination,
- ingests Sessions and CDRs **idempotently**, so retries, duplicates and reordering never corrupt
  data or double-bill,
- is proven correct by a chaos simulator and Testcontainers tests,
- exports business metrics to a Grafana dashboard,
- ships as a Docker image and a Helm chart running on a local Kubernetes cluster.

Every chapter has the same shape: **Goal → Concepts → Build → Checkpoint → Exercises → Pitfalls.**
The finished code in this repo is the answer key. The write-ups in `docs/presentations/` go deeper
into why each choice was made and what it costs.

> **How to use it.** Build each milestone yourself first and peek at the repo only when stuck.
> The checkpoints are runnable commands; don't move on until yours passes.

---

## Contents

0. [Setup and the OCPI mental model](#0-setup-and-the-ocpi-mental-model)
1. [Versions, Credentials and token auth](#1-versions-credentials-and-token-auth)
2. [Locations, Flyway and pagination](#2-locations-flyway-and-pagination)
3. [Idempotent Sessions and CDRs](#3-idempotent-sessions-and-cdrs)
4. [The chaos partner simulator](#4-the-chaos-partner-simulator)
5. [Observability](#5-observability)
6. [Docker, Helm and kind](#6-docker-helm-and-kind)
7. [Where to go next](#7-where-to-go-next)

Time: roughly 1–2 weeks of evenings, with milestones 3 and 4 the biggest.

---

## 0. Setup and the OCPI mental model

### Tools

| Tool     | Why                                                 | Check            |
| -------- | --------------------------------------------------- | ---------------- |
| JDK 21   | Micronaut 4 needs 17+, and 21 gives virtual threads | `java -version`  |
| Docker   | Testcontainers, Compose, kind                       | `docker info`    |
| GNU Make | one-command tasks                                   | `make --version` |

No global Gradle is needed: the repo uses the Gradle **wrapper** (`./gradlew`). kind, helm and kubectl
are downloaded later by `make tools` into `.tools/`.

> **macOS tip:** keep several JDKs side by side and pick one per shell with
> `export JAVA_HOME=$(/usr/libexec/java_home -v 21)`. The Makefile does this for you.

### OCPI in five minutes

OCPI (Open Charge Point Interface) is how EV charging networks **roam**: a driver of one network
charges at another network's charger.

- A **CPO** (Charge Point Operator) owns chargers.
- An **eMSP** (e-Mobility Service Provider) owns the driver relationship.
- Each OCPI **module** (Locations, Sessions, CDRs, …) has a **Sender** (owns the data) and a
  **Receiver** (keeps a copy). The CPO _sends_ locations, sessions and CDRs; the eMSP _receives_ them.
- Every party is identified by **`country_code` + `party_id`** (for example `NL` + `SIM`).
- Every response body is an **envelope**: `{ data, status_code, status_message, timestamp }`. HTTP
  status means "did transport work?" and `status_code` (1000 = OK, 2xxx = client error,
  3xxx = server error) means "did the business operation work?".

Real platforms play **both** roles, and so does ocpi-lite: it publishes its own chargers
(CPO Sender) and receives partners' locations, sessions and CDRs (Receiver).

### Project skeleton

```
settings.gradle.kts    include("app", "simulator") + foojay toolchain resolver
build.gradle.kts       plugin versions declared once (apply false)
gradle.properties      micronautVersion, exposedVersion
app/build.gradle.kts   kotlin("jvm"), allopen, KSP, io.micronaut.application, shadow
simulator/             plain Kotlin "application"
```

Three build ideas to understand before writing code:

1. **KSP (Kotlin Symbol Processing)** runs Micronaut's annotation processor **at compile time**.
   Dependency injection, routes and config binding are generated as code, with no runtime reflection
   scanning. That's why Micronaut starts fast. You can see the output in
   `app/build/generated/ksp/`.
2. **`allopen`**: Kotlin classes are `final` by default, but AOP proxies need to subclass them.
3. **Version alignment** matters: Exposed 1.6 is compiled with Kotlin 2.3, so the project uses Kotlin
   2.3.x with KSP 2.3.x. A Kotlin compiler can read metadata at most one minor version ahead.

**Checkpoint 0:** `./gradlew :app:compileKotlin` succeeds with an empty `Application.kt`.

---

## 1. Versions, Credentials and token auth

**Goal:** two platforms can find each other, swap tokens, and every later request is authenticated.

### Concepts: the token dance

```
 operator ──(email)──► partner gets token A            (one-time, bootstrap)
 partner  ──GET /ocpi/versions (Token A)──► us
 partner  ──POST /credentials {token B, their url, roles} (Token A)──► us
 us       ──GET <their url> (Token B)──► partner       (prove B and the URL work)
 us       ──► burn A, store B, issue C ──► return {token C, our url}
 from now: partner calls us with C, we call partner with B
```

### Build

1. **Config**: `config/OcpiConfig.kt` binds `ocpi.*` from `application.yml` (base URL, our
   country code and party ID, admin token). `ocpi.base-url` matters: it ends up in every URL we
   advertise.
2. **Envelope + errors**: `common/OcpiResponse.kt` and `common/OcpiException.kt`. One
   `ExceptionHandler` turns any `OcpiException` into the right HTTP status and envelope.
3. **Schema**: `db/migration/V1__partners_and_tokens.sql`, with three tables: `partners`,
   `partner_roles` (with a UNIQUE index on `(country_code, party_id, role)`) and `partner_tokens`
   (we store **SHA-256 hashes**, never the tokens we issue).
4. **Exposed plumbing**: `db/Db.kt` connects Exposed to Micronaut's Hikari `DataSource`.
   `db/Tables.kt` mirrors the schema. Flyway runs the migrations when the DataSource is created.
5. **Repository**: `partners/PartnerRepository.kt`. Study `completeRegistration`:
   ```kotlin
   val burned = PartnerTokens.update({
       (PartnerTokens.tokenHash eq tokenAHash) and PartnerTokens.revokedAt.isNull()
   }) { it[revokedAt] = now }
   if (burned != 1) throw OcpiException(METHOD_NOT_ALLOWED, ...)
   ```
   A conditional UPDATE plus the affected-row count is an atomic "check and set": two concurrent
   registrations can't both win. You'll use this pattern again in milestone 3.
6. **Filter**: `auth/OcpiAuthFilter.kt` is a Micronaut 4 `@ServerFilter("/ocpi/**")` with a
   `@RequestFilter` method. It returns `null` to continue, or a response to stop. It is annotated
   `@ExecuteOn(BLOCKING)` because it hits the database, and blocking the Netty event loop is the
   classic Micronaut mistake. It also echoes `X-Request-ID` and `X-Correlation-ID`.
7. **Controllers**: `versions/VersionsController.kt`, `credentials/*`. Note in `CredentialsService`
   that the outbound call to the partner happens **before** the DB transaction opens.

### Checkpoint 1

```bash
./gradlew :app:test --tests '*CredentialsHandshakeTest*'
```

All 9 tests pass. They boot the real app against Postgres in Docker (Testcontainers), and a tiny JDK
`HttpServer` plays the partner (`simulator/PartnerPlatform.kt`).

### Exercises

- Add `GET /admin/partners` that lists partners and their status.
- Add a 60-second cache for token lookups in the filter. What must evict it? (Answer: PUT and DELETE
  `/credentials`.)
- Write a test where two threads POST `/credentials` with the same token A at the same time. Exactly
  one should get a token C.

### Pitfalls

- **The OCPI 2.2.1 token is Base64-encoded in the header**, but many 2.1.1 clients send it raw.
  `Tokens.candidatesFromHeader` tries both.
- Hashing with plain SHA-256 is fine **because tokens are 256 random bits**. Passwords need a slow
  hash (bcrypt or argon2).
- Holding a DB connection while calling a slow partner can exhaust the connection pool. Do network
  I/O first, then open the transaction.

---

## 2. Locations, Flyway and pagination

**Goal:** publish our chargers (Sender, paginated) and accept partners' chargers (Receiver, PUT/PATCH),
correctly even when updates arrive out of order.

### Concepts

- **The tree**: Location → EVSE (one charging point) → Connector (one plug).
- **`last_updated` is the only clock you can trust.** HTTP retries and parallel senders reorder
  messages, so a write older than what you store must be ignored.
- **OCPI pagination**: the client sends `offset`, `limit`, `date_from` and `date_to`. The server
  answers with `X-Total-Count`, `X-Limit` (it may lower the limit) and `Link: <url>; rel="next"`.
  Clients follow `Link` until it's absent and never build URLs themselves.

### Build

1. `V2__locations.sql`: surrogate `BIGSERIAL` ids plus UNIQUE business keys, `ON DELETE CASCADE`,
   and an index on `(country_code, party_id, last_updated, id)` matching the sender's sort order.
   Column sizes come from the spec (`address` is string(45), and so on).
2. `locations/LocationModels.kt`: Kotlin data classes. Jackson is configured globally with
   `property-naming-strategy: SNAKE_CASE`, so `lastUpdated` ↔ `last_updated`.
3. `locations/LocationRepository.kt`, the heart of this milestone:
   - **PUT**: the stale check is inside the SQL itself.
     ```kotlin
     Locations.upsert(Locations.countryCode, Locations.partyId, Locations.locationId,
         where = { Locations.lastUpdated lessEq ts }) { ... }.insertedCount > 0
     ```
     This becomes `INSERT … ON CONFLICT (…) DO UPDATE … WHERE last_updated <= :ts`. Zero affected
     rows means the write was stale.
   - **PATCH**: the body is a raw `JsonNode`, so you can tell "field absent" from "field null".
     Read the row `FOR UPDATE`, compare timestamps, update only the fields that were sent, then
     move the parent's `last_updated` forward.
   - **PATCH for an unknown object** → `404 / 2003`. The sender heals it with a PUT.
   - **Reads**: three queries per page (locations, all their EVSEs, all their connectors), not
     1 + N + N×M.
4. Controllers: `LocationsReceiverController` checks `caller.owns(countryCode, partyId)` on every
   call, so a partner can't overwrite another party's chargers. `LocationsSenderController` builds
   the `Link` header from `ocpi.base-url`.

### Checkpoint 2

```bash
./gradlew :app:test --tests '*LocationsTest*'
```

11 tests pass, including "25 locations with limit 10 → pages of 10/10/5 by following `Link`".

### Exercises

- Make the `Link` URL carry an opaque **keyset cursor** (`after=<last_updated,id>`) instead of an
  offset. Clients don't notice, and paging becomes stable under concurrent writes.
- Store the raw JSON of each location in a JSONB column, so fields you don't model aren't lost.

### Pitfalls

- Test fixtures must be internally consistent. While building this, a "stale PATCH" test failed
  because the fixture's EVSE had an _older_ `last_updated` than its location, so the PATCH was really
  a tie. Fix the fixture, not the code.
- Don't build public URLs from the `Host` header: behind an ingress it's an internal name.

---

## 3. Idempotent Sessions and CDRs

**Goal:** retried, duplicated or reordered messages never bill twice and never move a session
backwards. This is the most important milestone, so take your time.

### Concepts

**The idempotency key is `(country_code, party_id, id)`.** It is OCPI's own identity for the object.
`id` alone collides between parties; including the body would make retries look new. It is enforced
by a **database UNIQUE constraint**, which works across pods and races. An in-memory check doesn't.

**CDRs are immutable**, so dedupe is enough:

| Same key? | Same content? | Outcome                                                              |
| --------- | ------------- | -------------------------------------------------------------------- |
| no        | –             | ACCEPTED, 201                                                        |
| yes       | yes           | DUPLICATE, 200 + status 1000 (success, so the sender stops retrying) |
| yes       | no            | CONFLICT, 409 (never rewrite a bill)                                 |

**Sessions are mutable**, so they need a **merge**. The trick is a _last-writer-wins map_ (an LWW CRDT):

- For each top-level field, store the value **and** the `last_updated` of the message that wrote it.
- A message overwrites a field only if it is newer than that field's clock.
- A PUT is the full object, so fields it _omits_ count as deleted at its timestamp (tracked as
  `put_floor`).
- Equal timestamps are broken deterministically: a value beats a deletion, and otherwise the larger
  canonical JSON wins.

Each field independently keeps its newest write, so **any delivery order gives the same result**.
"PATCH before PUT" needs no special table: the PATCH's fields wait in the state, and the PUT keeps
them if they're newer. Until the first PUT arrives, `GET` returns 404 because the object isn't
complete yet.

### Build

1. `V3__sessions_and_cdrs.sql`: `sessions` (document JSONB, `field_versions` JSONB, `put_floor`,
   plus queryable projections `status` and `kwh`) and `cdrs` (`content_hash` plus totals for billing).
2. `common/Canonical.kt`: sorted keys and numbers normalised with `stripTrailingZeros()`, so `3.50`
   and `3.5` hash the same.
3. `cdrs/CdrRepository.insert`: `insertIgnore` (= `ON CONFLICT DO NOTHING`), and if 0 rows were
   inserted, compare the stored hash. The hash **excludes `last_updated`**: think about why.
4. `sessions/SessionMerge.kt`: a pure function with no database. Write it first and unit-test it.
5. `sessions/SessionRepository.mutate`: `insertIgnore` an empty row, then `SELECT … FOR UPDATE`,
   merge in Kotlin and write back. The lock serialises writers **per session only**.
6. `admin/AdminController.billing`: what we'd invoice, grouped by currency. The simulator checks it.

### Checkpoint 3

```bash
./gradlew :app:test --tests '*SessionMergeTest*' --tests '*SessionsTest*' --tests '*CdrsTest*'
```

Look closely at two tests:

- `any delivery order converges to the same session`: 300 random histories × 30 random orders with
  duplicates, compared with in-order delivery.
- `20 concurrent copies of one CDR produce exactly one accepted`.

**Mutation test it yourself:** in `SessionMerge.applyField`, change
`current == null -> !value.isNull` to `current == null -> false` and re-run `SessionMergeTest`. The
property test fails within a few rounds. That's how you know the test is worth something. Then
revert the change.

### Exercises

- Add a sanity bound: reject `last_updated` more than 5 minutes in the future. What attack or bug
  does this prevent?
- Merge `charging_periods` by appending periods instead of replacing the whole list.
- Mark a session as "billed" when its CDR arrives (`session_id` is on the CDR).

### Pitfalls

- `SELECT` then `INSERT` is a race. Let the constraint decide, and read the affected-row count.
- LWW trusts the **sender's** clock. A partner whose clock jumps backwards loses its own updates.
  Know this weakness and be ready to discuss it.

---

## 4. The chaos partner simulator

**Goal:** prove milestone 3 end to end, through real HTTP and real Postgres, against a partner that
misbehaves on purpose.

### Concepts

- **Ground truth**: generate the traffic and the expected final state from the same seeded random
  draws, so they can't drift apart.
- **Hostile delivery**: duplicates, a full shuffle (lots of PATCH-before-PUT), N concurrent senders
  (duplicates race each other), and **lost responses**, where the platform _did_ commit but the client
  retries anyway. That last one is the hardest kind of duplicate.
- **Retries with exponential backoff and full jitter**: synchronised retries create a thundering herd.

### Build (in `simulator/`, plain Kotlin with no framework)

1. `Scenario.kt`: per session, a PUT, 2–6 kWh PATCHes, a COMPLETED PATCH and a CDR. `BigDecimal`
   everywhere.
2. `ChaosSender.kt`: build the plan (add duplicates, shuffle), then deliver with a thread pool.
   Draw the lost-response decision on the main thread so the run is reproducible for a seed.
3. `Verifier.kt`: compares `/admin/billing/summary` and every `GET session` with the ground truth.
4. `Simulation.kt` and `Main.kt`: onboard → handshake → generate → deliver → verify, with flags and
   environment variables.
5. `app/src/test/.../ChaosReplayTest.kt`: runs the simulation against the Testcontainers-backed app
   and **asserts the chaos actually happened** (>50 duplicates, >20 lost responses) before it asserts
   the totals.

### Checkpoint 4

```bash
./gradlew :app:test --tests '*ChaosReplayTest*' -i | grep -A6 '=== ocpi-lite'
```

You should see `RESULT PASS` with the expected bill equal to the platform bill.

### Exercises

- Add a "slow partner" mode where some requests take 5 s. What happens to latency and to the
  connection pool?
- Add a clock-skew scenario: one message per session with `last_updated` in the past. Which result
  do you expect, and does the platform agree?

### Pitfalls (both found while building this)

- **Tests that only pass on port 8080.** Version URLs and `Link` headers are built from
  `ocpi.base-url`. When the test server moved to a random port, every handshake failed with
  `ConnectException`. Fix: pick a free port first and set **both** `micronaut.server.port` and
  `ocpi.base-url` (`support/IntegrationTest.kt`).
- **Callbacks need reachable names.** The platform calls the partner's `/versions` during the
  handshake. In Docker Compose, `docker compose run` doesn't register the service name unless you
  pass `--use-aliases`. In Kubernetes you need a Service in front of the Job's pod.

---

## 5. Observability

**Goal:** one dashboard that answers "is traffic flowing?", "are we protecting billing?" and "are
partners waiting?".

### Concepts

- **Business counters beat raw request counts.** `ocpi_cdrs_total{outcome="duplicate"}` is "double
  bills prevented"; `{outcome="conflict"}` must stay 0.
- **Cardinality**: every label value is a new time series. Tag by `outcome` and `method`, never by
  partner or session id.
- **Percentiles across pods**: publish histogram **buckets**, sum them across pods, then take
  `histogram_quantile`. Averaging per-pod p95s is mathematically wrong.

### Build

1. `metrics/OcpiMetrics.kt`: two counters, called by the controllers after the repository decides.
2. `application.yml`: enable the Prometheus registry, set `binders.web.server.histogram: true`, and
   make `/prometheus` non-sensitive.
3. `docker-compose.yml`: Postgres, app, Prometheus (`ops/prometheus/prometheus.yml`) and Grafana with
   **provisioning** (`ops/grafana/provisioning/…`), so the datasource and dashboard are code, not
   clicks.
4. `ops/grafana/dashboards/ocpi-lite.json`: 8 panels. The key queries:
   ```promql
   sum(rate(ocpi_sessions_started_total[1m])) * 60
   sum(increase(ocpi_cdrs_total{outcome="duplicate"}[$__range]))
   histogram_quantile(0.95, sum by (le, method, uri) (rate(http_server_requests_seconds_bucket{uri=~"/ocpi.*"}[1m])))
   ```
5. `MetricsTest.kt`: scrape, act, scrape again, and assert the **deltas**.

### Checkpoint 5

```bash
make demo            # then open http://localhost:3000/d/ocpi-lite
make traffic         # in another terminal, for live graphs
make screenshot      # writes docs/grafana-dashboard.png
```

### Pitfalls

- Headless Chrome screenshots of Grafana often capture panels still loading. Grafana's own
  **image renderer** service (`/render/d/...`) waits for queries to finish, which is why the Makefile
  uses it.
- A counter doesn't exist until its first increment. Use `or vector(0)` in panels that should show 0.

---

## 6. Docker, Helm and kind

**Goal:** the same service on a real (local) Kubernetes cluster, with the simulator proving
correctness across **two replicas**.

### Build

1. **Dockerfile** (multi-stage): a JDK stage builds the fat jar, with build scripts copied first so the
   dependency layer is cached. The runtime stage is a JRE running as non-root UID 10001 with
   `-XX:MaxRAMPercentage=75`. A second target builds the simulator image.
2. **Helm chart** (`deploy/helm/ocpi-lite`):
   - `deployment.yaml`: startup/readiness/liveness probes, `maxUnavailable: 0`, a read-only root
     filesystem (with a writable `/tmp`), and config checksums so pods restart when config changes.
   - a `wait-for-postgres` **initContainer** when the bundled Postgres is enabled,
   - `pdb.yaml`: `minAvailable: 1`,
   - `postgres.yaml`: a dev-only StatefulSet (in production, use a managed database via
     `externalDatabase`),
   - `simulator-job.yaml`: the chaos replay as a Job, plus a Service so the backend can call it back.
3. **kind**: `deploy/kind/cluster.yaml` maps NodePort 30080 to `localhost:8081`. Images are
   side-loaded with `kind load docker-image`, so no registry is needed.
4. **Argo CD (stretch)**: `deploy/argocd/application.yaml` points Argo CD at the chart in git, with
   automated sync, prune and self-heal.

### Checkpoint 6

```bash
make tools       # kind, helm, kubectl into .tools/
make kind-demo   # cluster → images → helm install → simulator Job → logs
curl -s localhost:8081/health
```

The Job's log ends with `RESULT PASS`. With two replicas behind a Service, duplicates of the same CDR
land on _different pods_, and the Postgres constraint still accepts exactly one.

### Pitfalls (all found while deploying this)

- **Crash loop at first deploy**: the app started before Postgres accepted connections, so Hikari
  failed and the pod restarted 4 times. Fix: the init container.
- **`pg_isready` printed `no attempt`**: the pod runs as UID 10001, which has no passwd entry, so
  libpq can't pick a default user name and never tries to connect. Fix: pass `-U <user>`.
- **macOS's GNU Make 3.81** ignores `export PATH := …` when it looks up commands. Use explicit
  variables (`$(KIND)`, `$(HELM)`, `$(KUBECTL)`).
- Two replicas both run Flyway at startup. That's safe, because Flyway takes a Postgres advisory
  lock. Your migrations still have to be **backward compatible** for rolling updates
  (expand/contract).

---

## 7. Where to go next

Ideas, roughly ordered by learning value:

1. **Alerting rules**: CDR conflicts > 0, p95 > 500 ms for 5 minutes, and a duplicate-ratio spike per
   partner.
2. **Queue-based ingestion** (Kafka or SQS) in front of CDR writes, keeping the same unique
   constraint at the sink. What happens to the duplicate rate on the dashboard?
3. **Outbound push**: when _our_ chargers change, PUT them to registered partners using token B and
   the endpoints stored during the handshake. Now you're the one who has to retry correctly.
4. **OCPI 2.1.1 support** side by side with 2.2.1.
5. **Tracing**: propagate `X-Correlation-ID` into OpenTelemetry spans.
6. **Argo CD for real**: install it into kind and point it at your fork.

### Self-check: can you explain…

- why the idempotency key is `(country_code, party_id, id)` and why it lives in a UNIQUE constraint?
- how a PATCH that arrives before its PUT ends up correct, and why locations and sessions handle it
  differently?
- why the CDR content hash ignores `last_updated`?
- why the merge needs a deterministic tie-break, and how the property test proves it?
- why p95 must be computed from summed histogram buckets?
- what would break if idempotency were checked in memory instead of in Postgres? (Hint: the kind run.)

If you can answer all six out loud in under a minute each, you understand this codebase.
