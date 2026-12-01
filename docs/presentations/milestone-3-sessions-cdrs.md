# ocpi-lite · Milestone 3: Idempotent Sessions & CDRs

---

## Idempotent Sessions & CDRs

Retried, duplicated or reordered messages must never bill twice or corrupt a session.

> Speaker notes: This is the ‘2% to 0%’ story applied to roaming. In a previous role you drove duplicate or erroneous charges down to zero; here the same discipline shows up as database constraints and a merge that is provably order-independent.

---

## The network will deliver every message wrong eventually

A CPO pushes Sessions (live, many updates) and CDRs (final bill) over HTTP. Timeouts and retries are normal operation.

- **RETRY · Timeout after commit**: We stored the CDR but the 200 got lost. The CPO retries, and a naive receiver bills twice.
- **DUPLICATE · Two senders, one message**: Queue redelivery or two workers race to send the same CDR at the same moment.
- **REORDER · PATCH overtakes PUT**: kWh=12 arrives before kWh=8, or a PATCH arrives before the session’s first PUT.

> Speaker notes: All three happen in production roaming. The fix is NOT to make the sender perfect: you can’t control partners. The receiver has to be correct whatever arrives.

---

## (country_code, party_id, id) and nothing else

- id alone isn’t unique: OCPI ids are only unique per party, and two CPOs can both send CDR 1
- Not a hash of the body: a re-serialised retry would then look like a new CDR
- Not a client-sent Idempotency-Key header: OCPI doesn’t have one, and the business key already identifies the object
- It’s a UNIQUE constraint in Postgres, not a check in Kotlin, so it holds across pods and races

> Speaker notes: This is the first question in the brief: why is the key what it is? Because it is the identity OCPI itself gives the object. Anything narrower collides between parties; anything wider (like including the content) makes retries look new.

---

## CDRs are immutable, so there are only three outcomes

- **1 · ACCEPTED · 201**: First time we see this key. Store it, add it to billing, and return a Location header.
- **2 · DUPLICATE · 200**: Same key, same canonical content. Reply success so the sender stops retrying. Bill nothing.
- **3 · CONFLICT · 409**: Same key, different content. Never overwrite a bill; corrections must be credit CDRs.

> Speaker notes: The duplicate reply is deliberately indistinguishable from success for the sender. If we answered with an error, a well-behaved CPO would keep retrying forever.

---

## The database decides who was first

- insertIgnore = INSERT … ON CONFLICT DO NOTHING. The affected-row count says whether we won.
- ✅ Exactly-once billing even with 20 concurrent copies (tested).
- ✅ No SELECT-then-INSERT race and no advisory locks.
- ⚠️ One extra SELECT on the duplicate path. That’s cheap, and it’s the rare path.

`cdrs/CdrRepository.kt`

```kotlin
fun insert(cdr: ValidCdr): CdrOutcome = db.tx {
    val hash = contentHash(cdr.document)
    val inserted = Cdrs.insertIgnore {
        it[countryCode] = cdr.key.countryCode
        it[partyId] = cdr.key.partyId
        it[cdrId] = cdr.key.cdrId
        it[contentHash] = hash
        // ... totals, dates, raw document ...
    }.insertedCount
    if (inserted == 1) return@tx CdrOutcome.ACCEPTED

    val stored = Cdrs.select(Cdrs.contentHash)
        .where { keyOp(cdr.key) }.single()[Cdrs.contentHash]
    if (stored == hash) CdrOutcome.DUPLICATE
    else CdrOutcome.CONFLICT
}
```

> Speaker notes: Compare with milestone 1’s token burn: same pattern. Make the database statement conditional and read the row count. It’s the most reliable concurrency primitive you have.

---

## Same CDR, different bytes, same hash

- Before hashing: sort object keys, normalise numbers (3.50 → 3.5), and drop last_updated.
- ✅ A sender that re-serialises the JSON or refreshes last_updated on retry still gets DUPLICATE.
- ⚠️ Real content changes in fields we don’t read still count as a conflict. That’s the safe direction.

`common/Canonical.kt`

```kotlin
fun normalize(node: JsonNode): JsonNode = when {
    node.isObject -> factory.objectNode().also { out ->
        node.properties().map { it.key }.sorted()
            .forEach { k -> out.set(k, normalize(node.get(k))) }
    }
    node.isArray -> factory.arrayNode()
        .also { out -> node.forEach { out.add(normalize(it)) } }
    node.isNumber -> factory.numberNode(
        node.decimalValue().stripTrailingZeros())
    else -> node
}

fun contentHash(document: JsonNode): String {
    val copy = document.deepCopy<JsonNode>()
    (copy as? ObjectNode)?.remove("last_updated")
    return Canonical.sha256(copy)
}
```

> Speaker notes: Why drop last_updated? Some CPOs regenerate the CDR when they retry, which stamps a new last_updated on an otherwise identical bill. Treating that as a conflict would page someone for nothing.

---

## Sessions are mutable, so we merge instead of dedupe

A session gets a PUT, then many PATCHes (kWh, status, cost). Any of them can arrive late, twice, or before the PUT.

- **STATE · Document + field clocks**: For each top-level field, store its value and the last_updated of the message that wrote it.
- **RULE · Per-field last-writer-wins**: A field changes only if the incoming message is newer than that field’s clock.
- **PUT · Full object = deletions too**: Fields a PUT omits are deleted as of its timestamp, unless something newer wrote them.

> Speaker notes: This is a last-writer-wins map, the simplest CRDT. Each field converges independently, so the whole document converges whatever order the messages arrive in.

---

## One field, last writer wins

- effective = this field’s clock, or the newest PUT if we don’t hold the field (it was deleted by that PUT).
- ✅ Commutative and idempotent: same messages in any order, with duplicates, give the same session.
- ✅ PATCH before PUT needs no extra table: it just waits in the state.
- ⚠️ Nested objects (charging_periods, cdr_token) are replaced whole, not merged.

`sessions/SessionMerge.kt`

```kotlin
private fun applyField(state: SessionState, field: String,
                       value: JsonNode, ts: Instant): Boolean {
    val current = state.versions[field]
    val effective = current ?: state.putFloor
    val wins = when {
        effective == null -> true
        ts.isAfter(effective) -> true
        ts.isBefore(effective) -> false
        current == null -> !value.isNull   // tie vs deletion
        else -> Canonical.string(value) >  // tie vs value
                Canonical.string(state.doc.get(field))
    }
    if (!wins) return false
    state.doc.set<JsonNode>(field, value)
    state.versions[field] = ts
    return true
}
```

> Speaker notes: The tie-break matters. Without it, two messages with the same last_updated but different values would leave whichever arrived last, which depends on order. The property test proved that by failing when I broke this rule on purpose.

---

## Read–merge–write under a row lock

- Merging happens in Kotlin, so concurrent writers to the same session must take turns.
- ✅ insertIgnore guarantees the row exists, so two first messages can’t both create it.
- ✅ FOR UPDATE serialises writers per session only; other sessions run in parallel.
- ⚠️ A hot session serialises its writers. Fine: one charger produces about one update every few seconds.

`sessions/SessionRepository.kt`

```kotlin
private fun mutate(key: SessionKey,
                   merge: (SessionState) -> Result) = db.tx {
    Sessions.insertIgnore {                 // ensure row exists
        it[countryCode] = key.countryCode
        // ... empty document, empty clocks ...
    }
    val row = Sessions.selectAll().where { keyOp(key) }
        .forUpdate().single()               // per-session lock
    val state = toState(row)
    val wasComplete = state.complete
    if (merge(state).changedFields == 0) return@tx NO_CHANGE
    Sessions.update({ Sessions.id eq row[Sessions.id] }) {
        it[document] = state.doc
        it[fieldVersions] = clocks(state.versions)
    }
    if (!wasComplete && state.complete) CREATED else UPDATED
}
```

> Speaker notes: The status and kwh columns are projections of the JSON document, kept so they can be queried and indexed. The document plus the field clocks are the source of truth.

---

## 9,000 shuffled deliveries, one answer

- 300 random histories × 30 random orders, with random duplicates, and timestamps squeezed into 6 seconds to force ties.
- ✅ It has teeth: breaking the tie-break rule fails it at round 4.
- ⚠️ Random, not exhaustive. The fixed seed keeps it deterministic in CI.

`test/.../SessionMergeTest.kt`

```kotlin
@Test
fun `any delivery order converges to the same session`() {
    val random = Random(42)
    repeat(300) { round ->
        val messages = randomHistory(random)
        val expected = replay(messages.sortedBy { it.ts })
        repeat(30) {
            val delivered = (messages + messages.filter {
                random.nextInt(3) == 0 }).shuffled(random)
            assertThat(replay(delivered))
                .describedAs("round $round, order $delivered")
                .isEqualTo(expected)
        }
    }
}
```

> Speaker notes: Ground truth is in-order delivery. Every other order, with any duplicates, must match it exactly. Mutation testing (breaking the code on purpose) is how you know a test is worth something.

---

## Choices made in this milestone

| Decision                         | Why                                              | Cost                                      |
| -------------------------------- | ------------------------------------------------ | ----------------------------------------- |
| UNIQUE constraint as the dedupe  | Works across pods and races; no distributed lock | Postgres is in the hot path of every CDR  |
| Hash excludes last_updated       | Regenerated retries still dedupe                 | A changed last_updated alone is invisible |
| 409 on conflicting CDR           | Never silently rewrite a bill                    | Needs a human or a credit-CDR flow        |
| LWW per top-level field          | Order-independent, provable, small               | Nested fields aren’t merged individually  |
| Buffer PATCH-before-PUT in place | No lost kWh, no extra table                      | Partial rows exist until the PUT arrives  |

> Speaker notes: LWW relies on the sender’s clock. If a CPO’s clock jumps backwards, its new updates lose. That’s the honest weakness. The mitigation is a sanity bound: reject last_updated far in the future, and alert on clock skew per partner.

---

## 18 new tests, 38 in total, all green

**38 / 38**

- Same CDR twice → billed once · 20 concurrent copies → exactly one 201
- Reordered keys, 3.50 vs 3.5 and a fresh last_updated → still a duplicate
- Same id with a different cost → 409, and billing is unchanged
- PATCH before PUT → buffered, and survives the PUT · stale PATCH → ignored
- 64 shuffled concurrent PATCHes → final kWh is the newest

> Speaker notes: The concurrency tests go through the real HTTP stack and real Postgres, not mocks. That’s what proves the UNIQUE constraint and the row lock actually do their job.

---

## Questions you should expect

**Q: Why is the idempotency key what it is?**  
It’s the identity OCPI gives the object. id alone collides across parties; including the body would make retries look new.

**Q: How do you handle a PATCH arriving before its PUT?**  
Its fields are stored with their timestamps. When the PUT arrives, each field keeps whichever write is newer. Order doesn’t matter.

**Q: What would change at production's scale?**  
Partition by party, move CDR ingestion behind a queue with the same constraint as the sink, bound clock skew, and reconcile billing daily against partner totals.

> Speaker notes: Bring the ‘2% to 0%’ story here: the same idea of making correctness structural rather than relying on careful callers.
