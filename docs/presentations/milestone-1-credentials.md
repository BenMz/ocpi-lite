# ocpi-lite · Milestone 1: Versions, Credentials & Token Auth

---

## Versions, Credentials & Token Auth

How two roaming platforms meet, swap tokens, and authenticate every request after that.

> Speaker notes: This milestone is the foundation. Nothing else in OCPI works until the two platforms have done the credentials handshake, and every later endpoint relies on the auth filter built here.

---

## Two strangers need to trust each other’s API

A CPO (owns chargers) and an eMSP (owns drivers) roam with each other. Before any data flows, each side must learn where the other lives and get a token to call it.

- **VERSIONS · Where are you?**: GET /ocpi/versions lists supported versions. GET /ocpi/2.2.1 lists each module’s URL and role.
- **CREDENTIALS · Swap tokens**: Token A (bootstrap) → partner sends token B → we return token C. A is burned.
- **AUTH FILTER · Every request**: Authorization: Token <base64>. Decides who the caller is and what they may reach.

> Speaker notes: Explain the CPO/eMSP split: Companies do both, which is why our versions endpoint lists us as both a locations SENDER (we publish our chargers) and RECEIVER of locations, sessions and CDRs from partners.

---

## Token A → B → C, in four steps

- **1 · Out of band**: Our admin API mints a one-time token A and emails it to the partner.
- **2 · Partner calls us**: With A: GET versions, then POST /credentials with {token B, their versions URL, roles}.
- **3 · We call them back**: We GET their versions URL with token B. If that fails: 3001, and A stays valid.
- **4 · We answer**: In one DB transaction: burn A, store B and roles, issue C, then return {token C, our URL}.

> Speaker notes: From now on they call us with C and we call them with B. The callback in step 3 matters: it proves the partner gave us a working token and URL before we commit anything.

---

## Versions: the platform’s table of contents

- Partners never hard-code our module URLs: they discover them here.
- We advertise two roles: CPO sender for our own chargers, eMSP-style receiver for partner pushes.
- ✅ URLs come from config (ocpi.base-url), so the same build works in Docker, kind and prod.
- ⚠️ Only 2.2.1 is supported. A real platform also serves 2.1.1 for older partners.

`versions/VersionsController.kt`

```kotlin
@Controller("/ocpi")
class VersionsController(private val config: OcpiConfig) {

    @Get("/versions")
    fun versions() = OcpiResponse.ok(
        listOf(Version("2.2.1", config.moduleUrl("2.2.1"))))

    @Get("/2.2.1")
    fun details() = OcpiResponse.ok(VersionDetails("2.2.1",
        listOf(
      Endpoint("credentials", "SENDER", url("2.2.1/credentials")),
      Endpoint("locations", "SENDER", url("cpo/.../locations")),
      Endpoint("locations", "RECEIVER", url("emsp/…/locations")),
      Endpoint("sessions", "RECEIVER", url("emsp/.../sessions")),
      Endpoint("cdrs", "RECEIVER", url("emsp/2.2.1/cdrs")),
        )))
}
```

> Speaker notes: Code is lightly abridged for the slide: url() stands for config.moduleUrl(). Mention the OcpiResponse envelope: every OCPI body has data, status_code, status_message and timestamp. The HTTP status says whether transport worked; status_code says whether the business operation did.

---

## Register: network first, transaction second

- Calling the partner back happens BEFORE we open a DB transaction.
- ✅ No DB connection is held during slow partner I/O, so the Hikari pool can’t be drained by a slow partner.
- ✅ A failed callback changes nothing: token A still works for a retry.
- ⚠️ Two concurrent POSTs both make the callback. Only one wins the burn (next slide).

`credentials/CredentialsService.kt`

```kotlin
fun register(caller: AuthenticatedPartner, theirs: Credentials)
        : Credentials {
    if (caller.tokenKind != TokenKind.A) {
        throw OcpiException(METHOD_NOT_ALLOWED, CLIENT_ERROR,
            "Already registered: use PUT to update") }
    // network I/O happens BEFORE opening a DB transaction
    val registration = learnAbout(theirs)
    val tokenC = partners.completeRegistration(
        caller.partnerId, caller.tokenHash, registration)
    return ours(tokenC)
}
private fun learnAbout(theirs: Credentials): Registration {
    validate(theirs)        // country_code [A-Z]{2}, ...
    val details = client.fetchVersionDetails(
        theirs.url, theirs.token)          // uses token B
    return Registration(theirs.token, theirs.url, ...)
}
```

> Speaker notes: Point out the 405 when a partner who already has token C tries POST again. That’s straight from the spec: use PUT to update credentials.

---

## Burning token A exactly once

- The UPDATE only matches while revoked_at IS NULL, so its row count is the lock.
- ✅ Two racing POSTs: Postgres row locking lets one UPDATE hit 1 row; the other hits 0 and gets 405.
- ✅ No SELECT-then-UPDATE race and no explicit lock.
- ⚠️ Relies on READ COMMITTED re-checking the WHERE after the lock is released (true in Postgres).

`partners/PartnerRepository.kt`

```kotlin
fun completeRegistration(partnerId: Long, tokenAHash: String,
                         reg: Registration): String = db.tx {
    val now = OffsetDateTime.now()
    val burned = PartnerTokens.update({
        (PartnerTokens.tokenHash eq tokenAHash) and
            PartnerTokens.revokedAt.isNull()
    }) { it[revokedAt] = now }
    if (burned != 1) {
        throw OcpiException(METHOD_NOT_ALLOWED, CLIENT_ERROR,
            "Token A already used")
    }
    saveRegistration(partnerId, reg, now) // roles, token B, URLs
    Tokens.generate().also {
        insertToken(partnerId, it, TokenKind.C, now)
    }
}
```

> Speaker notes: This is the pattern we reuse in milestone 3: let the database decide the winner with one conditional statement and read the affected-row count, rather than check-then-act in application code.

---

## One filter guards all /ocpi routes

- Who you are comes from the token. What you may touch is checked later, against your registered roles.
- ✅ Token A is fenced to the handshake routes only.
- ✅ @ExecuteOn(BLOCKING) moves the JDBC lookup off the Netty event loop.
- ⚠️ One DB read per request. At scale, add a short-TTL cache that is evicted on PUT or DELETE /credentials.

`auth/OcpiAuthFilter.kt`

```kotlin
@ServerFilter("/ocpi/**")
class OcpiAuthFilter(private val partners: PartnerRepository) {
    @RequestFilter
    @ExecuteOn(TaskExecutors.BLOCKING)
    fun authenticate(request: HttpRequest<*>): HttpResponse<*>? {
        val candidates = Tokens.candidatesFromHeader(
            request.headers.get(HttpHeaders.AUTHORIZATION))
        val partner = partners.authenticate(candidates)
            ?: return error(UNAUTHORIZED, "Invalid token")
        if (partner.tokenKind == TokenKind.A &&
            !allowedWithRegistrationToken(request)) {
            return error(UNAUTHORIZED, "Handshake only")
        }
        request.setAttribute(ATTRIBUTE, partner)
        return null   // null = continue down the chain
    }
}
```

> Speaker notes: Controllers receive the caller with @RequestAttribute. The same filter class also has a @ResponseFilter that echoes X-Request-ID and X-Correlation-ID, which OCPI asks for so both sides can trace a call.

---

## Hash what we issue, tolerate what we receive

- Tokens we issue (A, C) are stored only as SHA-256 hashes.
- The 2.2.1 spec Base64-encodes the token; many 2.1.1 clients send it raw. We try both.
- ✅ A leaked DB dump contains no usable inbound credentials.
- ⚠️ Token B (outbound) must be stored as plaintext because we send it. In prod, encrypt it with a KMS key.
- ⚠️ Accepting raw tokens is lenient; it can be made a per-partner flag.

`auth/Tokens.kt`

```kotlin
fun generate(): String = Base64.getUrlEncoder()
    .withoutPadding()
    .encodeToString(ByteArray(32).also(random::nextBytes))

fun hash(token: String): String = sha256Hex(token)

fun candidatesFromHeader(header: String?): List<String> {
    if (header == null || !header.startsWith("Token "))
        return emptyList()
    val raw = header.removePrefix("Token ").trim()
    val decoded = runCatching { base64Decode(raw) }
        .getOrNull()
        ?.takeIf { s -> s.all { it.code in 0x21..0x7e } }
    return listOfNotNull(decoded, raw).distinct()
}
```

> Speaker notes: SHA-256 without a salt is fine here because tokens carry 256 bits of randomness, so there is no dictionary to attack. Passwords are different: they need a slow hash like bcrypt or argon2. That is a good thing to say out loud in the interview.

---

## Flyway owns the schema, Exposed just reads it

- Migrations are plain SQL, versioned and reviewed like code. The Exposed table objects only mirror them.
- ✅ The unique index on (country_code, party_id, role) stops a partner from claiming another’s party.
- ⚠️ Two sources of truth (SQL and Kotlin objects). Tests catch drift because they run real migrations.

`db/migration/V1__partners_and_tokens.sql`

```sql
CREATE TABLE partner_roles (
    partner_id   BIGINT NOT NULL REFERENCES partners (id)
                 ON DELETE CASCADE,
    country_code VARCHAR(2) NOT NULL,
    party_id     VARCHAR(3) NOT NULL,
    role         TEXT NOT NULL,
    PRIMARY KEY (partner_id, country_code, party_id, role)
);
CREATE UNIQUE INDEX partner_roles_party_role_uk
    ON partner_roles (country_code, party_id, role);
CREATE TABLE partner_tokens (
    token_hash VARCHAR(64) PRIMARY KEY,  -- SHA-256 hex
    partner_id BIGINT NOT NULL REFERENCES partners (id),
    kind       CHAR(1) NOT NULL CHECK (kind IN ('A', 'C')),
    revoked_at TIMESTAMPTZ
);
```

> Speaker notes: Why not SchemaUtils.create? In production you want reviewed, ordered, irreversible migrations that run on boot, and a schema history table that tells you exactly which version every environment is on.

---

## Choices made in this milestone

| Decision                              | Why                                                           | Cost                                                      |
| ------------------------------------- | ------------------------------------------------------------- | --------------------------------------------------------- |
| Jackson databind over Micronaut Serde | Global SNAKE_CASE + JsonNode trees (needed for merging in M3) | Reflection at runtime; Serde is compile-time              |
| JDK HttpClient for partner calls      | Partner URLs are only known at runtime; explicit timeouts     | Bypasses Micronaut client metrics and tracing             |
| @ExecuteOn(BLOCKING) + JDBC           | Simple blocking code; virtual threads on JDK 21               | Not reactive; fine until thousands of concurrent requests |
| Hash inbound tokens                   | A DB leak leaks no usable tokens                              | Can’t show a token again (GET echoes the presented one)   |
| Admin API with a shared secret        | Onboarding needs some operator entry point                    | One secret; real system: SSO / mTLS                       |

> Speaker notes: Expect follow-up questions on any of these rows. The honest answer for each is: this is what I chose for a small codebase, and this is when I’d change it.

---

## 9 integration tests, real Postgres in Docker

**9 / 9 green**

- No token or a bad token → 401, OCPI status 2000
- Token A reaches versions only; business modules → 401
- Full handshake: we call the partner back with B; A is burned; C works
- POST again with C → 405 · PUT rotates C · DELETE revokes
- Unreachable partner → 3001 and token A survives · stolen party → 2001

> Speaker notes: The tests boot the real Micronaut app on a random port against a Testcontainers Postgres 16. The partner side of the handshake is the simulator’s PartnerPlatform, a tiny JDK HttpServer. The same code becomes the full partner simulator in milestone 4.

---

## Questions you should expect

**Q: Why three tokens instead of one?**  
A is a one-time bootstrap you can send over email. C and B are long-lived and directional: you can rotate or revoke one side without touching the other.

**Q: What happens if the callback with token B fails?**  
We answer 3001 and commit nothing. Token A stays valid, so the partner fixes their URL and retries.

**Q: How would this change at production's scale?**  
Cache token lookups, encrypt token B with KMS, add audit logs for credential changes, and run 2.1.1 and 2.2.1 side by side.

> Speaker notes: Practise answering these out loud in under 30 seconds each.
