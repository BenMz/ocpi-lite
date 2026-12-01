# ocpi-lite · Milestone 2: Locations, Pagination & Flyway

---

## Locations, Pagination & Flyway

Publishing our chargers, receiving partners’ chargers, and keeping both correct when updates arrive out of order.

> Speaker notes: Locations are the catalogue of OCPI: where chargers are, which EVSEs they have, and which connectors each EVSE has. Everything a driver’s app shows on a map comes from this module.

---

## One module, two interfaces

OCPI splits every module into a Sender (owner of the data) and a Receiver (keeps a copy). We implement both.

- **SENDER · CPO · Partners pull our chargers**: GET /ocpi/cpo/2.2.1/locations, paginated with offset/limit, date_from/date_to and a Link header.
- **RECEIVER · eMSP · Partners push theirs**: PUT/PATCH/GET on /{cc}/{party}/{location}[/{evse}[/{connector}]]. Only for parties the caller owns.
- **BOTH · Correct under reordering**: Every write carries last_updated. An older write never overwrites a newer one.

> Speaker notes: The ownership check uses the roles stored in milestone 1. A partner registered as NL/SIM can only write under /NL/SIM/. That is the authorization half of auth.

---

## A relational tree with business keys

- Each level has a surrogate BIGSERIAL id, plus a UNIQUE business key from OCPI.
- ✅ ON DELETE CASCADE: removing a location cleans up its EVSEs and connectors.
- ✅ The (cc, party, last_updated, id) index serves the sender’s ORDER BY directly.
- ⚠️ Only a subset of OCPI fields is modelled; the rest are dropped. Production would also keep the raw JSON.

`db/migration/V2__locations.sql`

```sql
CREATE TABLE locations (
    id           BIGSERIAL PRIMARY KEY,
    country_code VARCHAR(2)  NOT NULL,
    party_id     VARCHAR(3)  NOT NULL,
    location_id  VARCHAR(36) NOT NULL,
    ...
    last_updated TIMESTAMPTZ NOT NULL,
    CONSTRAINT locations_business_key
        UNIQUE (country_code, party_id, location_id));
CREATE INDEX locations_party_updated_idx
    ON locations (country_code, party_id, last_updated, id);

CREATE TABLE evses (
    id          BIGSERIAL PRIMARY KEY,
    location_pk BIGINT NOT NULL REFERENCES locations (id)
                ON DELETE CASCADE,
    uid VARCHAR(36) NOT NULL, ... UNIQUE (location_pk, uid));
```

> Speaker notes: Column sizes come straight from the OCPI spec: address is string(45), latitude string(10), and so on. Matching them means bad partner data fails loudly at the DB instead of being silently truncated later.

---

## The stale check lives inside the SQL

- Exposed’s upsert becomes INSERT … ON CONFLICT (business key) DO UPDATE … WHERE last_updated <= :new.
- ✅ One atomic statement: no SELECT-then-UPDATE race and no lock held.
- ✅ insertedCount = 0 tells us the write was stale.
- ⚠️ Equal timestamps re-apply (last write wins on ties). That’s fine because the payload is the same object.

`locations/LocationRepository.kt`

```kotlin
fun putLocation(loc: Location): WriteOutcome = db.tx {
    val ts = loc.lastUpdated.utc()
    val applied = Locations.upsert(
        Locations.countryCode, Locations.partyId,
        Locations.locationId,
        where = { Locations.lastUpdated lessEq ts },
    ) {
        it[name] = loc.name
        // ... every column ...
        it[lastUpdated] = ts
    }.insertedCount > 0
    if (!applied) return@tx WriteOutcome.STALE_IGNORED
    // A PUT is the full object: its EVSE list replaces ours
    loc.evses.forEach { upsertEvseRow(pk, it) }
    Evses.deleteWhere { (locationPk eq pk) and (uid notInList u) }
}
```

> Speaker notes: Postgres reports 0 affected rows when ON CONFLICT DO UPDATE’s WHERE is false. That row count is the whole stale-detection mechanism. Stale writes still get status 1000, because the sender did nothing wrong: it is just late.

---

## PATCH: lock the row, compare, apply only what’s sent

- A PATCH is partial, so there’s nothing to upsert: read the row FOR UPDATE, then decide.
- ✅ SELECT … FOR UPDATE serialises concurrent PATCHes on the same EVSE.
- ✅ touchLocation keeps the parent’s last_updated ≥ the child’s, as OCPI requires.
- ⚠️ Field mapping is hand-written per level. That’s more code, but it’s explicit and greppable.

`locations/LocationRepository.kt`

```kotlin
fun patchEvse(key: LocationKey, evseUid: String,
              patch: JsonNode) = db.tx {
    val ts = requireLastUpdated(patch)        // else 2001
    val locPk = findLocationPk(key) ?: throw notFound(...)
    val row = Evses.selectAll()
        .where { (locationPk eq locPk) and (uid eq evseUid) }
        .forUpdate().firstOrNull() ?: throw notFound(...)
    if (ts.isBefore(row[Evses.lastUpdated].toInstant()))
        return@tx WriteOutcome.STALE_IGNORED
    Evses.update({ Evses.id eq row[Evses.id] }) {
        patch.textOrNull("status")?.let { v -> it[status] = v }
        patch.textOrNull("evse_id")?.let { v -> it[evseId] = v }
        it[lastUpdated] = ts.utc()
    }
    touchLocation(locPk, ts)
    WriteOutcome.UPDATED
}
```

> Speaker notes: The PATCH body is taken as a raw JsonNode, not a data class, because we need to know which fields were actually sent. With a data class a missing field and an explicit null look the same.

---

## PATCH for an object we’ve never seen?

- **A · Reject: 404 / 2003**: What we do for locations. The CPO sees the error and sends the full object with PUT. Simple and stateless.
- **B · Buffer the PATCH**: Store it and apply it when the PUT arrives. More state, but no lost update.
- **C · Create a partial row**: Make a placeholder from the PATCH. Breaks NOT NULL columns, and GET would return half an object.
- **→ · Our rule**: Locations: A, because a lost EVSE status heals at the next update. Sessions (M3): B, because money is involved.

> Speaker notes: This is one of the interview questions in the brief. The answer isn’t one strategy everywhere: it depends on what a lost update costs. A wrong EVSE status for a few seconds is cheap. A lost kWh update on a session is a billing error.

---

## Sender GET: the server owns the next URL

- The client follows Link: <…>; rel="next" until it is gone. It never builds URLs itself.
- ✅ The server can lower limit (X-Limit) to protect itself.
- ✅ date_from / date_to let partners sync only what changed since their last pull.
- ⚠️ Offset paging can skip or repeat rows if data changes mid-scan. Ordering by (last_updated, id) limits the damage.

`locations/LocationsSenderController.kt`

```kotlin
val lim = (limit ?: config.maxPageSize)
    .coerceIn(1, config.maxPageSize)
val page = repo.page(config.countryCode, config.partyId,
    from, to, off, lim, publishedOnly = true)

val response = HttpResponse.ok(OcpiResponse.ok(page.items))
    .header("X-Total-Count", page.total.toString())
    .header("X-Limit", lim.toString())

if (off + page.items.size < page.total) {
    response.header("Link",
        "<${nextUrl(from, to, off + lim, lim)}>; rel=\"next\"")
}
return response
```

> Speaker notes: The Link URL is built from ocpi.base-url, not from the incoming Host header. Behind a load balancer or ingress, the Host header is often an internal name the partner can’t reach.

---

## Three queries per page, not 1 + N + N×M

- Load the page of locations, then ALL their EVSEs with one IN query, then ALL those connectors with one more.
- ✅ The query count is constant whatever the page size: 100 locations × 4 EVSEs is still 3 queries.
- ⚠️ Assembly happens in memory (groupBy). That’s fine at 100 per page; huge pages would need streaming.

`locations/LocationRepository.kt`

```kotlin
private fun assemble(rows: List<ResultRow>): List<Location> {
    val locPks = rows.map { it[Locations.id].value }
    val evseRows = Evses.selectAll()
        .where { Evses.locationPk inList locPks }.toList()
    val connectorsByEvse = Connectors.selectAll()
        .where { Connectors.evsePk inList evsePks(evseRows) }
        .groupBy({ it[Connectors.evsePk].value }, ::toConnector)
    val evsesByLocation = evseRows
        .groupBy({ it[Evses.locationPk].value }) {
            toEvse(it, connectorsByEvse[it[Evses.id].value]
                .orEmpty())
        }
    return rows.map {
        toLocation(it, evsesByLocation[it[Locations.id].value]
            .orEmpty())
    }
}
```

> Speaker notes: This is the classic ORM N+1 problem, avoided by hand. Exposed’s DSL (as opposed to its DAO layer) makes every query visible, so you can count them just by reading the code.

---

## Choices made in this milestone

| Decision                              | Why                                                | Cost                                                 |
| ------------------------------------- | -------------------------------------------------- | ---------------------------------------------------- |
| Relational tables, not one JSONB blob | Query EVSEs by status, index by party, FK cascades | Every new OCPI field needs a migration               |
| Offset pagination (spec)              | It’s what OCPI clients expect                      | Keyset paging is more stable under concurrent writes |
| Stale check in upsert WHERE           | Atomic, no lock, one round trip                    | Equal timestamps re-apply                            |
| Reject PATCH-before-PUT               | Stateless; the sender heals it with a PUT          | Brief inconsistency until the PUT                    |
| Exposed DSL, not DAO                  | Explicit SQL and no hidden lazy loads              | More mapping code by hand                            |

> Speaker notes: On keyset pagination: OCPI mandates offset/limit, but nothing stops the server from encoding a keyset cursor into the Link URL, because clients must treat it as opaque. That’s a good “at scale” answer.

---

## 11 new tests, 20 in total, all green

**20 / 20**

- PUT a tree and GET it back · an older PUT that arrives late is ignored
- PATCH an EVSE bumps the location’s last_updated · a stale PATCH is ignored
- PATCH-before-PUT → 404/2003 · PATCH without last_updated → 2001
- Another party’s location → 403 · body/URL id mismatch → 2001
- 25 locations, limit 10 → pages of 10/10/5 via Link · limit capped in X-Limit

> Speaker notes: A test caught a fixture bug while building this. The fixture gave the EVSE an older last_updated than its location, so a ‘stale’ PATCH was really a tie. Worth telling: the tests check the real timestamp rules, not just HTTP codes.

---

## Questions you should expect

**Q: How do you handle a PATCH arriving before its PUT?**  
For locations we reject it with 2003 and the CPO re-sends with PUT. For sessions we buffer it, because there a lost update is lost money (milestone 3).

**Q: Why not just trust arrival order?**  
HTTP retries, multiple sender threads and queues all reorder messages. last_updated is the only clock both sides agree on.

**Q: What would you change at production's scale?**  
Keyset cursors in Link, push-based delta sync, cached GET pages, and keeping the raw JSON so new fields don’t need migrations.

> Speaker notes: Tie each answer back to a test you can point to.
