# ocpi-lite

A small but production-shaped **OCPI 2.2.1** backend for an EV charge point operator (CPO), built on
the stack uses: **Kotlin · Micronaut 4 · Exposed · PostgreSQL · Flyway · Testcontainers ·
Docker · Helm · Prometheus/Grafana**.

Its centrepiece is **idempotent ingestion of Sessions and CDRs**. Retried, duplicated or reordered
messages from a roaming partner never bill twice and never move a session backwards. A chaos
simulator proves this end to end: on Kubernetes, with 2 replicas, it made 2,949 deliveries
(630 duplicates, 252 lost responses) and the bill came out exactly right.

![Grafana dashboard](docs/grafana-dashboard.png)

---

## Run it

```bash
make demo          # Postgres + backend + Prometheus + Grafana, then a chaotic partner replay
```

Expected output (abridged):

```
unique messages  679 (100 sessions, 100 CDRs)
delivery         attempts=981 retries=90 duplicates=212 lostResponses=90 failures=0 ...
expected bill    {DKK=1392.91, EUR=523.62}  energy=1814.701 kWh  cdrs=100
platform bill    {DKK=1392.91, EUR=523.62}  energy=1814.701 kWh  cdrs=100
RESULT           PASS: totals match exactly despite duplicates, retries and reordering
```

Then open Grafana at http://localhost:3000/d/ocpi-lite. Other targets:

| Command                        | What it does                                                                 |
| ------------------------------ | ---------------------------------------------------------------------------- |
| `make test`                    | 41 tests: unit, property and Testcontainers integration tests (needs Docker) |
| `make traffic`                 | Steady simulator traffic for the dashboard (Ctrl-C to stop)                  |
| `make screenshot`              | Re-render `docs/grafana-dashboard.png` with Grafana's server-side renderer   |
| `make tools`                   | Download kind, helm and kubectl into `.tools/` (no global installs)          |
| `make kind-demo`               | kind cluster → load images → Helm install → simulator Job → print verdict    |
| `make down` / `make kind-down` | Clean up                                                                     |

Requirements: JDK 21 (the Gradle toolchain can download it), Docker, and GNU Make.

## What it implements

| Module           | Interface                   | Endpoints                                                                                                       |
| ---------------- | --------------------------- | --------------------------------------------------------------------------------------------------------------- |
| Versions         | both                        | `GET /ocpi/versions`, `GET /ocpi/2.2.1`                                                                         |
| Credentials      | both                        | `GET/POST/PUT/DELETE /ocpi/2.2.1/credentials` (token A → B → C handshake)                                       |
| Locations        | Sender (our chargers)       | `GET /ocpi/cpo/2.2.1/locations[/{id}]`: offset/limit, `date_from/date_to`, `Link` + `X-Total-Count` + `X-Limit` |
| Locations        | Receiver (partner chargers) | `GET/PUT/PATCH /ocpi/emsp/2.2.1/locations/{cc}/{party}/{loc}[/{evse}[/{connector}]]`                            |
| Sessions         | Receiver                    | `GET/PUT/PATCH /ocpi/emsp/2.2.1/sessions/{cc}/{party}/{id}`                                                     |
| CDRs             | Receiver                    | `POST /ocpi/emsp/2.2.1/cdrs`, `GET …/cdrs/{cc}/{party}/{id}`                                                    |
| Admin (not OCPI) | internal                    | `POST /admin/partners` (mints token A), `GET /admin/billing/summary`                                            |

Every `/ocpi/**` request goes through one auth filter (`Authorization: Token <base64>`; raw 2.1.1-style
tokens are accepted too). Partners can only write objects under the `country_code/party_id` they
registered during the handshake.

## Design choices

### Why the idempotency key is `(country_code, party_id, id)`

That triple is the identity OCPI itself gives every Session and CDR. `id` alone is only unique _per
party_, so two CPOs can both send CDR `1`. Adding anything else, such as a hash of the body, would make
a re-serialised retry look like a new CDR. The key is a **`UNIQUE` constraint in Postgres**, not a
check in Kotlin, so it holds across pods and concurrent requests. The kind run proves this: duplicates
landed on different replicas and exactly one was accepted.

CDRs are immutable, so a POST has exactly three outcomes:

| Outcome   | When                             | Response                                                         |
| --------- | -------------------------------- | ---------------------------------------------------------------- |
| ACCEPTED  | first time we see the key        | `201`, `Location` header, billed                                 |
| DUPLICATE | same key, same canonical content | `200`, status 1000, so the sender stops retrying; billed nothing |
| CONFLICT  | same key, different content      | `409`; never overwrite a bill, corrections must be credit CDRs   |

"Same content" is a SHA-256 of **canonical JSON**: sorted keys, normalised numbers (`3.50 == 3.5`),
and `last_updated` excluded, because some CPOs regenerate a CDR with a fresh timestamp when they retry.
The insert is a single `INSERT … ON CONFLICT DO NOTHING`, and its row count tells us who won. There is
no select-then-insert race (`CdrRepository.insert`).

### How a PATCH arriving before its PUT is handled

It depends on what a lost update costs:

- **Locations**: rejected with `404 / 2003 Unknown Location`. The CPO responds by sending the full
  object with PUT. A briefly stale EVSE status is cheap, and this keeps the receiver stateless.
- **Sessions**: accepted and **merged order-independently**. Each session stores its document plus a
  per-field clock (the `last_updated` of the message that last wrote each top-level field). A message
  only overwrites a field if it is newer than that field's clock. A PUT is the whole object, so fields
  it omits are deleted as of its timestamp unless something newer wrote them. Ties are broken
  deterministically. This is a last-writer-wins map, the simplest CRDT: the same set of messages in
  **any** order, with any duplicates, gives the same session. A PATCH that arrives first simply waits
  in the state, and `GET` returns 404 until the first PUT completes the object
  (`SessionMerge.kt`). A property test replays 300 random histories in 30 random orders each, and it
  fails if the tie-break rule is broken on purpose.

Writes to one session are serialised with `INSERT … ON CONFLICT DO NOTHING` followed by
`SELECT … FOR UPDATE`. Other sessions proceed in parallel.

### Smaller decisions

- **Flyway owns the schema**; the Exposed table objects only mirror it (no `SchemaUtils.create`).
- **Token A is burned atomically**: `UPDATE … WHERE revoked_at IS NULL`, and exactly 1 updated row wins.
- **No DB transaction is held during the partner callback** in the handshake.
- **Inbound tokens are stored as SHA-256 hashes.** The outbound token B is plaintext because we send
  it; at scale it should be encrypted with a KMS key.
- **Blocking JDBC on JDK 21 virtual threads** (`@ExecuteOn(BLOCKING)`) instead of a reactive stack.
- **Metrics with bounded cardinality**: outcome and method tags, no partner tag. p95 latency comes
  from histogram buckets, so it is correct across pods.

### What I'd change at production's scale

- **Ingestion**: put a queue in front of CDR and session writes to absorb partner retry storms. The
  sink keeps the same unique constraint, so idempotency doesn't move. Partition by party.
- **Clock skew**: last-writer-wins trusts the sender's `last_updated`. Reject timestamps far in the
  future and alert on skew per partner.
- **Billing reconciliation**: a daily job comparing our CDR totals with the partner's.
- **Protocol**: run 2.1.1 alongside 2.2.1, use keyset cursors behind the opaque `Link` URL, keep the
  raw JSON so new OCPI fields don't need migrations, and cache token lookups.
- **Ops**: managed Postgres, Argo CD per environment (`deploy/argocd/application.yaml` is included),
  HPA, separate readiness from liveness, and alerts on CDR conflicts, p95 and duplicate-ratio spikes.

## Layout

```
app/                     Micronaut service
  src/main/kotlin/io/ocpilite/
    auth/                token filter, admin filter, token hashing
    credentials/         handshake (service, controller, outbound client)
    versions/            version discovery
    locations/           sender + receiver controllers, repository
    sessions/            SessionMerge (LWW map), repository, controller
    cdrs/                idempotent insert, controller
    metrics/             business counters
  src/main/resources/db/migration/   Flyway V1..V3
  src/test/kotlin/…      41 tests (Testcontainers Postgres 16)
simulator/               plain-Kotlin chaos partner (CLI + library)
ops/                     Prometheus config, Grafana provisioning + dashboard JSON
deploy/                  kind cluster, Helm chart, Argo CD Application
docs/presentations/      one write-up per milestone: code, reasoning, pros/cons
TUTORIAL.md              build it yourself, milestone by milestone
```

## Built with Claude Code

This project was built in pair-programming sessions with Claude Code. Every design decision is
explained in `docs/presentations/` and `TUTORIAL.md`, including the bugs the tests caught along the
way. The aim is that every line can be explained and defended.
