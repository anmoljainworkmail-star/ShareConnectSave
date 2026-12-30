# Review Follow-ups

Non-blocking findings surfaced during `/review-task` on an `APPROVED_WITH_MINOR_ISSUES`
verdict. These do not persist on their own — each entry names the downstream task(s)
whose implementation or ticket should pick it up.

## From T023 (GPS Discovery Query)

1. **Self-match risk if a user ever has two simultaneously-active scan sessions.**
   `scan_sessions` has no unique constraint on `user_id WHERE ended_at IS NULL` (only a
   non-unique index — see `V001__discovery_service_initial_schema.sql`), and
   `ScanSessionServiceImpl.startScan` never checks for an existing active session before
   inserting a new row. `ScanQueryServiceImpl.findNearby` excludes the caller only by
   session id (`candidateSessionId.equals(callerSessionId)`), never by
   `candidateSession.getUserId().equals(callerUserId)`. If a client double-fires
   `POST /scan/start` (double-tap, retry-after-timeout), the user's *other* active session
   has identical location/destination/departure-time and passes every filter — the user
   would see themselves as a "nearby match."
   Fix options: enforce single-active-session-per-user at write time (unique filtered
   index or a check in `startScan`), and/or add an explicit `userId`-based exclusion
   predicate in `findNearby` as defense-in-depth regardless of the upstream fix.
   Affects: T022, T023.

2. **`stopScan`'s Redis mutations execute inside the still-open SQL transaction and are
   not rolled back if the SQL commit later fails.** `ScanSessionServiceImpl.stopScan` runs
   the Redis `DELETE`/`SREM` calls under the same `@Transactional` boundary that holds the
   SQL pessimistic lock, but Redis has no visibility into that transaction — if the SQL
   commit fails after the Redis calls already succeeded, the session row rolls back to
   "active" in SQL while its Redis keys (`scan:active_sessions` membership,
   location/gender/women_only keys) are already gone. Low-probability (all the Redis ops
   are idempotent, so a client retry heals it), but a real correctness gap: until retried,
   the session is a "ghost active" row invisible to `/scan/nearby` but still billed active
   in SQL.
   Fix: move the Redis mutations to run only after the SQL transaction actually commits
   (e.g. `@TransactionalEventListener(phase = AFTER_COMMIT)`), or centralize as part of
   the Redis consolidation work.
   Affects: T022, T026.

3. **Manual DTO construction instead of MapStruct.** `UserServiceClientImpl.getUserCard`
   hand-builds `UserCardResponse` from `PublicUserProfileResponse` field-by-field rather
   than using a MapStruct mapper, which the `java-spring-boot` skill states should always
   be used for DTO translation ("never write mappers by hand"). Low risk at 4 fields plus
   one computed value, but worth converting before this shape gets copy-pasted again.
   Affects: T023, T024 (BLE resolve endpoint is documented to reuse this same
   client/DTO shape).

4. **The `destination` geography column + spatial index (T006/T022) are unused by
   `ScanQueryServiceImpl.findNearby`, and using them isn't a free win.** T006's migration
   comment states the spatial index exists so "find travelers heading near point X" avoids
   an O(n) `geography::STDistance()` scan per row. But `findNearby`'s two geographic filters
   don't map onto what that index accelerates:
   - The radius filter compares LIVE position to LIVE position — this can never use the
     `destination` geography column, because live GPS is Redis-only by T022's own Location
     Privacy rule (never persisted to SQL, not even in a TTL'd row). No query rewrite fixes
     this; the data the index would need is deliberately never in SQL.
   - The route-overlap filter computes *bearing* (direction from the caller's live position
     toward each destination) — a directional question, not a "how far apart are two points"
     question, so `STDistance` doesn't answer it either. Bearing math has to stay in the app.
   - The one place the index COULD help: pre-filtering candidates by destination-to-destination
     proximity before the radius-narrowed `findAllById` call (see `ScanQueryServiceImpl` —
     candidates are now narrowed by live-position radius via Redis BEFORE the SQL fetch, so
     any destination-based pre-filter would need to compose with that, not replace it). But this is
     a real correctness tradeoff, not a pure optimization — two travelers heading the same
     direction can have destinations far apart (one going further down the same road) and
     still deserve a high bearing-overlap score. A destination-distance pre-filter with too
     tight a threshold would silently exclude real matches; too generous a threshold barely
     prunes anything, defeating the point.
   **Decision (made after this ticket shipped): keep the column and index, unused, for now.**
   Two reasons: (a) it remains a live option for the destination-proximity pre-filter above —
   not yet decided whether to build it, or what threshold would avoid excluding real
   same-direction-but-farther-apart matches; (b) this project's explicit purpose is learning
   these concepts, and a correctly-built, if currently-idle, SQL Server spatial index is a
   real worked example worth keeping visible rather than optimizing away. Documented in
   `ScanSession.java`'s entity comment rather than in `V001__discovery_service_initial_schema.sql`
   itself — that migration is Flyway-checksummed and, per this project's own convention,
   never edited after it may have shipped; if the pre-filter is ever built or the column is
   ever dropped for good, do it via a new migration, not by editing V001.
   Affects: T023, T026 (Redis Caching Layer — already touches this query path's caching,
   natural place to revisit the enumeration/pre-filter strategy together, if ever revisited).

## From T025 (Kafka Consumer: user.verified + trust.score.updated)

1. **TOCTOU race between the caller's eligibility check and session creation in
   `startScan`.** `ScanSessionServiceImpl.startScan` reads
   `eligibilityCacheService.isEligible(userId)` once at the top (the new guard clause),
   then proceeds to create the SQL row and Redis memberships. If a `trust.score.updated`
   suspension for that same user arrives on the Kafka consumer thread between that read
   and the writes, the now-suspended user still gets a session created — the check-then-act
   gap is unguarded by any lock across the Redis read and the SQL/Redis writes. Bounded
   exposure: the created session immediately fails every subsequent per-candidate
   eligibility check in `findNearby` (`ScanQueryServiceImpl.java:203`), so the window is
   "briefly held an active session," not "permanently visible to others." Consistent with
   every other cache-aside consistency gap already accepted in this codebase; not a
   blocker, but worth a defense-in-depth re-check if session-creation-under-race ever
   becomes an actual incident.
   Affects: T026 (Redis Caching Layer — same query-path consistency territory).

2. **`startScan` still has no existing-active-session guard (duplicate of the T023
   follow-up #1 self-match issue, re-confirmed present).** Two concurrent
   `POST /scan/start` calls from the same user create two `ScanSession` rows, both added
   to `scan:active_sessions` — pre-existing, out of T025's scope, not introduced or
   worsened by the new eligibility guard.
   Affects: T022, T023 (see existing entry under "From T023" for full detail — tracked
   there, referenced here for completeness since it surfaced again during this re-review).

3. **No unit tests exist yet for `UserVerifiedEventListener`,
   `TrustScoreUpdatedEventListener`, or the new `startScan` eligibility guard.** The only
   test file in discovery-service is the placeholder `DiscoveryServiceApplicationTests.java`.
   Recommend at minimum a duplicate-delivery (idempotency) test per listener and a
   suspended-caller-gets-403 test for the guard before this ships further.
   Affects: T026, T027 (natural points to introduce the service's first real test
   coverage alongside other discovery-service work).

## From T026 (Redis Caching Layer)

1. **`scan:{id}:gender` / `scan:{id}:women_only` still read/written via raw `RedisTemplate`
   in `ScanSessionServiceImpl.java` and `ScanQueryServiceImpl.java`, outside
   `DiscoveryCacheService`'s consolidation.** These two keys aren't in the ticket's own key
   table, and this leaves the "one class owns every Redis key" guarantee slightly
   incomplete — a future key-format or TTL change to either key has two places to check
   instead of one. Fix: fold into `DiscoveryCacheService` as
   `cacheSessionGender()`/`getSessionGender()`/`cacheWomenOnlyFlag()`/`isWomenOnly()`/
   `removeSessionIdentity()`, same "no TTL, explicit delete" shape as `scan:active_sessions`.
   Affects: T022, T023 (own the current call sites).

2. **TTL property names deviate from the ticket's suggested naming.** Ticket spec suggested
   `cache.ttls.session-location` etc.; implementation uses
   `discovery.cache.session-location-ttl-seconds` etc. under the existing `discovery.*`
   Options-pattern root. Functionally equivalent, consistently documented, no action needed
   unless a future ticket wants literal alignment with ticket text.
   Affects: none currently — cosmetic only.

3. **`log.warn(..., ex.toString())` in `DiscoveryCacheService.getProfile`/`getBlocklist`
   could surface an upstream response-body fragment in a log line** (server-side log only,
   not an HTTP response — no active leak today). Consider
   `ex.getClass().getSimpleName() + ": " + ex.getMessage()` for tighter control, matching
   the caution already applied to Kafka payload logging elsewhere in this service.
   Affects: whichever future ticket first hardens logging across discovery-service (no
   specific task ID yet in PROGRESS.md).

4. **No unit tests for `DiscoveryCacheService`'s hit/miss/failure branches.** Not a
   regression (no test precedent exists elsewhere in this service either), but this class
   has the most meaningful conditional logic added by this ticket and would benefit from
   Mockito coverage of the `getProfile`/`getBlocklist` cache-hit, cache-miss-success, and
   cache-miss-failure paths.
   Affects: T027 (next discovery-service ticket — natural point to introduce the service's
   first real test coverage, per the existing T025 follow-up #3 on the same gap).

5. **`TrustScoreUpdatedEventListener` has no path to re-add a user to `scan:eligible_users`
   after a suspension is later lifted** (`requestLimit` recovering above 0). Pre-existing
   from T025, unchanged by this refactor — re-confirmed present while reviewing this
   listener's cache-service integration.
   Affects: T025's original scope area — flag for whichever future ticket revisits trust
   score recalculation / eligibility gating in discovery-service.

## From T028 (Discovery Service Docker Image)

1. **Manifest's stated root cause for the `docker images` (~450MB) vs. actual image size
   (~152MB) gap is wrong.** `.claude/manifests/T028.json` attributes the discrepancy to a
   "Docker Desktop containerd image-store virtual-size reporting quirk with multi-stage
   BuildKit builds" and specifically implies BuildKit attestation/SBOM metadata as the
   mechanism. Reviewer rebuilt with `--provenance=false --sbom=false` and the `docker
   images` number was unchanged (still ~450MB), while `docker inspect --format {{.Size}}`
   and `docker save` both independently corroborated ~152MB — so the top-line conclusion
   ("trust `docker inspect`, not `docker images`, for this image") is correct and
   reproducible, but the specific *mechanism* named (BuildKit attestation) is not what's
   actually happening; the real cause is an unconfirmed containerd-snapshotter display
   quirk (`docker info` shows `driver-type: io.containerd.snapshotter.v1` active on this
   machine). Whoever writes the size-budget check for the remaining Java services should
   use `docker inspect .Size` (or `docker save` size) as the authoritative metric, not
   `docker images`, and should also be aware `docker history`'s summed layer size comes to
   ~298MB uncompressed — only ~2MB under the 300MB budget — so an uncompressed-size-based
   check could flip pass/fail depending on which metric is used.
   Affects: T034, T046, T055, T061 (remaining Java service Docker Image tickets — all will
   hit the same `docker images` display quirk and need the same inspect-based verification
   approach).

2. **`SPRING_PROFILES_ACTIVE=docker` is set for connection-service, rating-service,
   report-service, and admin-service in `docker-compose.override.yml`, but none of those
   services' `application.yml` files have been confirmed to define a `docker` profile
   document** — the exact same latent bug T028 discovered and fixed for discovery-service
   (activating a nonexistent Spring profile silently no-ops, so `SPRING_DATASOURCE_USERNAME`/
   `PASSWORD` never bind from the `dev`/`prod`-only placeholders, and the app connects to
   SQL Server with an empty username — error 18456). discovery-service was fixed by adding
   explicit `SPRING_DATASOURCE_USERNAME=sa` / `SPRING_DATASOURCE_PASSWORD=${SA_PASSWORD:?...}`
   env vars directly in the override file, bypassing the profile system entirely via Spring's
   relaxed env-var binding. The other four services will hit this the moment they get a
   Dockerfile and are run for the first time, unless fixed proactively.
   Affects: T034 (Connection Service Docker Image — next in line, will hit this first),
   T046 (Rating Service Docker Image), T055 (Report Service Docker Image), T061 (Admin
   Service Docker Image).

## From T027 (Resilience4j Circuit Breaker (User Service calls))

1. **`getBlocklist` fails open (returns an empty list) during a User Service outage,
   meaning a previously-blocked user can reappear in someone's discovery radar for the
   duration of the outage.** `DiscoveryCacheService.getBlocklist`'s catch block returns
   `List.of()` uncached rather than degrading to a cached blocklist the way `getProfile`
   degrades to a cached-or-placeholder profile. Given CLAUDE.md treats blocking as safety
   infrastructure alongside women-only mode and trust-score suspension, this is a
   product-safety trade-off, not just a technical fallback shape, and should be a
   conscious sign-off rather than an emergent side effect of "keep the endpoint from
   500ing."
   Affects: whichever future ticket first implements User Service's `/blocks` controller
   (no task ID yet in PROGRESS.md/SPECS.md — the endpoint doesn't exist yet, per
   `UserServiceClientImpl`'s own "Known limitation" comment), and T028 (Discovery Service
   Docker Image — flag for tech-lead sign-off before this phase closes).

2. **Stale/contradictory comment in `DiscoveryCacheService.getBlocklist`.** The doc
   comment directly above the method claims "Caching the empty result for the full TTL is
   deliberate too," but the actual `catch` block does not call `cacheBlocklist` — it
   returns `List.of()` uncached, matching the WARN log line's own "(fail-open, not
   cached)" wording two lines below. The comment teaches the wrong lesson to the next
   reader in a project whose explicit convention is comments-explain-the-pattern.
   Affects: T028 (cheap enough to fix directly whenever this file is next touched).

3. **`permitted-number-of-calls-in-half-open-state` left at Resilience4j's default (10)
   rather than tuned to "one cautious probe."** The ticket's own plain-English
   explanation describes half-open as letting through one trial call to check recovery,
   but `application.yml`'s `resilience4j.circuitbreaker.instances.userService` block
   doesn't set this property, so up to 10 calls are actually permitted through before the
   breaker decides to re-close or re-open. Functionally still satisfies the literal
   acceptance criterion ("the next call attempts a real request"), but the configured
   behavior doesn't match what this ticket teaches about half-open.
   Affects: T027 itself (cheap one-line config fix next time this file is touched), or
   whichever future ticket does a circuit-breaker tuning/hardening pass.

4. **No `slow-call-duration-threshold` (or explicit WebClient response timeout)
   configured.** Failure-rate counting alone doesn't trip the breaker on a *hanging* (not
   erroring) User Service — only genuine exceptions count as failures today. This
   partially undercuts the ticket's own stated goal ("stop hammering a struggling
   dependency") for the slow-but-not-down case, distinct from the down case this ticket
   does handle correctly.
   Affects: no specific future task yet in PROGRESS.md/SPECS.md — flag for whichever
   ticket next does a resilience/timeout hardening pass across discovery-service's
   WebClient calls.

5. **`DiscoveryCacheService.degradedProfile`'s own Redis read is unguarded** — a
   simultaneous Redis outage during the fallback path (circuit open or User Service call
   failed, AND Redis unreachable at the same moment) throws uncaught up through
   `getProfile`/`findNearby` to whatever the controller does with an unhandled exception.
   Low real-world likelihood in practice (`findNearby` already depends on Redis earlier
   for session location/active-sessions/eligibility, so a genuine Redis outage would
   already fail the request before reaching this point), but the "always returns
   something useful" promise this ticket makes has an unguarded seam here.
   Affects: no specific future task yet in PROGRESS.md/SPECS.md — flag for a future
   Redis-resilience ticket if discovery-service ever gets its own circuit breaker/retry
   layer around Redis itself.

## From T029 (Spring Boot Setup + DB Schema)

1. **`ConnectionRequest.status` has no `@Builder.Default`, so a future create-flow that
   forgets `.status(...)` will INSERT an explicit `NULL` instead of falling back to the
   DB's `DEFAULT 'PENDING'`.** Hibernate lists every mapped, non-`insertable=false` column
   in its generated INSERT using whatever the Java field currently holds — `null` included
   — so the column's own `DEFAULT 'PENDING'` (V001) never gets a chance to fire once
   Hibernate is involved. Fix: `@Builder.Default private ConnectionStatus status =
   ConnectionStatus.PENDING;` on `ConnectionRequest.java`, added when the first
   `.save()` call is written.
   Affects: T030 (Request Lifecycle Endpoints — first ticket to actually construct and
   persist a `ConnectionRequest`).

2. **`ConnectionServiceApplicationTests.contextLoads()` has no `@ActiveProfiles` and
   `application.yml` only defines `spring.datasource.url` inside the `dev`/`prod` profile
   documents**, so a bare `mvn test` with no `SPRING_PROFILES_ACTIVE` set and no env vars
   exported will likely fail with "Failed to configure a DataSource: 'url' attribute is
   not specified." Inherited unchanged from `discovery-service`'s T021 template (same gap
   confirmed there) — not new to this ticket, but worth fixing once real tests exist.
   Affects: T081 (Unit Tests: Java Services — natural point to give every Java service's
   placeholder test a working `@ActiveProfiles`/test-profile setup).

## From T024 (BLE Token Generation)

1. **`MissingRequestHeaderException` on a missing `X-User-Id` returns a raw 500, not a
   clean 400.** The shared `GlobalExceptionHandler` (shared-java-lib) only has handlers for
   `MethodArgumentNotValidException` (body validation) and a catch-all `Exception` (→
   `500 INTERNAL_ERROR`). Every endpoint in every Java service that reads `X-User-Id` via
   `@RequestHeader` — without a default — falls through to the catch-all if the gateway
   somehow forwards a request without it (this ticket's own `POST /scan/ble/token` and
   `POST /scan/ble/resolve` both do; so does `ScanController`). Confirmed during T024 review:
   the same gap was already present for `/scan/ble/token`, cycle 1 flagged it as
   pre-existing, and cycle 2 confirmed `/scan/ble/resolve` (made to require the header by
   this ticket's own block-list fix) hits the identical path. Fix: add
   `@ExceptionHandler(MissingRequestHeaderException.class)` to `GlobalExceptionHandler`
   returning `400 VALIDATION_ERROR`, once, in the shared library — not per-service.
   Affects: T091 (next ticket to touch shared-java-lib directly), and any future Java
   service controller reading trusted identity headers (T029, T041, T051, T056).

2. **No self-exclusion check in BLE resolve.** Unlike GPS discovery (`ScanQueryServiceImpl`
   excludes the caller's own session id before returning candidates), `BleTokenServiceImpl
   .resolveTokens` has no code path preventing a user from resolving a BLE token they
   themselves issued — if a client somehow collected its own broadcast, the service would
   return the caller's own profile card. Noted as a cosmetic observation, not a security
   defect (a user's own profile isn't sensitive to themselves), but worth a guard clause
   if this ever surfaces as a confusing UI case (a user "discovering" themselves).
   Affects: T065 (BLE Mode, Angular — the frontend ticket most likely to actually notice
   and need to handle this if it happens).

### From T024 v2 rework (client-derived rotating seed redesign)

3. **`BleSeedResponse` is a Java record, so it gets an auto-generated `toString()` that
   includes the raw seed value.** Unlike `BleSeed` (the JPA entity, correctly annotated
   `@Getter`-only — no `@Data`, so no auto `toString()`), the response DTO has no such
   guard, and a record's default `toString()` prints every field's value. Nothing in the
   codebase calls `.toString()` on it today (no request/response logging filter exists in
   this service), so there's no active leak — but it's a landmine: the first debug log,
   actuator httptrace-style filter, or logging library (e.g. logbook) added later will
   print the seed verbatim. Fix: override `toString()` on `BleSeedResponse` to redact the
   seed field, matching the caution already correctly applied to the entity.
   Affects: T024 itself (cheap enough to just fix directly next time this file is
   touched), and any future ticket that adds request/response logging to any Java service.

4. **`ble.seed.hmac-secret` (env var `BLE_TOKEN_HMAC_SECRET`) is a required startup
   property with no actual effect on token derivation.** This is intentional and
   Tech-Lead-approved (the client only ever holds the seed, never a server config value,
   so using this as part of the HMAC key would make client and server permanently unable
   to agree) — documented in code comments in `BleProperties.java` and `application.yml`.
   The gap: an SRE managing env vars in production will see a variable literally named
   `BLE_TOKEN_HMAC_SECRET`, reasonably assume it's load-bearing security material, and may
   rotate/manage it as such for zero actual effect — the in-code comment explaining this
   is invisible from a `.env`/Helm-values file. Fix: add a one-time startup log
   (`log.warn`/`log.info`) noting the property is bound but not used in derivation.
   Affects: whichever future ticket first adds real ops/deployment tooling for Discovery
   Service (no specific task ID yet in PROGRESS.md — likely bundled with T028, Discovery
   Service Docker Image, or a future ops-hardening pass).

5. **Expired-seed filtering happens in Java after the SQL fetch, not at the SQL level.**
   `BleTokenServiceImpl`'s candidate-seed lookup (`bleSeedRepository.findByUserIdIn`) has
   no `expires_at` predicate — an expired seed is still fetched across the wire, then
   filtered out in a Java stream before any HMAC comparison. Functionally correct (an
   expired seed can never match), purely a minor efficiency note. Fix: add a
   `findByUserIdInAndExpiresAtAfter(List<Long>, Instant)` derived query method instead.
   Affects: T024 itself if ever revisited, or T026 (Redis Caching Layer — same "query path
   efficiency" territory as its own scope).

6. **Broadcast-value comparison uses plain `String.equals`, not constant-time comparison.**
   A theoretical timing side-channel on the HMAC-derived value comparison in
   `BleTokenServiceImpl`'s resolve loop. Not called out by the ticket, and consistent with
   v1's own exact-match approach — flagged for awareness, not because it's currently
   considered in-scope for this feature's threat model (an attacker would need to measure
   sub-millisecond server response timing over a network to exploit it, against a value
   that already changes every 5 minutes). Fix, if ever prioritized: decode both sides to
   bytes and compare via `MessageDigest.isEqual`.
   Affects: no specific future task — revisit only if this service's threat model is
   ever formally reassessed (e.g. alongside T027, Resilience4j Circuit Breaker's own
   hardening pass).

## From T032 (Kafka Producer: connection.accepted + connection.expired)

1. **Two comments still describe the pre-fix eventId-minting location, now factually wrong
   (comment-only, zero runtime impact).** During review, cycle 1 found the outbox row's `id`
   was minted independently (`UUID.randomUUID()` inside `OutboxServiceImpl.publish`) from the
   `event_id` already baked into the JSON payload by the caller — fixed in cycle 2 by changing
   `IOutboxService.publish` to accept an `eventId` parameter and having `OutboxServiceImpl` do
   `UUID.fromString(eventId)` instead of minting its own. Two comments were never updated to
   match: `OutboxEvent.java` (~lines 45-50) and
   `V004__outbox_partition_key_and_relay.sql` (~lines 22-31) both still say
   "`OutboxServiceImpl.publish` mints this id with `UUID.randomUUID()`" — it no longer does;
   `ConnectionServiceImpl` mints it now, at each of its three `outboxService.publish(...)` call
   sites, and just passes the string through. A reader trusting these comments would look in
   the wrong class to understand where the idempotency key actually originates — exactly the
   confusion the cycle-2 fix was meant to resolve.
   Fix: reword both comments to name `ConnectionServiceImpl` as the minting site and
   `OutboxServiceImpl.publish` as the conversion site only.
   Affects: T091, T093 (Phase 14, shared-java-lib outbox module — the next work to touch this
   exact mechanism and the most likely place someone copies this class as a reference).

## From T031 (Request TTL Expiry Job)

1. **AC2 ("`connection.expired` event published per expired request") is only verifiable
   at the outbox-table level right now — `OutboxRelay`, the component that actually reads
   the `outbox` table and calls Kafka, does not exist anywhere in the codebase yet.** T031's
   own ticket text asserts it "reuses the existing `OutboxRelay` (from T029/shared outbox
   wiring)," but that relay is T032's deliverable, and T032 is still `status: draft`. T031's
   code correctly writes the `connection.expired` outbox row inside the same `@Transactional`
   boundary as the status transition (matching the Outbox Pattern exactly), so this is a
   ticket-sequencing/documentation gap, not a defect in T031 itself — but until T032 ships,
   every expired connection's outbox row will sit at `status = 'PENDING'` forever, and
   Notification Service will never receive a single `connection.expired` event no matter how
   many requests expire.
   Affects: T032 (Kafka Producer: connection.accepted + connection.expired — must actually
   build `OutboxRelay` for this event to ever reach Kafka; also worth correcting T031.md's
   text once T032 lands, so it no longer claims a relay that didn't exist yet at implementation
   time).

## From T031 design discussion (outage-window event staleness) — surfaced in conversation, not `/review-task`

1. **If Kafka is down long enough for a connection's 10-minute TTL to elapse, the outbox
   relay will eventually replay `connection.requested` for a connection that has already
   moved to `EXPIRED` in Connection Service's own database by the time Notification Service
   processes it.** Walked through end-to-end: `createConnection` writes the
   `connection.requested` outbox row (`ConnectionServiceImpl.java:139`); if Kafka is still
   down 10 minutes later, the scheduler's `expireConnectionRequest` writes the
   `connection.expired` outbox row (`ConnectionServiceImpl.java:314-319`) for the same
   connection; both sit `PENDING` until Kafka recovers, then `OutboxRelay` (T032) publishes
   both, back to back. This is expected, safe behavior, not a bug — the outbox pattern
   promises an event is a true historical fact, never that it's still current — but it is
   only *safe* (rather than *confusing*) if two things hold: (a) the consumer never assumes
   the event describes the present tense, only treats it as "this happened" and lets its own
   action re-validate current state before mutating anything, and (b) same-connection events
   stay in order across a replay, which requires every producer to key Kafka messages by
   `connection_id`, not leave the key null/random.
   Resolution: T032's ticket already specifies partition key = `connection_id` for both
   topics (`.claude/tickets/T032.md` lines 22, 38, 69) and oldest-first outbox draining
   (line 63) — the ordering half was already correctly scoped before this discussion, no
   change needed there. Added a new "Event staleness after an outage" section to the
   `kafka-outbox` skill file explaining the concept generally, and added an explicit note +
   acceptance criterion to T049's spec in SPECS.md (Kafka Consumers, notification-service)
   stating the consumer must notify from the event payload alone — no synchronous
   re-validation call back to Connection Service — since the recipient's own next action
   (opening the request) already hits Connection Service directly and sees the real,
   current status.
   Affects: T049 (Kafka Consumers, notification-service) — ticket not yet created; when
   `/phase 8` generates `T049.md`, confirm this note carried over from SPECS.md.

## From T033 (Kafka Consumer: trust.score.updated — request limit cache)

1. **`InMemoryRequestLimitCache` is per-JVM, so in any deployment with more than one
   `connection-service` replica, only the pod owning a user's Kafka partition ever sees
   their updated `request_limit` — every other pod keeps serving `DEFAULT_REQUEST_LIMIT`
   for that user indefinitely.** This is ticket-mandated (T033 explicitly specified a local
   in-memory map), not an implementer deviation, and `IRequestLimitCache`'s interface
   already makes a future Redis-backed implementation a drop-in swap with zero caller
   changes (same shape as Discovery Service's own Redis-backed handling of the identical
   `trust.score.updated` event in `DiscoveryCacheService.cacheTrustMetadata`). Only
   breaks once `connection-service` scales beyond one instance — holds correctly in the
   current single-instance `docker-up` dev/QA environment.
   Affects: whichever future ticket first introduces multi-replica deployment or scaling
   for connection-service (no specific task ID yet in PROGRESS.md/SPECS.md) — recommend a
   dedicated "Redis-backed IRequestLimitCache" follow-up ticket at that point.

2. **`TrustScoreUpdatedConsumer` guards `request_limit` for `null` but not for a negative
   value.** A malformed/buggy producer publishing `request_limit: -1` is accepted and
   cached as-is; functionally fails closed (user is always throttled) rather than
   crashing, but it's an unvalidated boundary. Fix: add a guard clause alongside the
   existing null check.
   Affects: T033 itself (cheap fix next time this file is touched).

3. **The missing-required-field guard logs the entire parsed event object (`log.error(...,
   event)`), inconsistent with the "never log raw payload" discipline the JSON-parse-failure
   branch two lines above explicitly follows.** No sensitive field exists on this event
   today, so no active leak, but `TrustScoreUpdatedEvent`'s own `@JsonIgnoreProperties` already
   anticipates the schema growing new fields later. Fix: log only `event.eventId()`
   (or similarly redacted) there, matching the branch above it.
   Affects: T033 itself (cheap fix next time this file is touched).

## From T034 (Connection Service Docker Image)

1. **Ticket's own acceptance-criteria checkbox is unchecked despite `status: done`.**
   `.claude/tickets/T034.md:37` still shows `- [ ] docker compose up connection-service
   starts and health passes` even though the ticket frontmatter says `status: done` and
   `.claude/manifests/T034.json` records the criterion as PASS. Cosmetic self-consistency
   gap only — anyone auditing `.claude/tickets/` without cross-referencing the manifest
   would see an unchecked box on a "done" ticket.
   Affects: T034 itself (check the box next time this file is touched).

2. **No `docker` Spring profile document exists in any Java service's `application.yml`
   (confirmed again for connection-service, matching discovery-service's T028 precedent)
   — the fix correctly works around this via OS-env-var overrides in
   `docker-compose.override.yml`, but nothing in the codebase documents *why* a profile
   named `docker` is activated when it matches zero profile documents.** A future engineer
   could reasonably "clean up" the override env vars thinking a real `docker` profile
   handles datasource credentials, reintroducing the exact SQL error 18456 bug T028 and
   T034 both fixed.
   Affects: T046 (Rating Service Docker Image), T055 (Report Service Docker Image), T061
   (Admin Service Docker Image) — same latent gap will recur for each; consider a one-line
   comment in each service's `application.yml` near the `dev`/`prod` markers, or a shared
   note in the `docker-compose` skill file, explaining the env-var-override workaround so
   it isn't mistaken for dead config.

## From T030 (Request Lifecycle Endpoints) — surfaced in design discussion, not `/review-task`

1. **`createConnection` only checks the requester's active-connection status, not the
   recipient's — a request to an already-busy recipient is accepted and silently wastes
   one of the requester's limited `request_limit` slots.** `ConnectionServiceImpl
   .createConnection`'s Guard 2 (`ConnectionServiceImpl.java:105`) queries
   `findByStatusAndEitherParty(ACCEPTED, requesterId)` only; nothing checks whether
   `dto.recipientId()` already has an ACCEPTED connection elsewhere. That request persists
   as PENDING, but `acceptConnection`'s Guard 3 (`ConnectionServiceImpl.java:169-175`)
   checks BOTH parties, so it can never actually be accepted while the recipient stays
   busy — it just occupies one of the requester's limited outbound slots until it expires
   (and T031, the TTL expiry job that would even clear it, doesn't exist yet either). Fix
   direction discussed: reject at creation time with a `RECIPIENT_UNAVAILABLE`-style 409,
   symmetric with the existing requester-side check — or, better, keep already-connected
   users out of the requestable pool entirely via finding #2 below.
   Affects: no specific future task yet in PROGRESS.md/SPECS.md — natural candidates are a
   future Connection Service hardening ticket, or Discovery Service's candidate-filtering
   logic (T023/T026 already own the `status = "Looking for companion"` filter).

2. **Entering an ACCEPTED connection never flips a user's discovery status to "Not
   available," so Discovery Service keeps surfacing already-connected users as
   requestable.** REQUIREMENTS.md §3 documents status flipping automatically on scan
   start/exit, but nothing flips it on `connection.accepted`. If Discovery excluded
   already-connected users the way it excludes blocked/suspended ones, finding #1 above
   would largely disappear upstream instead of needing a Connection Service-side rejection.
   Affects: no specific future task yet — candidate for whichever ticket next revisits
   Discovery Service's candidate-filtering predicates (T023/T026's territory), paired with
   T032/T038 (the tickets that actually produce/consume `connection.accepted`).

3. **No way for a user to leave an ACCEPTED connection early if they're unhappy with the
   match — only mutual "Met Successfully" or the 2-hour chat timeout ends one.**
   `ConnectionStatus` (`ConnectionStatus.java`) only defines `PENDING/ACCEPTED/DECLINED
   /EXPIRED` — no `CANCELLED` or equivalent early-exit state, even though the enum's own
   comment notes adding one is meant to be a simple data change. Until this exists, a
   recipient who'd rather switch to a better-matched incoming request has no supported
   path to free themselves up.
   Affects: no specific future task yet — candidate for T037 (Chat Lifecycle) if
   chat-closing ever needs a corresponding connection-side status transition, or a
   dedicated future ticket if SPECS.md gains a "cancel connection" requirement.

## From T043 (Trust Score Algorithm)

1. **Missing null-guard on `RatingSnapshot.tags()` — `TrustScoreCalculator.ratingValue()`
   throws an uncaught `NullPointerException` for the whole calculation if any single
   rating's tag list is `null` rather than empty.** `TrustScoreCalculator` only has an
   existing test proving an *empty* tag list is treated as neutral
   (`emptyTagListOnARatingIsNeutralNotNegative`) — there is no equivalent coverage or guard
   for `tags() == null`. Today nothing in the codebase can actually construct a `null`-tags
   `RatingSnapshot` (the type doesn't exist outside this ticket's own tests yet), so this is
   latent, not yet reachable. It becomes reachable the moment T044's `RatingService` writes
   the mapper that deserializes `Rating.tags` (a raw `NVARCHAR(MAX)` JSON string) into
   `List<RatingTag>` and builds the real `RatingSnapshot` list — if that mapper ever returns
   `null` for a malformed/legacy JSON row (instead of `List.of()`), one bad historical rating
   would poison that user's entire trust-score recalculation with an unhandled exception
   instead of a usable score.
   Fix: either null-coalesce in `RatingSnapshot`'s compact constructor (`tags = tags == null
   ? List.of() : tags;`) or guard at the top of `ratingValue()` — the compact-constructor
   fix is stronger since it makes the invariant hold for every future caller, not just this
   one call site.
   Affects: T044 (Kafka Consumer + Producer — the ticket that writes the `Rating` →
   `RatingSnapshot` mapping and is the first real caller of `TrustScoreCalculator.calculate()`).

## From T037 (Chat Lifecycle (Open / Auto-close))

1. **TOCTOU race lets the 2-hour auto-close poller close a room that is mid-way through
   its 5-minute "met successfully" grace period, recording the wrong `closed_reason`.**
   `ChatAutoCloseHostedService.PollOnceAsync` (`HostedServices/ChatAutoCloseHostedService.cs:89-95`)
   selects stale rooms via `FindOpenRoomsOlderThanAsync` (filtered on `Status == Open`), but
   by the time it calls `CloseChatRoomService.CloseRoomAsync` for a given room, both
   participants may have since confirmed "met" and `ChatLifecycleService` may have already
   flipped that same room to `CLOSING` via `TransitionToClosingAsync`. Neither
   `CloseChatRoomService.CloseRoomAsync`'s in-code guard (`CloseChatRoomService.cs:51`,
   checks `Status == Closed` only) nor `ChatRoomRepository.CloseRoomAsync`'s Mongo filter
   (`ChatRoomRepository.cs:116`, `Status != Closed`) is strict enough to exclude `CLOSING` —
   so the poller's write succeeds, finalizing the room with `closed_reason = "timeout"`
   instead of letting the grace timer finish and record `"met_successfully"`. Not a
   duplicate-close or data-corruption bug (the atomic idempotency guard still prevents two
   closes), just an incorrect reason code and a skipped grace delay in a narrow timing
   window.
   Fix: give the auto-close path a stricter guard requiring `Status == Open` specifically
   (matching what `FindOpenRoomsOlderThanAsync` actually verified), leaving the grace-timer
   path's looser `!= Closed` filter as-is since it is expected to transition from `CLOSING`.
   Affects: T039 (Kafka Producer: chat.closed — the `closed_reason` field this bug can
   mis-populate is exactly what T039's relay will publish downstream to Rating Service).

2. **A room that reaches `CLOSING` and then crashes before its grace timer completes has no
   fallback recovery path.** `ChatLifecycleService.ScheduleGraceClose`'s `Task.Delay`-based
   timer is in-process memory only (a known, ticket-accepted limitation) — if chat-service
   restarts mid-grace-period, the timer is lost. Compounding this: `CloseChatRoomService
   .CloseRoomAsync` deletes messages (`CloseChatRoomService.cs:72`) *before* the atomic
   room-close write, so if the crash also happens to land in that exact window, the room is
   stuck in `CLOSING` with its messages already gone — and `ChatAutoCloseHostedService`'s
   poller only ever queries `Status == Open` (`ChatRoomRepository.cs:78-83`), so a
   `CLOSING` room is invisible to it and never gets picked back up. Low-probability (two
   separate failure windows have to both be hit), accepted as out of scope for this ticket,
   but worth a recovery mechanism eventually.
   Affects: no specific future task yet in PROGRESS.md/SPECS.md — candidate for whichever
   ticket next hardens chat-service's lifecycle (e.g. extending the auto-close poller to
   also sweep `CLOSING` rooms stuck past some grace-period-plus-margin threshold), or a
   dedicated ops/reliability pass.

## From T036 (SignalR Hub + Real-time Messaging)

1. **`ChatHub`'s error paths don't carry the project's `{ code, message, traceId }` error
   envelope.** `HubException` (thrown from `JoinRoom` and `SendMessage` on missing identity
   or a non-participant caller — `ChatHub.cs:42,47,69,79`) only carries a plain string
   message, no machine-readable `code`, no `traceId` to correlate with a server log line —
   unlike `ChatController`'s HTTP error paths (`NOT_A_PARTICIPANT`, `CHAT_ROOM_NOT_FOUND`,
   etc.), which are machine-parseable by the Angular client and support tooling. Pre-existing
   since `SendMessage`'s original error handling, not introduced by this ticket's fix cycle.
   Fix direction: encode a `code` prefix in the `HubException` message (e.g.
   `"NOT_A_PARTICIPANT: You are not a participant in this chat."`), or explicitly document
   SignalR's `HubException` as a deliberate, accepted exception to the envelope rule for
   this transport.
   Affects: T037 (Chat Lifecycle — next ticket to touch `ChatHub.cs`/error handling in
   chat-service).

2. **No max-length guard on message `content` in `ChatService.SendMessageAsync`.** Only an
   empty-check guard clause exists (`ChatService.cs:38-41`) — no upper bound. An
   authenticated participant could repeatedly send a multi-megabyte `content` string,
   inflating MongoDB storage and SignalR broadcast payload size before the TTL index reaps
   it. Low-severity storage/bandwidth concern, not a confidentiality breach.
   Fix: add a guard clause alongside the existing empty-check (e.g.
   `if (content.Length > <limit>) return new SendMessageOutcome(SendMessageResult.InvalidRequest, ...)`).
   Affects: T037 (Chat Lifecycle — next ticket to touch `ChatService.cs`'s message-sending
   path).

## From T040 (Chat Service Docker Image) — surfaced running a real `docker compose build`, not `/review-task`

1. **T040's own ticket text incorrectly cited T028/T034 (Java/Maven) as precedent for
   skipping a `.dockerignore`, when the actual .NET precedent it claims to copy —
   `api-gateway` (T014) — ships one specifically to prevent this exact failure.** Without
   it, `COPY . .` (`chat-service/Dockerfile:20`) copied the host's own locally-built
   `obj/` folder (present because the project had been opened/restored in Visual Studio)
   into the Linux build stage, overwriting the clean restore the container's own
   `RUN dotnet restore` had just produced. Visual Studio's restore bakes a Windows-only
   NuGet fallback path (`C:\Program Files (x86)\Microsoft Visual Studio\Shared\NuGetPackages`)
   into `obj/chat-service.csproj.nuget.g.props`; `dotnet publish --no-restore` then fails
   immediately inside the Linux container with `MSB4018: Unable to find fallback package
   folder`. The adversarial review that approved T040 couldn't catch this — no Docker
   engine was available in that environment, so AC1 was only verified by static analysis,
   not an actual build. Fixed by adding `src/services/chat-service/.dockerignore`
   (`bin/`, `obj/`, `.vs/`), matching `api-gateway/.dockerignore` and
   `user-service/.dockerignore` exactly.
   Affects: T050 (Notification Service Docker Image — the fourth and last .NET service
   Dockerfile; `notification-service/` already has local `bin/`/`obj/` on disk and no
   `.dockerignore` yet, so it will hit this identical failure on its first real
   `docker compose build` unless the ticket is written to add the `.dockerignore`
   upfront, copying `api-gateway`'s file rather than any Java service's deferral).

## From T038 (Kafka Consumer: connection.accepted)

1. **`ChatOpened` can be delivered twice to the same user in a narrow crash-then-redeliver
   window, even though room creation itself is now correctly deduplicated.** The
   `processed_events` idempotency record for a `connection.accepted` event is only written
   *after* `ChatRoomService.OpenRoomAsync` and the SignalR notification both succeed
   (`Messaging/Handlers/ConnectionAcceptedHandler.cs`). If the process crashes (or a
   transient SignalR/Redis-backplane send failure throws) between the notification and the
   `processed_events` write, Kafka redelivers the same event; the room-creation side
   converges safely on the single existing room via the fix-cycle-1 guard
   (`ChatRoomService.cs:35-43` existing-room check + the unique index/duplicate-key catch
   at `ChatRoomService.cs:74-95`), but `NotifyBothUsersAsync` runs again regardless, so both
   users' SignalR clients can receive a second `ChatOpened` event for the same chat room.
   This is a deliberate, documented trade-off (avoiding a second idempotency mechanism just
   for the notification step), not an oversight — but it means the Angular/Capacitor
   client's `ChatOpened` handler must treat the event as safely re-deliverable (e.g.
   "join/open this chat if not already joined," not "assume at-most-once delivery").
   Affects: whichever future ticket builds the Angular chat-opened handler / SignalR client
   integration (Phase 9+, Angular PWA chat UI — no specific task ID yet in PROGRESS.md/SPECS.md).

2. **Two legitimate but easy-to-conflate shapes of the same duplicate-key-as-concurrency-backstop
   pattern now exist side by side in chat-service, with no comment contrasting them.**
   `ProcessedEventRepository`'s duplicate-key catch is a pure no-op (the record's existence
   is the only thing that mattered), while `ChatRoomService`'s duplicate-key catch
   re-fetches and returns the winning room (callers need an actual entity back). Both are
   correct for what each caller needs, but a learner skimming both files side by side could
   read the difference as an inconsistency rather than a deliberate choice.
   Affects: no specific future task — optional one-line comment in `ChatRoomService.cs`
   near the duplicate-key catch, next time that file is touched, contrasting it with
   `ProcessedEventRepository`'s no-op shape.

## From T035 (Chat Service Setup + MongoDB)

1. `Program.cs` reads `MONGO_TTL_SECONDS` via `int.TryParse` with a safe fallback for
   non-numeric input, but a syntactically valid negative value (e.g. `-7200`) is not
   rejected — it flows into `TimeSpan.FromSeconds(ttlSeconds)` and only fails deep inside
   the MongoDB driver with an opaque `MongoCommandException`, not a clear guard-clause
   message naming the misconfigured env var.
   Affects: any future chat-service ticket that touches `Program.cs` startup config
   (e.g. a later Phase 6 ticket wiring more env-driven options) should add
   `if (ttlSeconds < 0) throw new InvalidOperationException(...)` alongside the existing
   `TryParse` guard.

2. `Infrastructure/MongoIndexInitializer.cs`'s drop+recreate TTL-index logic has a narrow
   TOCTOU (check-then-act) race if two chat-service replicas cold-start at the same time
   after `MONGO_TTL_SECONDS` changed across a redeploy: both instances can read the same
   stale index name before either drops it, causing one replica's recreate to be
   immediately dropped by the other. Self-heals within the same startup window (no data
   loss), but the TTL index can be transiently absent. Not a risk today since chat-service
   runs as a single replica in Docker Compose.
   Affects: any future task that scales chat-service to multiple replicas (Docker Compose
   `deploy.replicas` or a later Kubernetes/orchestration ticket) should harden this —
   either pin an explicit `CreateIndexOptions.Name` and treat drop+recreate as best-effort,
   or catch and swallow `IndexOptionsConflict` on a direct `CreateOneAsync` as proof another
   replica already reconciled it.

3. T035's own ticket text says "configure via `process.env.MONGO_CONNECTION_STRING`," but
   the shipped code correctly follows the established `ConnectionStrings__ChatDb` /
   `GetConnectionString("ChatDb")` convention from T007 and user-service instead (judged
   correct in review — no code change needed). The same generic
   `process.env.MONGO_CONNECTION_STRING` wording also appears verbatim in SPECS.md for
   T051 (Report Service, Spring Boot + Spring Data MongoDB).
   Affects: T051 — when its ticket is created, it should specify the actual Spring Boot
   config convention (e.g. `spring.data.mongodb.uri` bound from an env var matching
   whatever naming convention report-service's docker-compose block ends up using) rather
   than reusing the same generic template phrase, so the ticket doesn't describe a
   connection-string approach that gets silently overridden during implementation again.

## From T046 (Rating Service Docker Image)

1. **Ticket's own "What to build"/"Agent implementation notes" sections describe the
   pre-existing `docker-compose.yml` rating-service build block as
   `context: ../../src/services/rating-service` + `dockerfile: Dockerfile` — a narrow,
   non-shared-lib-aware context.** The implementer found this claim was already stale
   relative to what the service actually needs (rating-service's `pom.xml` depends on
   `shared-java-lib`, a sibling module the Dockerfile must `COPY`/`mvn install` before
   rating-service's own build — impossible from a context scoped to `rating-service/`
   alone) and corrected `docker-compose.yml` to `context: ../../src/services` +
   `dockerfile: rating-service/Dockerfile`, matching the discovery-service (T028) and
   connection-service (T034) precedent. The fix is correct and verified working; only the
   ticket file's prose is now out of sync with the shipped code. Per this project's
   no-retroactive-docs convention, T046.md itself is not being edited after the fact.
   Affects: T055 (Report Service Docker Image), T061 (Admin Service Docker Image) — both
   tickets likely carry the same templated "context already scoped to the service's own
   folder" claim; whoever implements them should verify the actual `docker-compose.yml`
   build block (and whether that service's `pom.xml` depends on `shared-java-lib`) rather
   than trusting the ticket text, to avoid a `docker build` dependency-resolution failure
   on first run.

2. **Final image size (~133MB via `docker inspect`/`docker save`) is the implementer's
   self-reported figure from `.claude/manifests/T046.json`, not independently re-executed
   by the `/review-task` reviewer** (Docker commands are reserved for manual/human
   execution in this project, not run by review agents). Low risk — the same metric choice
   (inspect/save, not `docker images`) already proved reliable for T028/T034 — but AC2
   should get one human spot-check via the QA checklist (`.claude/qa/T046.qa.md` steps 6-7)
   before being treated as fully closed.
   Affects: none currently — closed out by the QA checklist itself; no downstream task
   needed unless the spot-check turns up a discrepancy.

## From T047 (FCM Setup)

1. **`FcmNotificationService` sends via `FirebaseMessaging.DefaultInstance` (an SDK-internal
   static global) instead of the `FirebaseApp` singleton already registered in DI via
   `AddSingleton` in `Program.cs`.** The registration is currently decorative — nothing
   resolves it. This blocks unit-testing `SendAsync` later, since there is no constructor
   seam to swap in a fake Firebase instance; CLAUDE.md explicitly prefers DI-container
   singletons over hand-rolled/implicit statics for exactly this reason.
   Fix: inject `FirebaseApp` into `FcmNotificationService`'s constructor and call
   `FirebaseMessaging.GetMessaging(firebaseApp).SendAsync(message)` instead.
   Affects: T082 (Unit Tests: .NET Services — the first ticket that will actually need to
   mock Firebase to test this class).

2. **`UserServiceClient.GetFcmDeviceTokenAsync` has no try/catch around the HTTP call** —
   only an error-status-code response is handled; a network failure or timeout against User
   Service (`HttpRequestException`/`TaskCanceledException`) propagates uncaught. No caller
   exists yet so nothing breaks today, but once a Kafka consumer drives `SendAsync`, an
   unhandled exception here during a User Service outage could crash or poison that
   consumer's processing loop.
   Fix: wrap the HTTP call in try/catch, return `null` on failure (same "can't push right
   now" treatment already given to a non-success status code), and add a short explicit
   `HttpClient` timeout (e.g. 5s) rather than relying on the 100s default.
   Affects: T049 (Kafka Consumers, notification-service — the first real caller of
   `IFcmNotificationService.SendAsync`).

3. **AC2 ("`SendAsync` with a real FCM token delivers a notification") cannot be exercised
   end-to-end through the real `UserServiceClient` path today, because User Service's
   `GET /users/{id}` does not serialize an `fcm_token` field yet** — confirmed by reading
   `PublicUserProfileDto` directly. `UserServiceClient` correctly calls the real, verified
   endpoint and reads the right property name (documented in its own code comment), so this
   will start working automatically once the field is added — this is a sequencing gap, not
   a bug, and verified via a stubbed client in `.claude/qa/T047.qa.md` step 4 in the
   meantime.
   **Decision (2026-10-20): the `fcm_token` column + a device-registration endpoint on User
   Service will be added alongside T049's own implementation**, not as a separate ticket —
   T049 is the first ticket that actually needs a real token to flow end-to-end (it's the
   first real caller of `IFcmNotificationService.SendAsync`), so the two land together.
   Affects: T049 (Kafka Consumers — Connection Lifecycle Fan-Out to SignalR + FCM) — see
   open question logged there about whether this goes into T049.md's own scope or a
   same-session companion change to User Service.

4. **`docker-compose.override.yml`'s notification-service block sets
   `KAFKA_BOOTSTRAP=${KAFKA_BOOTSTRAP:-kafka:9092}`, the host-facing PLAINTEXT listener,
   instead of `kafka:29092`** (the internal container-to-container listener correctly used
   by rating-service's own block a few lines above). Inert today since T047 adds no Kafka
   code, but if copied forward unnoticed it will silently fail to connect once a consumer
   is added.
   Affects: T049 (Kafka Consumers, notification-service — the ticket that will actually
   read this env var).

## From T049 (Kafka Consumers — Connection Lifecycle Fan-Out to SignalR + FCM) — surfaced in conversation, not `/review-task`

1. **The API gateway's `JwtValidationMiddleware` only ever read the JWT from the
   `Authorization` header, which cannot work for a browser-initiated SignalR hub
   connection.** A browser's WebSocket upgrade request cannot carry a custom
   `Authorization` header — that's a platform restriction, not something this codebase
   controls — which is why the official SignalR JS client's `accessTokenFactory` instead
   sends the token as a `?access_token=` query-string parameter on the negotiate/connect
   requests. Both `notification-service`'s `/hubs/notifications` and `chat-service`'s
   `/hubs/chat` proxy through this same gateway (`notification-route`/`chat-route` in
   `api-gateway/appsettings.json`), so every real hub connection attempt would have 401'd
   at the gateway before ever reaching either hub's `OnConnectedAsync`. Fixed directly
   (`JwtValidationMiddleware.cs`'s `ExtractBearerToken`/new `IsHubRoute` helper): falls
   back to `?access_token=` only for paths containing `/hubs/`, so every other route still
   requires a real `Authorization` header (query strings end up in access logs/browser
   history far more than headers do, so this fallback is deliberately scoped narrow, not
   applied gateway-wide).
   **When T067 (Connection Request Flow) builds `NotificationService` (Angular) and its
   SignalR hub subscription, and T068 (Chat UI) builds the equivalent for `ChatHub`: use
   `accessTokenFactory` in `HubConnectionBuilder`, pointed at the real JWT from T063's
   `AuthService`/token storage — the gateway now expects exactly that query-string
   convention and will reject a hub connection that omits it.**
   Affects: T063 (Auth Flow — whatever token-access method `AuthService` exposes should be
   easy to pass into `accessTokenFactory`), T067 (Connection Request Flow — first real
   caller of this hub-auth convention for notification-service), T068 (Chat UI — same
   convention needed for chat-service's hub).

2. **`ProcessedEventRepository.RecordAsync` (`notification-service/Repositories/ProcessedEventRepository.cs:44-50`)
   uses a plain `StringSetAsync`, not `StringSetAsync(..., When.NotExists)`.** Compared
   against chat-service's Mongo equivalent (`ProcessedEventRepository.cs:42-59`), which
   uses `EventId` as the document `_id` and relies on Mongo's own unique-index
   `DuplicateKeyException` as a genuine database-enforced backstop if two consumer
   instances ever race past the `ExistsAsync` check at the same moment — notification-service's
   Redis version has no equivalent: if that same race happened here, both racers would
   silently overwrite the same key with no error, no detection, and (per the T049 review's
   Probe 4) a second duplicate push. Fix: use Redis's `SETNX` semantics
   (`When.NotExists`) so a losing racer's write visibly fails instead of silently
   succeeding, matching the strength chat-service's unique index already gives it.
   Affects: T049 itself (cheap one-line fix next time this file is touched).

3. **`processed_events` (Redis DB 2) now lives on the same Redis instance whose
   `redis.conf` (`src/infra/redis.conf:26-40`) explicitly disables persistence (`save ""`,
   no AOF) — a decision made for T008 on the premise that everything this instance holds
   is "derived data," safely rebuildable or meaningless after a restart (Discovery's scan
   cache, SignalR's backplane state).** T049's idempotency ledger doesn't fit that
   original justification: it isn't derived, and losing it on a restart/OOM-evict means
   Kafka messages still inside their 7-day retention window look "never processed" again
   and get re-handled — bounded today to "a duplicate push notification," which is why
   this was an acceptable trade-off for this specific use case, but it's a justification
   `redis.conf`'s own comment doesn't currently account for (it still only names the
   original two use cases).
   Affects: whichever future ticket next revisits Redis persistence/HA configuration for
   this instance (no specific task ID yet in PROGRESS.md/SPECS.md) — consider either
   updating `redis.conf`'s comment to acknowledge this third, non-derived tenant, or
   (if this ledger's durability ever matters more, e.g. a future consumer whose duplicate
   processing isn't harmless) moving `processed_events` to a persistence-enabled Redis
   instance/namespace rather than the shared cache-and-backplane one.

## From T053 (Escalation Threshold Logic)

1. **No crash-recovery/retry path for the bulk `updateMulti` status flip if the process
   dies between the triggering report's `save()` and the bulk `ESCALATED` status update.**
   `ReportServiceImpl.fileReport` performs two separate writes for an escalating report: the
   single-document outbox-protected `save()` (which already contains `eventPayload` with
   `escalated: true` baked in), then a second, independent `MongoTemplate.updateMulti(...)`
   call that bulk-flips every historical `Report` for that `reportedId` to `ESCALATED`. If
   the JVM crashes/pod is evicted between the two (GC pause, OOM-kill, rolling deploy), the
   first write durably exists and `ReportOutboxRelay` will truthfully publish
   `escalated: true` to Kafka — but the second write never ran, and nothing retries it (no
   polling/reconciliation loop analogous to the relay's `outboxPublishedAt`-is-null
   mechanism exists for the status flip). Result: Admin Service is told via Kafka that a
   user is escalated, but `GET /reports/queue` never shows any of that user's reports,
   indefinitely. This is explicitly pre-approved by the ticket as a plain mutable-state
   write outside the outbox invariant, so it's not a blocker — but the ticket's own
   reasoning addressed cross-document atomicity, not crash-recovery of this second write.
   Fix direction: a scheduled reconciliation job, same polling shape as `ReportOutboxRelay`,
   that re-derives `ESCALATED` status for any `reportedId` whose live count has already
   crossed threshold but whose documents are still `OPEN`.
   Affects: whichever future ticket next hardens report-service's escalation durability (no
   specific task ID yet in PROGRESS.md/SPECS.md) — candidate for a Phase 10 Admin Service
   follow-up since that's the first real consumer relying on `GET /reports/queue` being
   complete.

2. **TOCTOU race on the read-then-write `reportCountForTarget` computation can understate
   `reportCountAtEscalation` under concurrent reports against the same target, affecting
   the admin queue's sort fidelity (not data loss).** Two reports filed against the same
   `reportedId` in the same instant can both read the same "before" count via
   `findByReportedId`, both compute the same `reportCountForTarget`/`escalated`, and both
   stamp the same (now stale) `reportCountAtEscalation` on the bulk update — so a
   4-report offender can end up permanently sorted as if they only had 3, next to someone
   who legitimately has 3. Explicitly pre-accepted by the ticket text as "acceptable, not
   exactly-once-critical," the same call already made for T052's identical read-then-write
   trade-off.
   Affects: no specific future task yet in PROGRESS.md/SPECS.md — flag for whichever future
   ticket revisits report-service's count/escalation accuracy under concurrency (e.g.
   alongside T057's Admin Service queue aggregation, which inherits whatever ordering
   report-service hands it).

3. **`reportCountAtEscalation` is stamped and used for sorting but never exposed in
   `ReportResponse`/the OpenAPI `Report` schema — an admin viewing the queue can't see
   why it's ordered the way it is.** Not required by this ticket's acceptance criteria or
   its contract-gap list, but worth considering once Admin Service actually renders this
   queue to a human reviewer.
   Affects: T057 (Admin Service — Phase 10 — the ticket that will actually build the UI/API
   surface a human reviewer sees).

## From T054 (Kafka Producer: report.filed — Retry + Dead Letter Handling)

1. **The within-tick retry loop has its own duplicate-publish risk, distinct from the
   cross-tick duplication the ticket's own spec already accepts.** `ReportOutboxRelay
   .publishWithRetry` retries `kafkaTemplate.send(...).get()` on any exception — but an
   exception can mean either "the broker never received this" or "the broker received and
   durably wrote it, the acknowledgment just never made it back to the client" (a blip on
   the *return* trip, or a client-side `Future.get()` timeout). The code cannot
   distinguish these, so it retries both the same way; if the first case is actually the
   second, attempt 2 or 3 re-sends the identical `eventPayload` and `report.filed` is
   published twice for one report. Whether this actually produces a duplicate message
   depends entirely on Kafka's idempotent-producer behavior (dedup via producer-id +
   sequence number) — which is a client *default*, never explicitly configured or
   asserted anywhere in `report-service`'s `application.yml` (only `key-serializer`/
   `value-serializer` are set). Survivable today because `rating-service`'s
   `ReportFiledConsumer` already has a `processed_events` idempotency check that skips a
   redelivered event — but that's incidental coverage, not a verified guarantee for this
   producer specifically.
   Fix direction: either explicitly set `enable.idempotence=true` (and ideally
   `acks=all`) in `report-service`'s Kafka producer config so the guarantee is asserted,
   not assumed, or add a one-line comment on `publishWithRetry` acknowledging this
   specific within-tick mechanism is distinct from the cross-tick duplication the ticket
   text already discusses.
   Affects: whichever future ticket next touches `report-service`'s Kafka producer config,
   or a Phase-wide Kafka producer hardening pass (no specific task ID yet in
   PROGRESS.md/SPECS.md) — also worth checking whether `connection-service`'s and
   `rating-service`'s own relays (T032, T042) have the identical unverified-default gap.

2. **The interrupted-`Thread.sleep` backoff path produces a third, undocumented failure-log
   shape, distinct from both the success path and the `DEAD_LETTER_REPORT_FILED` path.**
   `ReportOutboxRelay.java` (the `InterruptedException` catch inside `publishWithRetry`)
   correctly restores the interrupt flag and returns `false` without ever reaching the
   `DEAD_LETTER_REPORT_FILED`-tagged log line — so an interrupted backoff logs a plain,
   untagged `log.error(...)` instead. Functionally harmless (nothing is lost;
   `outboxPublishedAt` stays `null` and the next tick retries normally), but an operator
   grepping logs for the `DEAD_LETTER_REPORT_FILED` marker specifically would miss this
   case entirely, not realizing a third code path exists.
   Fix: either tag this path with its own distinct marker (e.g.
   `RETRY_INTERRUPTED_REPORT_FILED`) or add a one-line comment above the catch block
   explaining why it's intentionally different from the dead-letter path.
   Affects: T054 itself (cheap fix next time this file is touched), or whichever future
   ticket does a logging-consistency pass across the Java services' outbox relays.

3. **The dead-letter log line is a deliberate, spec-mandated first-of-its-kind departure
   from this project's otherwise-consistent "never log the event payload" precedent.**
   `connection-service`'s and `rating-service`'s own `OutboxRelay` failure logs only ever
   include the event's id and topic, never its payload — this ticket's own spec explicitly
   requires the *full* `eventPayload` JSON (reporter id, reported id, reason,
   escalation state) at `ERROR` level specifically so a human can manually replay it. That
   tradeoff is reasoned and intentional, not an oversight, but it means report content and
   reporter/reported identity — arguably in the same sensitivity bucket as the
   gender/phone/GPS fields this project otherwise treats as access-controlled — now lands
   in centralized application logs with none of those other fields' access controls.
   Not something to silently fix in a code review; needs a Tech-Lead-level decision.
   Affects: a future `/validate-contracts`-style pass, or whichever ticket first
   establishes a log-access/redaction policy for this project (no specific task ID yet in
   PROGRESS.md/SPECS.md) — also worth deciding whether this sets precedent for any other
   service that might someday need a similar log-based dead-letter shape.

## From T050 (Notification Service Docker Image)

1. **`.env.example` has no `FCM_CREDENTIALS_JSON_HOST_PATH` entry, so a fresh clone will
   reproduce the exact empty-directory bind-mount crash this ticket just fixed.** This
   ticket was the first time `notification-service` ever actually ran in Docker, and
   discovered that `docker-compose.override.yml`'s
   `${FCM_CREDENTIALS_JSON_HOST_PATH:-./secrets/fcm-service-account.json}:/run/secrets/...:ro`
   mount auto-creates an empty directory (not a file) if the host path doesn't already
   exist — causing `GoogleCredential.FromFile` to throw `UnauthorizedAccessException` at
   startup. The fix this session was host-local (manually creating a syntactically-valid
   dummy service-account JSON at `src/infra/secrets/fcm-service-account.json`, now
   gitignored) — it does not travel with the repo. The only documentation of this
   one-time setup step today is one line buried in `.claude/qa/T047.qa.md:5`, not
   surfaced anywhere a developer starting from T050 alone would see it.
   Fix: add a commented `FCM_CREDENTIALS_JSON_HOST_PATH=` line (or an explicit setup
   note) to `.env.example`, and/or call this out in `src/infra/README.md`'s "getting
   started" steps.
   Affects: no specific future task yet in PROGRESS.md/SPECS.md — flag for whichever
   ticket next revisits onboarding docs / `.env.example` completeness, or fix directly
   next time either file is touched.

2. **`/health` (added this ticket) reports healthy regardless of whether the FCM
   credentials are real or the dummy placeholder — "healthy" means "the process is up,"
   not "push notifications actually work."** This is the correct scope for a liveness
   probe (matches the same deliberate liveness-only convention already documented on
   `chat-service`'s own `/health`), but it does mean a real deployment that forgets to
   swap the dummy credential for a production one would boot green and only fail
   silently the first time an actual push hits Firebase, with no startup-time signal
   distinguishing the two cases.
   Affects: no specific future task yet — informational only, worth a comment at the
   `/health` endpoint or a future readiness-vs-liveness hardening pass if this project
   ever adds a separate `/ready` check per service.

## From T048 (SignalR Notification Hub)

1. **`notification-service` has no `/health` endpoint**, unlike chat-service which has one
   wired up. Pre-existing gap from T047's scaffold, not introduced by T048, but worth
   closing before this service is treated as production-ready — a Docker Compose
   healthcheck or load balancer has nothing real to probe today.
   Affects: T050 (Notification Service Docker Image — the natural point to add a healthcheck,
   same as T028/T034/T040/T046 each did for their own service).

2. **The Redis backplane (`AddStackExchangeRedis`) has no `AbortOnConnectFail`/retry tuning
   for a Redis-down-at-startup scenario.** Mirrors chat-service's own already-approved
   pattern exactly — not a T048-specific regression, just inherited. If Redis is
   unreachable when notification-service boots, behavior is whatever the StackExchange.Redis
   client's untuned defaults do, not a deliberate choice.
   Affects: no specific future task yet in PROGRESS.md/SPECS.md — flag for whichever ticket
   first does a resilience/startup-hardening pass across the .NET services' Redis
   connections (would apply to chat-service too, not just notification-service).

## From T056 (Spring Boot + Spring Security Setup)

1. **The case-sensitive `X-User-Role: admin` match has no enforced casing contract
   anywhere upstream.** Traced end-to-end: `AdminRoleAuthenticationFilter` only grants
   `ROLE_ADMIN` on an exact `"admin".equals(header)` match, and nothing issues or
   forwards an admin-role claim yet — `user-service`'s `JwtIssuer` currently hardcodes
   `new Claim("role", "user")` for every token, and the gateway's
   `JwtValidationMiddleware` forwards the `role` claim's string verbatim into
   `X-User-Role` with no `.ToLowerInvariant()` normalization. Dormant today (nobody can
   become an admin yet), but the moment a future ticket adds admin-role issuance, if that
   code ever mints `"Admin"` instead of `"admin"` (a common mismatch against a C# enum or
   Identity role name), real admins get silently 403'd with no exception or stack trace
   to chase.
   Affects: whichever future ticket first adds admin-role assignment/issuance (no
   specific task ID yet in PROGRESS.md/SPECS.md) — normalize casing once, at the point
   the claim is minted.

2. **admin-service's whole security model trusts `X-User-Role` verbatim with no second
   factor, which is correct by design but has no enforcement yet that its port stays
   gateway-only reachable.** Confirmed admin-service isn't wired into `docker-compose.yml`
   yet, so there's no live exposure today — but whichever ticket first adds it must not
   publish its port to the host, since anyone who can reach the service directly (a
   Compose misconfiguration, a missing network policy, a stray `curl` from inside the
   network) can self-grant `ROLE_ADMIN` with a single header, no JWT or password involved.
   Affects: T061 (Admin Service Docker Image — the ticket that will actually add
   admin-service to `docker-compose.yml`/production networking).

## From T057 (Review Queue Endpoints)

1. **`GET /users?accountStatus=suspended`, `PUT /users/{id}/account-status` (User Service),
   and `GET /reports?reportedId=` (Report Service) don't exist yet, so `GET /admin/queue` and
   `POST /admin/users/{id}/reinstate` 500 against the live stack today.** Honestly flagged
   in-code already (`UserServiceClient.java:18-34`). `GET /admin/users/{id}` already works
   correctly today for the two slices that do exist (profile, trust score) and degrades the
   report-history slice cleanly (`reportHistoryUnavailable: true`) rather than failing.
   Affects: T059 (Account Suspend — the ticket that will actually add User Service's
   suspend/account-status write path, the natural place to also expose the matching
   suspended-accounts read query T057's queue needs), T060 (Dashboard Queries — likely also
   needs a suspended-account-status query from User Service for its own stats).

2. **No idempotency guard on duplicate reinstate clicks.** Two concurrent
   `POST /admin/users/{id}/reinstate` calls for the same user each mint their own
   `UUID.randomUUID()` (`ReviewQueueServiceImpl.java:201`) and write a separate outbox
   document, publishing two `trust.score.updated` events for one logical action. Harmless
   today (idempotent downstream consumers), but worth a dedupe key if this pattern recurs.
   Affects: T059 (Account Suspend — same admin-service outbox/action-button shape; worth
   deciding the dedupe approach once for both suspend and reinstate).

3. **No current-status check before reinstating (TOCTOU window).** `reinstate()`
   (`ReviewQueueServiceImpl.java:177-217`) unconditionally sets the user to `active` with no
   guard that the account is currently `suspended`. If Report Service's escalation saga
   re-suspends the same user in the window between an admin loading the queue and clicking
   reinstate, admin-service blindly overwrites to `active` and publishes a "reinstated,
   trusted" event, racing the more-recent suspend decision.
   Affects: T059 (Account Suspend — once User Service's suspend/account-status endpoint
   exists, add a compare-and-swap expected-current-status check symmetrically on both the
   suspend and reinstate write paths).

4. **Missing `X-User-Id` header on reinstate returns a generic 500 instead of a clean 400.**
   Same pre-existing shared-java-lib gap already logged under "From T024" (the shared
   `GlobalExceptionHandler` has no `@ExceptionHandler(MissingRequestHeaderException.class)`),
   re-confirmed here because this is the first admin-service endpoint with a required header
   an admin-UI bug could plausibly drop.
   Affects: T091 (next ticket to touch shared-java-lib directly — same fix referenced in the
   T024 follow-up covers this too, no separate fix needed, just confirming the gap still
   applies to admin-service).

## From T058 (Trust Score Override)

1. **`TrustScoreOverrideDto.score` has no range validation.** Only `@NotNull` is present
   (`TrustScoreOverrideDto.java:19-20`). The project already bounds numeric input elsewhere
   at the DTO layer (discovery-service's `ScanStartRequest`/`ScanLocationRequest` use
   `@DecimalMin`/`@DecimalMax` on lat/lng), and Rating Service's own `TrustScoreCalculator`
   constants (`TRUSTED_BADGE_MIN_SCORE = 4.5`, `SUSPENDED_MAX_SCORE = 2.5`) imply a known
   score domain (0.0–5.0). A typo'd score (`-500`, `99999`) is currently accepted, echoed
   back as a "successful" 200, and permanently audited. This is input-boundary validation,
   not "computing the trust score formula" (correctly out of this ticket's scope) — a
   different concern.
   Affects: T058 itself if ever revisited (cheap fix — add `@DecimalMin("0.0")
   @DecimalMax("5.0")` or the confirmed real range), or whichever future ticket actually
   builds Rating Service's real `PATCH /trust/{userId}` endpoint (should validate the bound
   there too, not just at admin-service's door).

2. **Missing `X-User-Id` header surfaces as `500 INTERNAL_ERROR` instead of a clean `400`.**
   Same pre-existing shared-java-lib gap already logged under "From T024" and "From T057"
   (the shared `GlobalExceptionHandler` has no
   `@ExceptionHandler(MissingRequestHeaderException.class)`), re-confirmed here on
   `AdminTrustScoreController`. Not introduced by this ticket.
   Affects: T091 (next ticket to touch shared-java-lib directly — same fix already tracked
   under T024/T057 covers this too, no separate fix needed, just confirming the gap recurs
   on every Java controller reading a required `X-User-Id` header).

## From T059 (Account Suspend)

1. **`SuspendUserRequest.reason`'s `@NotBlank` is inert — `spring-boot-starter-validation`
   is still missing from admin-service's `pom.xml`.** Same pre-existing gap inherited from
   T058's `TrustScoreOverrideDto` (never flagged as a blocker there either, since the DTO's
   own comment already calls it out). Posting `{"reason": ""}` or `{"reason": null}`
   currently sails through `@Valid` with no `Validator` bean on the classpath, suspends the
   account anyway, and logs an empty audit reason — defeating the one piece of human
   accountability this endpoint is supposed to capture.
   Affects: T060 (Dashboard Queries) or T061 (Admin Service Docker Image) — whichever next
   touches admin-service's `pom.xml`/build; add the `spring-boot-starter-validation`
   dependency once, which silently fixes both this DTO and T058's.

2. **Suspending a non-existent user id returns a generic `500 INTERNAL_ERROR` instead of a
   clean `404 USER_NOT_FOUND`.** `UserServiceClientImpl.setStatus` has no catch for
   `WebClientResponseException.NotFound` (no `@CircuitBreaker` fallback configured either),
   so it falls through to `GlobalExceptionHandler`'s catch-all. Same gap already exists in
   T057's `reinstate()` — inherited, not newly introduced by this ticket, but now present on
   two endpoints.
   Affects: T091 (next ticket to touch shared-java-lib directly — add a
   `WebClientResponseException.NotFound` → domain `*NotFoundException` translation
   convention there, or alternatively fix both `UserServiceClientImpl` call sites directly
   in a small admin-service follow-up).

3. **A failed Rating Service read on the third step leaves a suspended user fully gone from
   Connection Service but still stuck in Discovery's `scan:eligible_users` with no automatic
   correction.** If `ratingServiceClient.getTrustScore(userId)` throws after User Service has
   already been flipped to `suspended` and Connection Service has already expired the user's
   connections, `suspend()` throws `UpstreamUnavailableForWriteException` and the
   `trust.score.updated` outbox event is never written — Discovery never learns the user
   should be removed. This matches T057 reinstate's already-approved "fail and let the caller
   retry" precedent, but the severity is asymmetric: a failed reinstate just leaves a harmless
   account un-upgraded, while a failed suspend leaves a flagged bad actor still discoverable
   until an admin notices the 503 and manually retries.
   Affects: no existing ticket owns this — flag to the Tech Lead as a candidate for a new
   bonus-phase ticket (e.g. a periodic reconciliation job cross-checking User Service's
   suspended list against Discovery's `scan:eligible_users`, or retry-on-restart logic for
   this specific failure window).

4. **Connection Service's and Report Service's admin-only endpoints both trust a bare
   `X-User-Role: admin` header with no shared-secret defense-in-depth**, unlike User
   Service's T102 internal endpoints (which additionally require
   `X-Internal-Service-Key`). T104's new `AdminConnectionController` follows the same bare-
   header convention `ReportController` already established, so this is consistent with
   existing project precedent, not a new weakening introduced by T059/T104 — but it means
   two of four Java services have no second layer of defense if the YARP gateway's route
   exclusions are ever misconfigured.
   Affects: no existing ticket owns this — flag for a future platform-wide security
   hardening pass across Connection Service, Report Service, and Admin Service's admin-only
   routes (add `X-Internal-Service-Key` checks matching T102's pattern).

## From T105 (Admin Stats Endpoint — Total Active Users)

1. **`UserServiceClient.getStats()` has no consumer yet in admin-service — no controller wires
   it into an actual Admin Dashboard response.** This is in-scope per the ticket's own "What to
   build" wording (it only asked for the client method), but the surrounding code comments
   (`UserProfileController.cs` around `GetInternalStats`, `UserServiceClient.java` around
   `getStats()`) are phrased as if the Admin Dashboard already reads this aggregate, which isn't
   true until T060 actually calls it.
   Affects: T060 (Dashboard Queries — the ticket that will actually wire this client call into a
   response) should tighten those comments once it adds the real call site, so a future reader
   isn't sent hunting for a dashboard endpoint that doesn't exist yet.

## From T107 (Admin Stats Endpoint — Total Connections Accepted Today)

1. **No single documented wire-casing rule exists yet for admin-service-facing stats endpoints
   vs. action-result endpoints.** `AdminConnectionController` now has two methods with
   differently-cased JSON: `expireActiveConnections` → `{"expiredCount": N}` (plain camelCase,
   no annotation) and `getStats` → `{"total_connections_accepted_today": N}` (snake_case via
   explicit `@JsonProperty`, matching T105's `InternalStatsResponse` precedent on the .NET side).
   Both are individually correct and documented in their own file comments, but a future reader
   of this one controller has to re-derive "stats tiles are snake_case, actions are camelCase"
   from two separate comments rather than one stated rule.
   Affects: whichever future ticket next writes an admin-facing stats or action endpoint
   (T060's own dashboard aggregation, or any later admin-service work) — consider a one-line
   addition to CLAUDE.md or the skill-map stating this convention explicitly.

2. **`countByStatusAndUpdatedAtGreaterThanEqualAndUpdatedAtLessThan` returns `long`, cast to
   `int` in `countConnectionsAcceptedToday()`.** Theoretical overflow only possible at >2 billion
   connections accepted in a single UTC day — not a real risk at this platform's scale, noted for
   completeness only.
   Affects: no action needed; flag only if this pattern is copied somewhere with a genuinely
   large row count.

## From T108 (Top Reported Users Endpoint)

1. **No validation on `days`/`limit` query params on `GET /reports/top-reported` — a negative
   `limit` surfaces as a raw 500, not a clean 400.** `ReportController.getTopReportedUsers`
   passes `days`/`limit` straight through to `ReportServiceImpl.getTopReportedUsers`'s MongoDB
   aggregation with no guard clause. A negative/zero `days` silently produces an empty result
   (not a crash, just confusing). A negative `limit` (e.g. `limit=-1`) reaches
   `Aggregation.limit(long)`, which only asserts `>= 0` client-side — MongoDB's server then
   rejects a negative `$limit` with a command error that falls through to the generic shared
   `GlobalExceptionHandler` catch-all, surfacing an undifferentiated 500 instead of 400. Not a
   data-exposure risk, but a sloppy API contract and a real "wrong error code" bug — low priority
   since admin-service's own `ReportServiceClient.getTopReported()` only ever calls this with
   fixed, already-valid values, so no real caller hits it today.
   Fix: a guard clause in `ReportController` (`if (days < 1 || limit < 1) throw ...`, mapped to a
   clean 400) plus `minimum: 1` on both query param schemas in
   `contracts/openapi/report-service.yaml`.
   Affects: no existing ticket owns this — flag for a future report-service hardening pass, or
   pick up directly whenever this file is next touched.

## From T060 (Dashboard Queries)

1. **Cache-stampede risk on `GET /admin/stats` right after the 60s TTL expires.**
   `DashboardStatsServiceImpl.getStats()` (`dashboard/DashboardStatsServiceImpl.java:56-74`) uses
   `getIfPresent`/`put` as two separate, unsynchronized calls, with no in-flight-request
   de-duplication. If N admins load the dashboard in the same instant right after a cache
   miss, each one independently triggers all 4-5 downstream HTTP calls (User/Discovery/
   Connection/Report Service) instead of one shared computation — a classic thundering-herd
   pattern. This causes no data corruption (reads are idempotent, last-write-wins into the
   cache is harmless) and does not violate AC2 as literally worded, but it undercuts the
   ticket's own stated purpose of skipping downstream calls on every concurrent request
   racing a miss.
   Fix: switch to Caffeine's atomic `cache.get(CACHE_KEY, key -> assembleStats())` form,
   computed under a per-key lock, combined with a small wrapper so a result failing
   `isFullyAvailable()` is still not trusted/cached across callers.
   Affects: no existing ticket owns this — flag for a future admin-service hardening pass,
   or pick up directly whenever `DashboardStatsServiceImpl.java` is next touched.

## From T061 (Admin Service Docker Image)

1. **No non-root `USER` directive in admin-service's Dockerfile — a platform-wide gap, not a
   T061 regression.** Neither `admin-service/Dockerfile` nor its explicit precedent,
   `report-service/Dockerfile` (T055), sets a `USER` directive in the runtime stage, so the
   container runs as root inside `eclipse-temurin:21-jre-alpine` by default. Confirmed this
   matches every other Java service's Dockerfile in the repo (T028/T034/T046/T055) — T061
   followed the established shape exactly as instructed ("follow report-service/Dockerfile
   exactly"), so this isn't something T061 introduced or could have fixed in isolation
   without diverging from precedent.
   Fix: add a non-root user/group creation + `USER` directive to the runtime stage across
   all Java (and likely .NET) service Dockerfiles in one pass, rather than one-off per
   service, so every image stays structurally consistent.
   Affects: no existing ticket owns this — candidate for a dedicated cross-service
   container-hardening ticket touching all 9 Dockerfiles at once.

## From T062 (Angular PWA Setup)

1. **`/discovery/**` and `/chat/**` live endpoints must be excluded from the `api-freshness`
   dataGroup in `ngsw-config.json` once they exist.** T062's current `ngsw-config.json`
   specifies `"urls": ["/api/**"]` with no exclusions — correct for the greenfield state
   (those routes don't exist yet), but the angular-pwa skill explicitly requires these live
   endpoints to never be cached. Once T067 (Connection Request Flow) and T068 (Chat UI)
   introduce those routes, a future ticket must add:
   ```
   "urls": ["/api/**", "!/api/discovery/**", "!/api/chat/**"]
   ```
   or equivalent negative-glob pattern, depending on ngsw-config's exact exclusion syntax.
   Affects: T067 (Connection Request Flow — introduces `/api/discovery/*` endpoints),
   T068 (Chat UI — introduces `/api/chat/*` endpoints). Either ticket should verify/update
   `ngsw-config.json` as part of its scope, or a dedicated PWA hardening ticket should
   review the dataGroups configuration once those UI tickets land.

2. **`package.json` has no explicit `@types/node` devDependency, even though
   `tsconfig.app.json`'s `"types": ["node"]` (added to fix T062's cycle-1 `process` typing
   blocker) now structurally depends on it.** It currently compiles only because
   `@types/node@26.1.0` happens to be hoisted to top-level `node_modules/@types/node` as an
   undeclared transitive dependency of unrelated dev-server tooling packages (`@types/
   express-serve-static-core`, `@types/connect`, `@types/http-proxy`, etc. — traced via
   `package-lock.json`). A future `npm install` with different resolution order, a lockfile
   regen, or an unrelated dependency bump could silently un-hoist it, breaking the build with
   `TS2688: Cannot find type definition file for 'node'`.
   Fix: add `"@types/node"` explicitly to `devDependencies` in `package.json` (pin a major
   matching the project's Node target) and run `npm install` to update the lockfile's
   direct-dependency marker.
   Affects: T063 (Auth Flow — next ticket to touch the frontend build/dependency surface;
   good checkpoint to harden this before more tickets build on the same fragile config).

3. **`GOOGLE_CLIENT_ID` is defined as an empty string in both `production` and
   `development` `define` blocks in `angular.json`.** Harmless today since Google Sign-In
   isn't wired up yet, but needs a real value (sourced the same way `API_BASE_URL` is) once
   OAuth is implemented, or the app will silently ship with no client ID.
   Affects: T063 (Auth Flow — Google Sign-In + OTP — this is exactly where the real
   `GOOGLE_CLIENT_ID` value must be populated into the `define` blocks).

4. **No `SwUpdate` wiring exists anywhere in the app — a tab left open across a new deploy
   never notices, no matter how long it stays open.** `ng add @angular/pwa` only configures
   the service worker's one-time update check at registration time
   (`registrationStrategy: 'registerWhenStable:30000'` in `app.module.ts`); nothing calls
   `SwUpdate.checkForUpdate()` on an interval, and nothing subscribes to
   `SwUpdate.versionUpdates` to prompt the user or call `activateUpdate()`. Concretely: a
   user who opens Discovery radar or an active Chat and leaves the tab open for hours will
   keep running the old cached bundle indefinitely after a new build ships, with zero
   in-app signal that an update exists — the only way to pick it up today is an unprompted
   manual reload.
   Fix: add a small app-wide service that injects `SwUpdate`, polls `checkForUpdate()` on an
   interval (e.g. every 6h) for long-lived sessions, subscribes to `versionUpdates` for
   `VERSION_READY`, and surfaces a "new version available — refresh" prompt that calls
   `activateUpdate()` then `document.location.reload()`.
   Affects: no specific future task yet in PROGRESS.md/SPECS.md — most relevant once T067
   (Connection Request Flow) and T068 (Chat UI) ship, since those are the two screens users
   are most likely to leave open for extended periods; candidate for a dedicated PWA
   update-notification ticket, or folded into whichever of those two lands first.

## From T063 (Auth Flow (Google Sign-In + OTP))

1. **`AuthGuard` is implemented but wired to nothing — AC2 is code-complete but not
   runtime-verifiable yet.** `auth.guard.ts` correctly implements `CanActivate` with an
   early-return redirect to a `UrlTree`, but a repo-wide check found zero imports of it
   outside its own file. `app-routing.module.ts` currently has exactly one route (`/auth`,
   intentionally public, lazy-loaded) — T063 is the first feature module in the app, so
   there is no protected route yet for the guard to actually stand in front of. The risk
   isn't today's code; it's that the next feature route ships without
   `canActivate: [AuthGuard]` simply because nothing in this codebase demonstrates the
   wiring pattern yet.
   Fix: the first ticket that adds a real protected route must add
   `canActivate: [AuthGuard]` to that route's `loadChildren` entry in
   `app-routing.module.ts`, and should manually re-verify AC2 end-to-end at that point
   (navigate to the protected path while logged out → redirected to `/auth/login`).
   [resolved: T109] — Phase 18 (added 2026-10-29) now exists ahead of T064 specifically to be
   this first protected route (ProfileSetupComponent, mandatory onboarding) — its own ticket
   text requires wiring `AuthGuard` there. T064 remains affected only as a consumer that must
   follow the same pattern T109 establishes, not as the one introducing it.
   Affects: T109 (introduces the pattern), T064 (Radar UI — must follow it).

## From T063/T109 discussion (Identity Verification)

1. **[resolved: T110]** Identity Verification (Figma Screen 05) had no frontend ticket. Confirmed
   non-blocking (REQUIREMENTS.md §1 marks it explicitly optional, and `IdentityBadge` is tracked
   separately from `IsOnboardingComplete`/Discovery visibility), so Tech Lead decision
   (2026-10-29) was to ticket it as Phase 19 / T110, sequenced last — after every other Phase
   11/18 ticket — rather than inserted early the way Phase 18 was. Entry point is
   Profile/Settings (T070), per T110's own spec.
   Affects: T070 (hosts the entry point), T110 (builds the screen).

2. **Concurrent 401s each trigger their own independent `/auth/refresh` call — no
   "single refresh in flight" dedup.** `AuthInterceptor.intercept` (`auth.interceptor.ts`)
   has no guard against multiple simultaneous 401'd requests each calling
   `AuthService.refreshToken()` on their own. Each individual call still correctly
   "attempts refresh, then logs out on failure" (AC3 is met per-request), but a screen
   that fires several parallel authenticated calls at the exact moment the access token
   expires generates N redundant backend refresh calls instead of one. Two concrete
   consequences once a multi-call screen exists: (a) wasted RSA sign/verify work on the
   backend per redundant call, and (b) `RefreshTokenPolicy`'s 10-requests/min-per-IP
   ceiling (`RateLimitPolicies.cs`) can be exhausted by the burst itself, causing one of
   the N refresh calls to get a 429 and incorrectly log the user out even though their
   refresh token was perfectly valid — just rate-limited by the client's own fan-out, not
   by actual abuse.
   Fix: standard refresh-interceptor pattern — an `isRefreshing` flag plus a
   `Subject`/`BehaviorSubject<string | null>` in `AuthService` or `AuthInterceptor` that
   queues concurrent 401'd requests behind the one in-flight `refreshToken()` call, then
   releases them all with the single new token once it resolves.
   Affects: T067 (Connection Request Flow), T068 (Chat UI) — first screens likely to fire
   multiple concurrent authenticated calls near token expiry.

## From T064 (Radar UI Component)

1. **`discovery-service`'s `UserCardResponse.java` doesn't return rating, destination,
   "leaving in X min", route-match %, or preferred language — but FIGMA_SPEC.md Screen 09
   and T064's own ticket spec both require every discovered-user card to show all five.**
   Confirmed by reading `UserCardResponse.java` directly: it carries only `id`, `name`,
   `photo_url`, `identity_badge`, `distance_km`, `unavailable`. Two distinct causes worth
   separating:
   - The record's own doc comment says rating/trust_score was deliberately left off because
     "Rating Service ... is Phase 7 and does not exist in this codebase yet." Rating Service
     (T041-T046) has since shipped — that comment is now stale, and the gap it describes
     could be closed by having `UserServiceClientImpl`/a new client call Rating Service's
     `TrustScoreController` and fold the result in.
   - `destination_label`/`leaving_in_minutes`/`route_match_percent`/`preferred_language`
     were never part of the contract at all. `ScanStartRequest` carries the CALLER's own
     destination/departure_time, but nothing propagates the matched CANDIDATE's equivalent
     values back out through `UserCardResponse` or `ScanQueryServiceImpl`.
   Per this project's "no fabricated data for a feature that doesn't exist server-side"
   convention (the same rule `UserCardResponse`'s own comment invokes), the Angular side
   (`DiscoveredUserCardDto` in `radar.models.ts`) models all five as optional fields and
   `UserCardComponent`'s template `*ngIf`s away any row the payload doesn't carry, rather
   than inventing a value. AC "User card renders all required fields" is therefore only
   fully exercisable once this backend gap closes.
   Affects: whichever future ticket extends `UserCardResponse` (natural candidates:
   T066 Discovery Filters Panel, since it already touches the candidate-filtering path, or
   a dedicated Discovery/Rating integration ticket) — no specific task ID yet in
   PROGRESS.md/SPECS.md.

2. **No bearing/direction field exists on `UserCardResponse` either**, so a discovered
   user's position on the radar's rings cannot be placed by their true compass direction
   from the caller — only `distance_km` (radial position) is a real, backend-given number.
   `RadarComponent.dotPosition()` uses a stable, id-derived angle (golden-angle spacing)
   purely for visual separation between dots, documented in that method's own comment as
   NOT representing real bearing. `ScanQueryServiceImpl` already computes bearing
   server-side for its own route-overlap filter (REQUIREMENTS.md §3) — it is simply never
   returned to the client.
   Affects: whichever future ticket extends `UserCardResponse` to add a `bearing_degrees`
   field (same natural candidates as finding #1 above, since both are the same DTO).

3. **`RadarComponent.startScan()` sends the caller's CURRENT position as
   `ScanStartRequest.destination_lat/destination_lng`, not a geocoded destination.** Screen
   06 calls for "Destination input with map pin icon," which implies a Google Maps
   Platform places-autocomplete picker (CLAUDE.md lists Google Maps Platform as this
   project's maps stack) — no such component exists anywhere in this codebase yet, and
   building one was out of T064's own "Key files to create" list. Using current position is
   a deliberate, documented stand-in (see the inline comment at the `destination_lat`/
   `destination_lng` call site) so Start Scan is genuinely end-to-end functional against the
   real `discovery-service` today, rather than this ticket blocking on an unbuilt Maps
   integration — but it means a scan's actual filter behavior (radius/route-overlap against
   the typed `destination_label`) is only correct when the user's current position and
   their real destination happen to coincide.
   Affects: whichever future ticket builds a real Google Maps Platform destination picker
   (no specific task ID yet in PROGRESS.md/SPECS.md — CLAUDE.md lists the Maps stack but no
   ticket implementing it has shipped).

4. **A hard tab/browser close while a scan is active never reverts `status` to
   "unavailable" or calls `POST /scan/stop`.** `RadarComponent.ngOnDestroy()` correctly
   handles the in-SPA case (navigating to a different route while scanning), but a genuine
   tab/browser close fires neither Angular's `ngOnDestroy` nor a reliable synchronous
   network call — `beforeunload` cannot await an RxJS `Observable`/HTTP response. The
   session/status will eventually self-correct (no TTL/expiry mechanism for a `scan_session`
   row was found in discovery-service beyond manual `/scan/stop`, so this is a real,
   unbounded "ghost looking" window, not just a cosmetic delay), but it is an accepted,
   documented gap rather than a fix attempted in this ticket.
   Affects: whichever future ticket adds a scan-session TTL/heartbeat to discovery-service
   (symmetric with T031's connection-request TTL expiry job, but for `scan_sessions`) — no
   specific task ID yet in PROGRESS.md/SPECS.md.

5. **GPS mode badge renders violet in the approved Screen 07 mockup, not green as T064's
   own ticket text describes ("Mode indicator badge: 'GPS' (green) or 'BLE' (orange...")).**
   Per the ticket's own instruction that the mockup is authoritative for Screen 07's visual
   details over the written spec text, `RadarComponent`/`tokens.css`'s `--radar-mode-gps-*`
   tokens match the mockup (violet), not the ticket prose (green). Flagged explicitly here
   rather than silently resolved either way — if "(green)" was the intended design and the
   mockup is itself wrong, tokens.css's `--radar-mode-gps-*` block is the one place to
   change.
   Affects: Tech Lead sign-off before this ticket's QA checklist is run; no code change
   needed unless the sign-off picks the opposite color.

6. **`beginPolling()`'s network-failure fallback (`catchError(() => of(this.discoveredUsers))`,
   added during `/review-task` cycle 1 to stop one bad `/scan/nearby` tick from permanently
   killing the poll loop) renders a sustained discovery-service outage identically to a
   genuine "no one nearby" result — there is no failed/stale indicator distinguishing the
   two.** Consistent with this codebase's existing silent-best-effort convention elsewhere
   (`teardownScan()`'s swallowed cleanup-call errors, `beginWatchingLocation()`'s swallowed
   location-update errors), so not a new defect introduced by the fix, just an existing
   UX gap now also present on this path. Flagged by the reviewer as a UX nicety, not a
   blocker.
   Affects: whichever future ticket adds a shared "stale/offline" indicator pattern across
   Radar's polling surfaces — no specific task ID yet in PROGRESS.md/SPECS.md.

## From T066 (Discovery Filters Panel)

1. **`radius_km` and `departure_window_minutes` are sent in `POST /scan/start` but discovery-service's `ScanStartRequest.java` has no such fields.** Radius and window come only from `discovery.radius.km` / `departure-window-minutes` in `application.yml`, so the 0.5-5 km slider and the +-15/30/60 window are inert server-side. Spring Boot's default Jackson ignores the unknown properties so the request is safe, but users will see a "5 km" setting that does nothing. Flagged by a comment in `radar.models.ts`.
   Affects: a discovery-service backend ticket (extend `ScanStartRequest` + the scan/nearby query to honour the per-session radius and window, validated against sane bounds) — no task ID exists yet in SPECS.md; the T025-era discovery-service tickets own this service.

2. **`RadarComponent.applyFilters` resets a stored `womenOnly: true` to false if the `isFemale()` profile lookup transiently failed.** It fails safe (no leak, no wrong data to others) but silently drops the user's choice. Option: only override `womenOnly` when the lookup definitively resolved, or document the trade-off.
   Affects: T067/T068 only if they touch radar profile loading; otherwise whichever ticket next revisits `RadarComponent` gender handling.

3. **A few literal px values (font sizes 13.5/14/15/18px, toggle 44x24/20px, segment height 40px, apply button height 52px) in `discovery-filters-panel.component.css` have no matching token.** `tokens.css` has no typography or control-size tokens; the project rule only bans hardcoded colors/spacing/radii/gradients, so not a violation.
   Affects: any future ticket that adds typography/control-size tokens to `tokens.css` (T065, T067-T069 will build more radar-area UI and could motivate it).

## From T067 (Connection Request Flow)

1. **The ticket's event names do not match the server's, and one event does not exist.** notification-service pushes `RequestReceived` (not `ConnectionRequest`), `RequestAccepted` and `RequestExpired`. There is NO decline push: `ConnectionServiceImpl.declineConnection` writes no outbox row and no `connection.declined` topic exists, so a requester is never told their request was declined (it just sits PENDING until it expires). `NotificationService` subscribes to the real names plus `RequestDeclined` forward-compatibly, so a backend ticket adding `connection.declined` + a `ConnectionDeclinedHandler` needs no Angular change. Until then the "Decline shows correct feedback" AC is met only for the decliner's own toast ("Request declined.") and for expiry.
   Affects: a connection-service + notification-service backend ticket (new Kafka topic + schema in `contracts/kafka`, outbox write in decline, consumer + `RequestDeclined` dispatch) — no task ID yet.

2. **Pushes carry only `connectionId`, no sender identity.** So the in-app banner can only say "Someone nearby wants to connect with you", and the Inbound screen must call `GET /connections/pending` then `GET /user/users/{id}` per sender. The inbound card therefore shows name/photo/badge only; rating, destination, leaving-in and route-match (FIGMA Screen 10) are not available from any endpoint the recipient can call (same root gap as T064 follow-up 1).
   Affects: whichever backend ticket enriches the connection/discovery contract.

3. **`/chat/:connectionId` has no route yet.** `ConnectionFlowService.openChat` navigates there on `RequestAccepted` and after the recipient's Accept; until T068 registers the route the navigation is caught and a fallback toast shows. The param is the CONNECTION id (chat-service keys a room by connection id); T068 should resolve the room from it or decide to use the Mongo chat id from the chat hub's `ChatOpened` push instead.
   Affects: T068 (Chat UI).

4. **SignalR hub reconnect uses a stale token after expiry.** `accessTokenFactory` reads the stored access token on every (re)connect, and a 401 on the initial negotiate triggers `AuthService.refreshToken()`, but a 401 during an automatic reconnect attempt just retries with the same token until some REST call (via `AuthInterceptor`) refreshes it. Fine while the radar polls REST every few seconds; on an idle screen after token expiry the socket could keep failing until the next REST call.
   Affects: a future auth-hardening pass (proactive refresh before expiry).

5. **`@microsoft/signalr` was missing from `package.json`.** Added `^8.0.7` by hand; the Tech Lead must run `npm install` (updates `package-lock.json`).

6. **(Review) Failed first `start()` retries at a fixed 2 s with no backoff and no logout.** `notification.service.ts:170-177` — with a missing/expired token the negotiate 401 triggers `refreshToken()` (fails fast) and the loop repeats every 2 s forever, contradicting the file's own "never hammer" comment. Use the `RECONNECT_DELAYS_MS` ladder and call `authService.clearToken()` (-> login redirect) when the refresh fails.
   Affects: a future auth-hardening pass (same item as follow-up 4); T068 (Chat UI) if it reuses the hub/auth plumbing.

7. **(Review) JWT written to the browser console in non-production builds.** `notification.service.ts:112` configures `LogLevel.Information`, and SignalR's `WebSocketTransport` logs `WebSocket connected to <url>` including `?access_token=<full JWT>`. Use `LogLevel.Warning` (or None) in all builds, or gate Information behind an explicit opt-in flag. The same applies to any hub service T068 adds.
   Affects: T068 (Chat UI — chat hub service must copy the fixed log level, not the current one).

8. **(Review) Small robustness fixes in the connection flow.** (a) `notification.service.ts:128` — `onclose` does not check `this.connection === connection`, so a quick logout/login could let the old socket's close restart the new one. (b) `inbound-request.component.ts:171-173` — after Accept succeeds `isActing` resets and the card stays live until navigation; call `removeCurrent()` or keep `isActing` true so a failed pre-T068 chat navigation does not leave a live Accept button. (c) `connection-flow.service.ts:107` — an empty-string `connectionId` becomes `0` and navigates to `/chat/0`; use `Number(...)` with a `> 0` check.
   Affects: T068 (Chat UI — the Accept -> chat navigation first becomes real here).

9. **(Review) Radar "Request Sent" state never resets.** `radar.component.ts:513` discards `connection_id` from the `POST /connections` response and RadarComponent does not react to `RequestExpired` / `RequestDeclined`, so after an expiry toast that user's card stays "Request Sent" and disabled until the component is recreated, even though the server would allow a re-send. Store `connection_id` per userId and reset the card state on those pushes.
   Affects: next Phase 11 task that touches RadarComponent; the backend decline-push ticket from follow-up 1.

10. **(Review) Requester side has no resync after a reconnect.** Inbound requests are re-fetched from `GET /connections/pending` on every `established$`, but a `RequestAccepted` / `RequestExpired` push missed while the socket was down is never recovered, so the requester can sit on "Request Sent" indefinitely. Also, a redelivered Kafka event can push twice (notification-service records `processed_events` after dispatch), giving duplicate banners/sounds/toasts — consider client-side dedupe by connectionId.
    Affects: a backend ticket exposing the requester's outbound-request status (no task ID yet); T068 (Chat UI) for accept recovery.

## From T068 (Chat UI)

1. **Concurrent token refreshes are not de-duplicated.** `auth.service.ts` `getFreshAccessToken` — when both hubs (chat + notification) reconnect near expiry, each fires its own `POST /auth/refresh`. Harmless today because refresh tokens are not rotated, but it breaks the day rotation is added. Share one in-flight refresh promise. Also remove the stale "plain synchronous getter" comment at `auth.service.ts:123-133` and the redundant refresh in `chat-signalr.service.ts` `refreshTokenIfRejected`.
   Affects: a future auth-hardening pass (same item as follow-ups 4 and 6).

2. **A lost `ChatClosed` push is not recovered while the socket stays up.** `CloseChatRoomService.cs:154-161` swallows a failed `SendAsync` (e.g. Redis backplane down); `established$` never fires, so the user stays in a dead chat and sees a generic "Message not sent". On a send failure / "closed" HubException, re-run `getChatByConnection` and route to rating if `CLOSED`.
   Affects: T069 (Rating Flow entry path), a future chat-service hardening pass.

3. **Hub reconnect can stay on "Reconnecting..." with clock skew or an expired refresh token.** If the device clock is behind, `isNearExpiry` stays false and the automatic-reconnect loop has no 401 handler; a hub-only session never logs out. Read `retryContext.retryReason` in `UnlimitedRetryPolicy` or force a refresh after N failures, and clear the token (login redirect) when refresh fails.
   Affects: a future auth-hardening pass.

4. **15 s room-resolve timeout leaves a dead "not available" screen.** `ROOM_RESOLVE_TIMEOUT_MS` in `chat.component.ts`; a later `ChatOpened` is ignored because `handleChatOpened` returns early when the URL already matches. Re-enter the room on `chatOpened$` while `viewState === 'unavailable'`, or retry the lookup on `established$`.
   Affects: next Phase 11 task touching `ChatFlowService`; T096 (chat-opened confirmation).

5. **Legacy met-closed rooms have a null `closed_reason`** and map to the lenient 'timeout' rating path (Skip offered). Only affects rooms closed before T068.
   Affects: T069 (Rating Flow) — ignore or backfill when rating entry rules are finalised.

6. **Figma Screen 12 gaps:** the "Chat closing in 5 minutes..." grace-period system line (needs a server push or status for the second user), header tap-to-view-profile, and raw px font sizes in `chat.component.css` that should become typography tokens.
   Affects: a Phase 11 polish pass; backend push for CLOSING state (no task ID yet).

7. **Robustness nits:** `loadParticipants` `forkJoin` fails the whole screen if either call errors (degrade to fallback names); `connected` status is emitted before `JoinRoom` resolves (small window where own echo is missed); no `maxlength` on the input and no server-side max message length in `SendMessageAsync`; `POST /chats/{id}/met` and `GET /chats/{id}/messages` still return 403 NOT_A_PARTICIPANT vs 404 (low risk, ObjectIds).
   Affects: T081/T083 test tasks (add coverage), a chat-service hardening pass.

8. **T069 question:** the first user to confirm Met is navigated to rating immediately, before the chat reaches CLOSED, but rating-service validates against `chat.closed`. Confirm the intended flow in the T069 spec before building the rating screen.
   Affects: T069 (Rating Flow).

## From T069 (Rating Flow)

1. **First Met-Successfully confirmer is stranded on the rating screen.** `chat.component.ts:281` calls `openRating('met')` on any 200 from `confirmMet`, even when `BothUsersMet` is false; rating-service rejects with `CHAT_NOT_CLOSED` until the other user confirms, and the met-path screen has no back arrow and no Skip. Navigate only on `bothUsersMet`, or show a waiting state in chat, or add an escape. Needs a tech-lead decision (resolves T068 follow-up 8).
   Affects: Phase 11 polish pass touching `ChatComponent` / `ChatFlowService`; T085 (E2E) should cover this flow.

2. **Timeout-path Submit deviates from FIGMA_SPEC line ~645** ("enabled always on timeout path"): code disables Submit with zero tags because the backend declares `tags` as `@NotEmpty`. Either update FIGMA_SPEC or relax the backend; also reconcile the ticket text ("green" positive tags) with FIGMA Screen 14 (violet), which the code follows.
   Affects: Phase 11 polish pass; T085 (E2E).

3. **Literal `px` font sizes and `max-width: 260px` in `rating.component.css`**, plus `--chat-appbar-height` reused cross-feature. Tokenise typography project-wide (same item as T068 follow-up 6) and introduce a shared `--appbar-height`.
   Affects: Phase 11 polish pass; T070 (Profile + Settings), T071 (Admin Dashboard UI) when they add app bars.

4. **Unavailable-state "Back to radar" does not call `markRatingResolved`**, so a later `ChatClosed` push can re-open the unavailable screen (harmless). Also server error messages (`SELF_RATING_NOT_ALLOWED`, `INVALID_RATING_TAG`) are shown verbatim; consider a code-to-copy map.
   Affects: T072 (Offline State Handling); T081/T083 (add coverage on error mapping).

## From T070 (Profile + Settings)

1. **No first-scan / gender-lock flag and no server-side enforcement.** user-service `GET /users/me` exposes no lock state and `PATCH {gender}` is accepted at any time, so the frontend lock (`genderLocked` in `profile.component.ts`, fail-closed on any non-'unspecified' value) is bypassable via the API, and also via `/profile-setup`, which has no onboarding-complete redirect. Add a `gender_locked` / `first_scan_at` field (set on the first scan, e.g. from a `scan.started` event) plus a 409 rejection in `UserProfileService.UpdateProfileAsync`, then switch `genderLocked` to read that flag. Consider redirecting completed users away from `/profile-setup`.
   Affects: user-service hardening (no task ID yet); T081/T082/T084 (add coverage); T109 (Profile Setup redirect for completed users).

2. **Gender is over-locked versus the spec.** Onboarding requires a non-Unspecified gender, so effectively every user reaching `/profile` is locked immediately, and a mis-tap at setup cannot be fixed before a first scan. Lock copy reads "cannot be changed" instead of the Figma "cannot be changed after first scan". Resolves naturally once item 1 provides a real flag.
   Affects: T109; the user-service lock task from item 1.

3. **`status` is not normalised in `normalizeProfile`** (`user-profile.service.ts`). Backend default is "Unavailable" (capital U) until first written; later writes are lowercase. Safe today because code compares only `=== 'looking'`. Lowercase `status` in the same anti-corruption step, or have the backend emit lowercase.
   Affects: T072 (Offline State Handling); any later task comparing status values.

4. **Photo-fetch `catchError` in `profile.component.ts` (~lines 80-86) can wipe a pending local preview.** If the user picks a file while the initial server-photo fetch is still in flight and that fetch fails, the preview disappears. Add `if (this.selectedPhotoFile) { return EMPTY; }` at the top of the handler, and consider keeping the previous photo (not initials) when the post-save fetch fails.
   Affects: Phase 11 polish pass; T085 (E2E).

5. **Spec scope deviations (documented in the component headers).** Screens 15/16 merged (Save at bottom, no top-bar Save); Trusted badge, rating stars, About and Help rows not built; Screen 18 Notifications/Privacy/About groups not built; desktop two-column layout not built. Also no client-side file-size check (use the backend's `MaxSizeBytes`), and literal px font sizes remain (same tokenisation item as T068/T069 follow-ups).
   Affects: Phase 11 polish pass; T071 (Admin Dashboard UI, shared app-bar/typography tokens).

6. **Women-only state is in-memory only** (`ScanSessionService`, pre-existing T066 design). It resets on reload, so Settings shows OFF with no user action. Persist it server-side or fetch it on load. Related UX note: the Radar "Profile" link leaves `RadarComponent`, whose `ngOnDestroy` tears down an active scan and sets status to unavailable, with no warning to the user.
   Affects: T072 (Offline State Handling); Discovery women-only filter work; Phase 11 polish pass.

7. **Retry / edge-case nits.** A background GET dropped while a status PATCH is in flight is not retried (stale until next focus if that PATCH fails); if the photo upload succeeds but the following PATCH fails, a retry re-uploads the photo; a server body-size-limit rejection (no envelope) shows only the generic error.
   Affects: T081/T083 (add coverage); T085 (E2E).

## From T103 (Report History by Target Endpoint)

1. **report-service.yaml drift on `GET /reports` and `/reports/top-reported`.** The shared `XUserId` parameter is still `required: true`, but `X-User-Id` is now optional on both routes. The 400 response reuses the generic `BadRequest` ("Validation failed.") and never names `MISSING_REQUIRED_INPUT` or the missing-`X-User-Role` case. The new 400 is also undocumented on `/reports/queue` and `POST /reports`, which now return it.
   Affects: next contract-backfill / `/validate-contracts` pass; T091 (shared exception handling).

2. **Stale comments.** `ExceptionHandlingConfig.java:29-33` (shared-java-lib) still says a missing `@RequestHeader` falls through as a raw 500, which is now false for report-service. `ReportExceptionHandler.java:18` says "the two exceptions below" but the class has four handlers.
   Affects: T091 (shared exception handling); reminder-dotnet-exception-handling-parity revisit.

3. **`ReportExceptionHandler.java` is LF while sibling files are CRLF.** Git normalizes on commit (`core.autocrlf=true`), so committed content is unaffected; convert for working-tree consistency.
   Affects: next edit to report-service.

4. **`Comparator.comparing(Report::getCreatedAt)` in `ReportServiceImpl.getHistoryForTarget` NPEs on a legacy document with null `createdAt`.** Today's writes always set it. Use `Comparator.nullsLast` if older data is ever imported.
   Affects: T081/T083 (add coverage); any report-service data migration.

5. **Missing-input handler duplicates a gap that belongs in shared-java-lib.** `MissingServletRequestParameterException` / `MissingRequestHeaderException` -> 400 is only in report-service; the other four Java services still return 500 for these. Also still 500 in report-service: `MethodArgumentTypeMismatchException` (`?days=abc`) and `HttpMessageNotReadableException` (malformed JSON on `POST /reports`).
   Affects: T091 (shared exception handling); T108 follow-ups.

6. **RISK: `getReportsToday` shares the `reportService` circuit breaker with healthy calls.** Its unfiltered `GET /reports` (T060) now always returns 400 and counts as a failure. Each `/admin/stats` load adds one failure plus one success (50% failure rate at the 50% threshold, window 10), so after about 5 dashboard loads the breaker opens for 30 s, making `getTopReported` and `getReportHistory` degrade even though report-service is healthy. Fix: give `getReportsToday` its own breaker instance (e.g. `reportServiceToday`), ignore `WebClientResponseException.BadRequest`, or stop making the call to a nonexistent endpoint (add a real report-service stats-today endpoint like the T107/T108 companions). This directly affects the T071 stats dashboard, which polls `/admin/stats` every 60 s.
   Affects: T071 (Admin Dashboard UI - stats polling will trip it); T060 follow-up; a new report-service "reports today" endpoint ticket.

## From T071 (Admin Dashboard UI)

1. **Unknown account status offers a destructive Suspend button.** `user-detail.component.ts` `action` getter returns `'suspend'` for any status that is not `suspended`, so a future status such as "Banned" would still show Suspend. Offer actions only for `active`/`suspended`; show the neutral note otherwise.
   Affects: T071 polish pass; T081/T083 (add coverage).

2. **`card()` / `isScoreUnavailable` use `=== null`.** A missing (`undefined`) field renders a blank number instead of "Unavailable". Use `== null`.
   Affects: T071 polish pass.

3. **Suspend partial-failure has no retry path in the UI, and the server message contradicts it.** `ConnectionServiceUnavailableException`'s message says "retry this request ... retrying is safe", but after a 503 on suspend step 2 the page reconciles to Suspended and offers only Reinstate. `PARTIAL_WRITE_HINT` also says "the page was refreshed" before the refresh has finished. Either add a "Re-run suspend" action for a suspended user whose last attempt failed, or reword the server message.
   Affects: T071 polish pass; T057/T102 (admin-service suspend orchestration message wording).

4. **`describeAdminError` renders `.message` from any thrown object**, including a client-side `TypeError`. Only trust `.message` when `.code` is a string; otherwise use the generic fallback.
   Affects: T071 polish pass.

5. **`SuspendResponse.status` / `ReinstateResponse.status` are ignored** (they arrive capitalised, "Suspended"/"Active"). If anything ever starts comparing them, pass through `normaliseStatus` first.
   Affects: T071 polish pass.

6. **Inaccurate comments.** The guard/routing comments say a non-admin "never downloads AdminModule's code". With the Angular service worker's `ngsw-config.json` prefetching `/*.js` in production, the admin chunk is cached for everyone; `canMatch` still prevents navigation and execution. Adjust the comments.
   Affects: T071 polish pass; the PWA / service-worker ticket (ngsw-config review).

7. **`AdminService` subscribes to `AuthService.isAuthenticated$` and never tears it down.** Harmless for a module-lifetime singleton; make intent explicit with `ngOnDestroy` or `takeUntilDestroyed`. Related residual: logging in as a different user without logging out does not clear the cached queue snapshot (`storeToken` emits `true`).
   Affects: T071 polish pass; any ticket adding account switching.

8. **Admin-service logs the suspend/override `reason` free text at INFO** (`ReviewQueueController.java:95`, `AdminTrustScoreController.java:35`). Free text can contain personal data; log the reason length or drop it.
   Affects: T057/T058 follow-up; T091 (shared exception handling / logging conventions).

9. **Figma conformance gaps.** (a) Raw sizes instead of tokens: `max-width: 420px` (`admin-shared.css`), `280px` (`queue-list.component.css`), `240px` (`user-detail.component.css`), a `1.5px` border, `letter-spacing: 0.04em`. (b) Screen 21 lists phone, join date, badge level and request limit, and the queue's "Last Report" column; the UI omits or relabels them (the queue column shows "Suspended X ago") because admin-service does not return the data. Promote the widths to tokens; add the fields to admin-service's DTOs if the spec stays.
   Affects: T071 polish pass; T057/T059 (admin-service DTO fields).

10. **Trust-score override verification edge cases** (`user-detail.component.ts`). (a) `pendingOverride` clears in `next` before the verification GET returns, so a second override can be submitted in that window with an unverified `rollbackTo`. (b) The Reinstate button is not disabled while an override is pending (html ~159). (c) `LoadRequest` carries no userId, so a route-param change mid-override would compare another user's score. (d) A null re-fetched score shows the "Rating Service does not persist..." toast even when the real cause is Rating Service being unreachable. (e) The 0.01 tolerance false-warns if the backend rounds an unrounded input. Fix: clear `pendingOverride` after verification settles, carry userId in `LoadRequest`, disable Reinstate during override, distinguish "unreachable" from "not stored".
    Affects: T071 polish pass; re-check when T058's Rating Service write ships.

11. **Override endpoint is a stub, yet T058 is `[x]`.** `RatingServiceClientImpl.overrideTrustScore` only logs and echoes; Rating Service has no `PATCH /trust/:userId`. The UI now verifies by read-after-write, so it always shows the "not stored" warning until that endpoint exists. The green success path cannot be exercised yet.
    Affects: T058 (reopen or add a Rating Service trust-write task); T071 QA step 12.

12. **No code path issues an admin JWT.** `user-service/Services/JwtIssuer.cs:108` hardcodes `role = "user"` and the refresh path re-issues "user". The admin UI is unreachable except with a hand-minted RS256 token (which loses admin on refresh). End-to-end QA of T071 depends on this.
    **RESOLVED:** `IRoleResolver`/`ConfigRoleResolver` + `Admin__UserIds` env var (`ADMIN__USERIDS` in `.env`); `JwtIssuer` takes the role from the resolver, so refresh keeps it. Remaining upgrade: persisted Role column + EF migration for runtime revocation.
    Affects: T016/T017 (user-service auth); T102 (admin role provisioning); T071 manual QA.

13. **admin-service lacks `spring-boot-starter-validation`**, so `@NotBlank`/`@Valid` on suspend reason and override score are not enforced server-side; the UI's reason-required and 1-5 checks are the only guard.
    Affects: T057/T058 follow-up; T091 (shared exception handling).

## From T117 (Frontend Container (nginx) & Cloud Build Configuration)

1. **`add_header ... always` stamps error responses with the immutable cache header** (`src/frontend/nginx.conf` lines 55, 63, 92). The `map` classifies by filename, so a 404 for a missing hashed file (for example an old chunk after a deploy) is sent with `public, max-age=31536000, immutable`. `always` is only needed for non-2xx/3xx responses and is harmful here: a browser can cache that 404 for a year, and a rollback that reuses the same deterministic hash would replay the cached 404. Installed phones are mostly shielded because the service worker prefetches the build; exposed users are first-time visitors in the 30 s before the service worker registers. Fix: drop `always` on those three lines, rebuild and re-run QA step 10.
   **RESOLVED 2026-12-10:** `always` removed from all three `add_header` lines in `nginx.conf` and a teaching comment added above the `map`. Needs a rebuild and QA step 10 to confirm.
   Affects: T117 itself; T122 (the build that publishes the image).

2. **`ngsw-config.json` `/api/**` data group goes live for the first time under `cloud`.** Under `production` the API base is an absolute host, so the pattern never matched. With the relative `/api` base it now caches GET responses (chat messages, `/api/chat/chats/by-connection`, `/api/connection/connections/active`, discovery reads) for up to 1 h with a 5 s timeout fallback to stale data. That conflicts with the angular-pwa skill rule "never cache /discovery/*, /chat/*", with ephemeral chat, and cached responses survive logout. Fix: narrow or remove the data group, or exclude `/api/chat`, `/api/discovery`, `/api/user`, `/api/connection`; decide which GETs, if any, may be served stale.
   Affects: T119/T120 (before the stack goes public); T124 (first deploy and phone test); a small frontend follow-up ticket for `ngsw-config.json`.

3. **nginx version disclosure.** No `server_tokens off;`, so the `Server` header and default error pages show the nginx version. Consider `absolute_redirect off;` as well (redirects behind a proxy can leak the internal port).
   Affects: T117 (optional) or T120 (Caddy edge).

4. **No browser security headers** (`X-Content-Type-Options`, `Referrer-Policy`, frame-ancestors/CSP). Caddy is the natural single place. Caveat for later: an `add_header` inside a location drops any server-level `add_header` lines in nginx.
   Affects: T120.

5. **`.dockerignore` should also exclude `.env*`** as a defensive measure so a stray env file in `src/frontend` can never be copied into the build stage.
   Affects: T117 (optional).

6. **Base images are unpinned** (`node:22-alpine`, `nginx:alpine`), so rebuilds are not reproducible. Pin to a version or digest in CI.
   Affects: T122.

7. **T119 healthcheck for `web` must use busybox `wget` against `127.0.0.1`**, not `curl` and not `localhost` (the Dockerfile comment already says so).
   Affects: T119.

## From T126 (Gateway Real Client IP Behind Caddy)

1. **Production compose must keep the gateway unpublished (no `8080:8080`).** The trust default `172.16.0.0/12` is only safe because nothing outside the Docker networks can reach the gateway. Local `docker-compose.yml` does publish 8080, so a local caller can choose its own rate-limit bucket via `X-Forwarded-For` (accepted for dev).
   Affects: T119, T120.

2. **Compose must not emit empty-string values for `ForwardedHeaders__*`** (for example `ForwardedHeaders__KnownProxies__0=${VAR:-}`): an empty entry makes the gateway fail fast at startup, by design. Omit the variable instead.
   Affects: T119.

3. **Redundant `using Microsoft.AspNetCore.Builder;`** in `api-gateway/Program.cs` (line 2) and `Configuration/TrustedProxyOptions.cs` (line 2); the Web SDK implicit usings cover it. Cosmetic.
   Affects: T126 (optional cleanup).

4. **Gateway trust range is wide on purpose**: `172.16.0.0/12` trusts every container on the host's Docker networks, not only Caddy, and the `/0` guard does not reject other very wide prefixes (for example `/1`). In T119/T120, consider narrowing to the `edge` network's subnet or pinning Caddy's address via `KnownProxies`. Also verify the real subnet with `docker network inspect`.
   Affects: T119, T120.

5. **AC2 (untrusted sender) and AC3 (`X-Forwarded-Proto` -> `Request.Scheme`) cannot be exercised from localhost** (loopback is trusted by default; no endpoint echoes the scheme). Re-verify both through the real Caddy once T120 is up.
   **Update 2026-12-23 (first manual deploy, `docs/deploy/FIRST-DEPLOY.md` step 19):** AC2 is now verified through the real Caddy: 12 sign-in calls with 12 different forged `X-Forwarded-For` values gave ten non-429 responses (502, user-service not running) then `429 429`, so the forged header was discarded and all calls shared one bucket. AC3 (`X-Forwarded-Proto` -> `Request.Scheme`) is still NOT verified; no endpoint echoes the scheme.
   Affects: T120, T124.

6. **.NET 10 migration:** `HttpOverrides.IPNetwork` / `ForwardedHeadersOptions.KnownNetworks` become obsolete in favour of `KnownIPNetworks`.
   Affects: future .NET upgrade (none scheduled).

## From T120 (Caddy Edge Proxy & Automatic TLS)

1. **Caddy access log records the SignalR `?access_token=` JWT.** Browser WebSockets cannot set an `Authorization` header, so the hubs receive the JWT as a query parameter (`JwtValidationMiddleware.cs:239-255`), and the Caddyfile `log` block writes the full request URI to `docker logs caddy`. Add a filter encoder that redacts the `access_token` query value (`format filter { wrap json; request>uri query { replace access_token REDACTED } }`). Not exposed in today's slice (no hubs), but fix before the `full` profile goes live. Affects: T124, T125.
2. **`.env.prod.example` ships `ACME_EMAIL=ops@example.com`, which Let's Encrypt rejects at account registration.** Add a comment that a real, deliverable address is required; have the deploy tooling reject `@example.com`. Affects: T121, T123.
3. **Real-client-IP attribution is not proven end to end.** The forged-header test shows forged values are not believed, but cannot distinguish "gateway keys on the real client" from "gateway keys on Caddy's address". Run QA step 9 (a second network is not throttled while the first is) and confirm `docker network inspect karwan_edge` falls inside `172.16.0.0/12`. Affects: T124, T126 follow-up item 5.
4. **WebSocket upgrade through `/api` and `X-Forwarded-Proto` -> `Request.Scheme` are not exercised.** Neither can be tested until a hub service runs. Add a `wss` connect test to the deploy smoke test when a hub is available. Affects: T123, T125.
5. **Align the upload cap across layers.** `IdentityVerificationService.cs:43` only checks `Length == 0` (no size limit) and camera selfies are often 3-12 MB, while Caddy caps bodies at 6 MB (`MAX_REQUEST_BODY`) and answers with a bare `413`, not the `{ code, message, traceId }` envelope. Decide a selfie limit, downscale client-side, handle `413` in the SPA, and keep `MAX_REQUEST_BODY` at least as large as the largest legitimate body. No Phase 20 ticket owns the selfie side. Affects: T124 (edge config), future selfie-screen work.
6. **Standalone `caddy validate` was never run.** Caddy booting on the real host proves the file parses, but record the RUNBOOK command once (QA step 1); CI could run it on Caddyfile changes. Affects: T121, T125.
7. **Optional: set `GOMEMLIMIT` (for example `40MiB`) on the 48 MiB caddy container** so the Go GC stays inside `mem_limit` during certificate issuance or renewal spikes. Affects: T124.

## From T119 (Production Compose Stack)

1. **Unedited placeholders pass the fail-fast guards.** `INTERNAL_SERVICE_KEY=CHANGE_ME_long_random_string` and `BLE_TOKEN_HMAC_SECRET=CHANGE_ME_long_random_string` are non-empty, so `${VAR:?}` accepts them; a `.env` copied from the example and not fully edited would run with publicly known secrets. Compose cannot detect this, so add a pre-flight that refuses to proceed if `.env` contains `CHANGE_ME`, the example owner, or `IMAGE_TAG=0000000`. Affects: T123 (deploy.sh pre-flight), T121 (how `.env` is assembled from secrets), T124.
2. **A host `.env` must hold placeholders for every full-profile required variable** (BLE, FCM, the three Java DB URL/user/password sets), because Compose interpolates the whole file before profile filtering. If `.env` is generated from slice secrets only, `config` fails on the 1 GB host. Affects: T121, T123.
3. **`user-service` -> `kafka` with `required: false` has never run on a real engine** (the host has only started `web`, `api-gateway`, `caddy`; `user-service` waits on the Azure database). Verify with `docker compose up -d --dry-run` on the host (QA step 5). Affects: T123, T124.
4. **Hex trap in `GC_HEAP_HARD_LIMIT_*`.** The value is read as hex; a decimal byte count silently becomes a limit about 100 times larger and the cap stops working. Document with a worked example and add a pre-flight regex. Affects: T121 (docs), T123, T125.
5. **Full-profile runtime items could not be verified without running containers:** `/bin/bash` in the `apache/kafka` image for `kafka-init`, the `KAFKA_*` broker config names, the mongosh healthcheck spawning a Node process every 30 s inside the 768m limit, Mongo accepting `--wiredTigerCacheSizeGB 0.25`, and Redis accepting container connections with no `bind`/`protected-mode` line. Add a smoke-test checklist for the first `COMPOSE_PROFILES=full` start. No Phase 20 task owns this yet. Affects: the task that first enables the full profile, or T125.
6. **`user-service` GC hard limit (145 MiB) may be tight** during 5 MB photo uploads and Azure Face calls; re-tune with `docker stats` during the real upload test. Affects: T124, T125.
7. **`docker compose config` (without `--quiet`) and `docker inspect` print every secret in plaintext.** The deploy script and CI logs must never echo them, and CI must mask the secrets. Affects: T121, T122, T123.
8. **Stale copied comments:** `redis.conf` still says "No persistence (dev only)", "local dev (T008)" and mentions SQL Server; `mongo-init/*.js` keep T007 dev wording. Cosmetic; update on the first full bring-up. Affects: none (documentation pass).
9. **T119 AC2 wording:** "`jobs` lists only `user-service-migrate`" cannot be literally true because the slice is always listed; read it as "adds only `user-service-migrate`". Affects: ticket text only.

## From T116 (Cloud Database Resilience & Migration Job)

1. **The 24 h timers are not anchored to the 03:00 window.** `OUTBOX_RELAY_SAFETY_POLL_MS=86400000` (connection, rating) and `BLE_CLEANUP_INTERVAL_MS=86400000` (discovery) are `fixedDelay` values counted from process start, so a container that starts at 14:07 queries SQL at about 14:07 every day: an extra database wake outside the 03:00 window. Only the connection expiry sweep supports cron. Accept a cron-or-digits value for these two as well (the same `SchedulingConfigurer` approach), or add an `initialDelay` to the next 03:00. Until then, "no query outside 03:00" holds only for the expiry sweep and the liveness probes. Affects: T119, T123, T124 (cloud env values), and the AC7 24 h observation.
2. **Events stranded by a Kafka outage wait for the next commit or up to 24 h.** With the safety poll at 24 h, a row that failed to publish while Kafka was down is only retried on the next outbox write, a restart, or the next poll. A `connection.accepted` lost this way leaves the chat unopened. Consider one bounded retry drain (for example 30 s later) when a drain publishes fewer rows than it fetched, so SQL is touched only when work is known to be pending. Affects: T124, T125 (when Kafka and the full profile go live).
3. **Migration job and a paused database (CONFIRMED on real Azure, 2026-12-30).** `AppDbContextFactory` has no retry. The first run against a paused `UserServiceDb` failed immediately with SQL error 40613 ("Database ... is not currently available"); the driver did not retry it even with `Connect Timeout=90;ConnectRetryCount=5;ConnectRetryInterval=10` in the connection string, because Azure answers the first logins during a resume with that error instead of holding the connection (the bundle uses EF's default no-retry execution strategy). The failed attempt did start the wake-up, and a second run a minute later applied all migrations. `ConnectRetryCount` therefore does not solve this: wrap the job in a retry loop in `deploy.sh` (for example 4 attempts, 30 s apart), or add a retrying execution strategy to the design-time factory. Until then, run it by hand twice (the RUNBOOK documents the loop). Affects: T123 (deploy script), T124.
4. **Verify `IProducer.Dispose` on a configured-but-dead broker.** Shutdown time of `user-service` with `KAFKA_BOOTSTRAP` set to an unreachable broker was not checked (QA step 17). If `docker stop` hangs the full 10 s, tune the producer flush or timeout. Affects: T124.
5. **Docs nits.** The scheduler comment and YAML do not say that a blank or `0` `CONNECTION_EXPIRY_SCHEDULE` fails startup (`0` becomes a zero-length fixed rate and cannot be used to disable the sweep). The YAML comments quote 15 s as the driver's default `loginTimeout`; that figure comes from the ticket and is unverified. Affects: T119 (env documentation).
6. **Boundary at exactly `expiresAt == now`.** The list and count queries use `ExpiresAtAfter` (strict), the stale-settle query uses `Before`, and `isPastDeadline` uses `isBefore`. For one clock tick a row can be hidden from the list but still accepted. Negligible; harmonise if the queries are touched again. Affects: connection-service maintenance, T084 (service tests).
7. **Local behaviour change worth knowing.** EF retry is now on in the local `user-service`: with local SQL down, the first request can hang for the retry delays before returning a 500. Intended, no action. Affects: none.
8. **Cold-start UX on the first request after a pause (observed 2026-12-30).** The first Google sign-in after the database had paused took far longer than usual (the service's EF retry waited out the resume) and then succeeded. That is the designed behaviour, but the user sees a long spinner with no explanation. Consider a "waking up, one moment" message in the web app when a request exceeds a few seconds, and check that no gateway or web-app timeout is shorter than the resume. Affects: T124 (smoke test: record the actual first-request time), a later frontend ticket.
9. **Memory on the 952 MiB host after sign-in and the radar page (2026-12-30).** With web, api-gateway, caddy and user-service running: used 432 MB, available 519 MB, swap used 247 MB (it was 128 MB before user-service started). Headroom exists but swap is rising. Re-measure after each service added; the real `discovery-service` plus Redis needs this number before it is switched on. Affects: T124, T125.

## From T081 (Unit Tests: Java Services)

Findings from the rating-service pass; later passes (connection, discovery, report, admin) append below.

1. **Client mistakes come back as HTTP 500 `INTERNAL_ERROR` from the shared `GlobalExceptionHandler`.** `shared-java-lib`'s `GlobalExceptionHandler` only maps `MethodArgumentNotValidException` (400) and a catch-all `Exception` handler (500). Everything Spring MVC would normally answer with a 4xx falls into the catch-all. Verified with a throwaway `@WebMvcTest` probe against rating-service: `GET /trust/abc` (non-numeric path id, `MethodArgumentTypeMismatchException`) gives 500; `POST /ratings` without the `X-User-Id` header (`MissingRequestHeaderException`) gives 500; `POST /ratings` with malformed JSON (`HttpMessageNotReadableException`) gives 500. Each should be 400 with a specific code (for example `MALFORMED_REQUEST`, `MISSING_HEADER`). Impact is low behind the gateway (it always injects the header and the UI sends valid JSON), but every 500 here also logs a full stack trace at ERROR and would page anyone alerting on 5xx. Fix once in `shared-java-lib`, then add the matching assertions to each service's `@WebMvcTest` slices. No test pins the current 500 behaviour on purpose. Affects: T003 (shared-java-lib), every Java service; T081 remaining passes should check the same three cases per controller.
2. **The Trusted-badge boundary in the ticket ("4.5 with 10 ratings") cannot be reached exactly.** Per-rating values are whole numbers and the weights are 1..n, so the weight total is n(n+1)/2; for n = 10 that is 55 and a score of exactly 4.5 would need a weighted sum of 247.5. `TrustScoreCalculatorTest` therefore tests the score boundary (4.5 exactly, and just under) with 12 ratings, and the rating-count boundary (10 vs 9) with perfect ratings. Not a bug, a ticket-wording note. Affects: T043 spec text.
3. **`TrustScoreCalculator` throws `NullPointerException` on a snapshot with a null `occurredAt`.** `Comparator.comparing(RatingSnapshot::occurredAt)` has no null handling, and `TrustScoreRecalculationServiceImpl.toSnapshot` feeds it `Rating.getCreatedAt()`, which is mapped `insertable = false, updatable = false` (database-assigned). Rows read back from the database always have it, so this is only reachable if a freshly built, unsaved `Rating` is ever fed to the calculator. No test added (it would document a hypothetical). Affects: T043/T044, only if the recalculation path is ever changed to include unsaved ratings.

Connection-service pass (appended after the rating-service findings above).

4. **connection-service has the same shared `GlobalExceptionHandler` 500s as item 1.** Verified with a throwaway `@WebMvcTest` probe (deleted afterwards) against `ConnectionController` and `AdminConnectionController`: a non-numeric path id (`GET /connections/abc`, `POST /connections/abc/accept`, `PUT /admin/connections/users/abc/expire-active`) gives 500; a missing `X-User-Id` header (`GET /connections/pending`, `POST /connections`) gives 500; malformed JSON body gives 500; a non-numeric `X-User-Id` value gives 500; and a wrong `Content-Type` (`text/plain` on `POST /connections`) gives 500 instead of 415. Same root cause as item 1, fix once in `shared-java-lib`, then add the assertions to `ConnectionControllerTest` / `AdminConnectionControllerTest`. No test pins the 500s. Affects: T003 (shared-java-lib), T029-T034 controllers.
5. **`TrustScoreUpdatedConsumer` does not range-check `request_limit` (T033 follow-up, pinned not fixed).** A negative value from a buggy producer is written into the cache as-is. Today it fails safe (a negative limit behaves like 0 because `pendingCount >= limit` is always true, so the user is throttled), but it also hides a producer bug. The test `onTrustScoreUpdated_should_currently_cache_a_negative_limit_without_validation` documents current behaviour; if a guard (skip or clamp, plus a log line) is added, update that one test deliberately. Affects: T033, rating-service producer contract.
6. **Both connection consumers log the whole event object on a missing-field skip (T033 follow-up, not fixed).** `log.error("... missing required field, skipping: {}", event)` prints the full record (for `trust.score.updated` that includes `new_score` and `badge_level`). Low sensitivity today, but it sets a precedent of logging payloads; log only the event id and which field was missing. No test asserts log output. Affects: T033, and the same pattern in other Java consumers.
7. **Ticket wording: "daily limit" is really a pending-outbound limit.** `ConnectionServiceImpl.createConnection` rejects when the user's count of still-open PENDING requests is `>= limit` (limit from Rating Service: 3 throttled, 0 suspended, `Integer.MAX_VALUE` unlimited, local default 5). There is no per-day window. The tests are named for what the code does (`...pending_count_equals_the_limit`). Not a bug; ticket text and the throttle copy in the UI should not say "per day". Affects: T081 spec text, frontend copy.
8. **`InMemoryRequestLimitCache` does not itself catch a failing `RatingServiceClient`.** Fail-open lives entirely in the client adapter's circuit-breaker fallback (`TrustData.fromFallback = true`); if a different `RatingServiceClient` implementation ever threw, the exception would propagate out of `createConnection` as a 500. Fine with today's single implementation, and tested through the `fromFallback` flag; no test pins the propagation. Affects: T045.

Discovery-service pass (appended after the connection-service findings above).

9. **BUG (T106): a non-admin call to `GET /admin/scan/stats` answers 500 `INTERNAL_ERROR`, not the intended 403 `FORBIDDEN`.** `@PreAuthorize("hasRole('ADMIN')")` throws `AuthorizationDeniedException` inside the controller invocation, and `shared-java-lib`'s catch-all `@ExceptionHandler(Exception.class)` (imported by `ExceptionHandlingConfig`) converts it to a 500 and logs a full stack trace at ERROR before Spring Security's `ExceptionTranslationFilter` ever sees it. Consequences: the access is still denied (fails closed, covered by `AdminScanControllerTest.getStats_should_fail_closed_...`), but the client gets the wrong status, and `DiscoveryAuthenticationEntryPoint` / `DiscoveryAccessDeniedHandler` (0% covered) are effectively dead code. Verified by `AdminScanControllerTest` against the real `SecurityConfig` + filter. Three tests that state the intended 403 contract are `@Disabled` with this entry as the reason. Fix once in `shared-java-lib`: add `@ExceptionHandler({AccessDeniedException.class, AuthenticationException.class})` that rethrows (or let the handler skip Spring Security exceptions), then remove the `@Disabled` annotations. The same trap applies to admin-service if it ever moves to method security. Affects: T003 (shared-java-lib), T106.
10. **discovery-service has the same shared `GlobalExceptionHandler` 500s as item 1.** Verified with a throwaway `@WebMvcTest` probe (deleted afterwards) across `ScanController` and `BleTokenController`: missing `X-User-Id` (`GET /scan/nearby`, `POST /scan/stop`, `POST /scan/ble/seed`), non-numeric `X-User-Id`, missing `X-User-Gender` on `POST /scan/start`, malformed JSON (`/scan/start`, `/scan/location`, `/scan/ble/resolve`) and `text/plain` content type all give 500. Same root cause and same fix as items 1 and 4. No test pins the 500s. Affects: T003, T022-T024.
11. **`DiscoveryCacheService.getBlocklist` fails open (T027 #1), pinned not changed, and a Redis write failure makes it worse.** When User Service is down and nothing is cached it returns an empty list, so a user's blocked people can reappear on their radar for the length of the outage. Additionally `cacheBlocklist(...)` sits inside the same `try` as the User Service call, so a Redis WRITE failure discards a block list that was fetched successfully and also fails open. Pinned by `getBlocklist_should_currently_fail_open_...` and `getBlocklist_should_currently_discard_a_fetched_list_...`; update those deliberately if the decision changes (fail closed, or move the cache write out of the `try`). Same shape in `getProfile`: its first Redis `get` and the stale re-read in `degradedProfile` are outside any `try`, so a Redis READ outage propagates out of `getProfile` and fails `/scan/nearby` with a 500, while `getBlocklist` deliberately tolerates the same outage. Not pinned (would document a hypothetical outage path). Affects: T026, T027.
12. **`UserVerifiedEventListener` validates `event_id` but not `user_id` (T025).** An event without `user_id` calls `addEligibleUser(null)` and is then recorded in `processed_events`; with a real Redis set that is at best a null member and at worst an exception on every redelivery. Pinned by `onUserVerified_should_currently_forward_a_missing_user_id_to_the_cache_without_a_guard`. Fix: skip and log, like the missing-`event_id` case. Affects: T025.
13. **Re-instatement does not restore discovery eligibility (T025, already item 5 of the T025 section above), now pinned.** `TrustScoreUpdatedEventListener` only removes a user (limit 0); only `user.verified` adds. Pinned by `onTrustScoreUpdated_should_currently_not_restore_eligibility_when_the_limit_rises_again_after_suspension`. Affects: T025, the admin reinstate flow.
14. **Ticket/follow-up wording corrections, no code change.** (a) The ticket lists the women-only predicate under `ScanFilterService`; in the code it lives in `ScanQueryServiceImpl` (it needs the Redis-stored gender per candidate session), and `ScanFilterService` is geometry and departure-window only. Women-only is tested in `ScanQueryServiceImplTest`; the "gender never leaks" assertion is `UserCardResponseTest` plus the controller tests. (b) The T023 #1 / T025 #2 note that `startScan` has no existing-session guard is stale: `startScan` now ends the caller's open sessions (`endStaleSessions`) before inserting, pinned by `startScan_should_end_the_users_stale_open_session_before_inserting_a_new_one`. The sequence is not atomic (no lock across end-then-insert), so two truly concurrent `/scan/start` calls from one user could still each insert a session; only the sequential case is covered. Affects: T023, T025, T081 spec text.
15. **Test-profile detail worth knowing: `ble.seed.hmac-secret` has no default in `application.yml` by design.** `application-test.yml` reuses the same placeholder name with a throwaway fallback (`${BLE_TOKEN_HMAC_SECRET:...}`), and all three `@WebMvcTest` slices need `@ActiveProfiles("test")` because `@ConfigurationPropertiesScan` binds `BleProperties` even in a slice. `UserServiceClientImpl`'s `@CircuitBreaker` and the private `getBlockListFallback` are AOP-applied and are not exercised by plain unit tests (3 uncovered lines); a context-level test with a failing `WebClient` would cover them. Affects: T081 follow-up phases, T027.

Report-service pass (appended after the discovery-service findings above).

16. **T103 #4 CONFIRMED and pinned, not fixed: `getHistoryForTarget` throws `NullPointerException` on a report with a null `createdAt`.** `Comparator.comparing(Report::getCreatedAt).reversed()` has no null handling. Today every write path sets `createdAt`, so it only bites a legacy or hand-edited Mongo document, but one such document turns the entire admin `GET /reports?reportedId=` call (and the report-history section of admin-service's user-detail page) into a 500. Subtlety found while testing: sorting a ONE-element list never calls the comparator, so the NPE needs at least two reports for the same target, one with null `createdAt`. Pinned by `ReportServiceImplTest.getHistoryForTarget_should_currently_throw_on_null_created_at`. Decision for the Tech Lead: either harden with `Comparator.comparing(Report::getCreatedAt, Comparator.nullsLast(Comparator.naturalOrder())).reversed()` (and flip that one test deliberately), or leave it. No production change made (none sanctioned for report-service). Affects: T103.
17. **report-service half of the shared `GlobalExceptionHandler` 500s (item 1).** Verified with a throwaway `@WebMvcTest` probe (deleted afterwards): `GET /reports/top-reported?days=abc` (`MethodArgumentTypeMismatchException`), malformed JSON on `POST /reports` (`HttpMessageNotReadableException`), an empty body, and `Content-Type: text/plain` all return 500 `INTERNAL_ERROR`. The good news is that `MissingRequestHeaderException` and `MissingServletRequestParameterException` are already mapped to 400 `MISSING_REQUIRED_INPUT` by `ReportExceptionHandler` (the only Java service that does this), and those 400s ARE asserted in `ReportControllerTest`. The remaining 500s share the root cause and fix of items 1, 4 and 10 (fix once in `shared-java-lib`); no test pins them. Affects: T003, T052, T053, T103, T108.
18. **`GET /reports/top-reported` does not validate `days` / `limit` (T108).** They are plain `int` request params with no range check, so `limit=0` or a negative value builds an aggregation with `$limit: 0` / a negative number (verified from the generated pipeline, `$limit: 0`); MongoDB rejects a non-positive `$limit` at execution, which would surface as a 500, and a negative `days` silently moves the window into the future (empty result). Not run against a real Mongo here (no Docker), so the server-side rejection is expected behaviour, not observed. Fix: `@Min(1)` (needs `@Validated` on the controller) or clamp at the boundary, and add the 400 test. Not pinned. Affects: T108.
19. **Admin-only role check is case-sensitive and lives in the controller (T053/T103/T108), fail-closed.** `"admin".equals(role)`: `Admin` / `ADMIN` are rejected with 403. Correct today because the gateway injects lowercase `admin`, but if the gateway or user-service ever emits another casing every admin call to report-service would start returning 403. Covered by parameterised tests (`user`, `Admin`, `ADMIN`, empty). Related: Spring resolves all arguments before the guard runs, so a non-admin who also omits `reportedId` gets 400 `MISSING_REQUIRED_INPUT` rather than 403 (pinned by `getReportHistory_should_report_the_missing_param_before_the_role_check_for_a_non_admin`; flip it deliberately if real Spring Security is adopted). Affects: T053, T103, T108.
20. **Ticket wording corrections for report-service, no code change.** (a) The ticket says `ReportServiceImpl` rejects non-admin with `NotAdminException`; in the code the admin guard is in `ReportController`, and the service never sees a role, so the rule is tested in `ReportControllerTest`, not the service test. (b) There is no `@PreAuthorize` or Spring Security anywhere in report-service, so the discovery `AuthorizationDeniedException` -> 500 trap (item 9) does not apply here and no `@Disabled` contract tests were needed. (c) report-service has no Kafka consumer, no `processed_events` idempotency table and no separate outbox service: the outbox is folded onto the `Report` document (`eventPayload` / `outboxPublishedAt`), so the only Kafka class to test is `ReportOutboxRelay`; the "payload recorded" check is done inside `ReportServiceImplTest` by capturing the saved `Report`. Affects: T081 spec text.
21. **`ReportOutboxRelay` retry back-off is a hardcoded `Thread.sleep` (200 ms, then 400 ms) with no injectable seam.** Each failure-path test therefore takes about 0.6 s (the whole class about 4 s). Acceptable for now; if it ever matters, inject a `Sleeper`/`Clock` or make the back-off a property (also fits the "no hardcoded config" rule). Also: the relay publishes synchronously inside the 500 ms `@Scheduled(fixedDelay)` loop with no cap on total time per round, so a long Kafka outage keeps the loop busy for up to `50 x 0.6 s` = 30 s per round. Not a correctness bug (at-least-once holds), only latency. Affects: T052.

Admin-service pass (appended after the report-service findings above; this is the last of the five services).

22. **admin-service has the same shared `GlobalExceptionHandler` 500s as item 1, and one more variant.** Verified with a throwaway `@WebMvcTest` probe (deleted afterwards) across `ReviewQueueController` and `AdminTrustScoreController`, always with a valid `X-User-Role: admin`: a missing `X-User-Id` header (`POST .../reinstate`, `POST .../suspend`, `PATCH .../trust-score`), malformed JSON, a non-numeric `score` (`"abc"`), an empty body, and `Content-Type: text/plain` all give 500 `INTERNAL_ERROR`. New: a wrong HTTP verb (`POST /admin/queue`, which should be 405) and an unknown path (`GET /admin/nope`, which should be 404) also give 500 for an admin caller. (Path ids are `String` here, so there is no non-numeric-id case.) Same root cause and same fix as items 1, 4, 10 and 17: fix once in `shared-java-lib`. No test pins the 500s. Affects: T003, T057-T060.
23. **The discovery `AuthorizationDeniedException` -> 500 trap (item 9) does NOT apply to admin-service, so no `@Disabled` contract tests were needed.** Admin-service guards by URL in the filter chain (`anyRequest().hasRole("ADMIN")` in `SecurityConfig`), not with `@PreAuthorize`, so denial happens before the controller and `AdminAuthenticationEntryPoint` / `AdminAccessDeniedHandler` really do write the intended 403 `FORBIDDEN` envelope. Proven end to end by `AdminSecurityTest` (all seven routes; wrong role values `user`, `Admin`, `ADMIN`, blank, `admin ` with a trailing space, `root`, `moderator`; 403 comes before body validation; `/actuator/health` is open but `/actuator/env` is not). Ticket wording correction: there is no 401 anywhere - an anonymous caller also gets 403 by design (the entry point writes 403; the gateway owns 401), so there is no 401 test. Do not move admin-service to method security without first fixing item 9.
24. **STALE: T059 #1, T058 (`@NotBlank` inert) and T071 #13 ("admin-service lacks `spring-boot-starter-validation`") are no longer true.** `shared-java-lib` declares `spring-boot-starter-validation`, which reaches admin-service transitively, and `@Valid` is enforced: `ReviewQueueControllerTest` and `AdminTrustScoreControllerTest` prove a blank/missing `reason` or a null/missing `score` is rejected with 400 `VALIDATION_ERROR` and the service (and audit log) is never reached. Only the pom comment (which says the starter is intentionally omitted) is stale; there is no behaviour gap. The one real validation gap remains T058 #1: no range check on `score` (pinned at service and controller level by `..._should_currently_forward_an_out_of_range_score...` / `..._accept_an_out_of_range_score_at_the_http_edge`). Affects: T058, T059, T071 #13 (close them), pom.xml comment cleanup.
25. **Ticket-wording corrections for admin-service, no code change.** (a) `AdminTrustScoreServiceImpl` does not validate the score range and does not record a `trust.score.updated` outbox event; it has no `IOutboxService` dependency. It writes an audit entry (before the call) and forwards to `RatingServiceClient.overrideTrustScore`, which is still a local stub (T058/T071 #11), so the override changes nothing in Rating Service and nothing is published. Tested for what it does: audit-first ordering (an upstream failure still leaves the audit entry), receipt built from the upstream result. (b) The audit log is an in-memory `CopyOnWriteArrayList`: lost on restart and not shared between replicas, and it records overrides Rating Service never stored. (c) The only services that record `trust.score.updated` through `AdminOutboxServiceImpl` are `ReviewQueueServiceImpl.reinstate` and `.suspend`; those are tested (single event id for row and payload, snake_case wire names, reinstate floors the limit at 3, suspend forces limit 0 + `restricted` badge with the score unchanged). Affects: T058, T081 spec text.
26. **T071 #1 CONFIRMED server-side and pinned: there is NO account-status validation in `ReviewQueueServiceImpl`.** `suspend` and `reinstate` never read the target's current status; they ask User Service to set the new one and trust the answer. So suspending an already-suspended user (or one with an unknown status such as `Banned`) re-runs the whole flow (expire-active call, new event id, another `trust.score.updated` in the outbox), and reinstating an already-active user publishes another event. Harmless today because `setStatus` and `expire-active` are idempotent and consumers de-duplicate on `event_id`, but the only guard rail is the UI hiding the button. Pinned by `suspend_should_currently_not_check_the_current_status...` and `reinstate_should_currently_not_check_the_current_status...` (parameterised over `Suspended`/`Active`/`Banned`/blank; each also verifies `getUser` is never called). Decision for the Tech Lead: add a pre-check (read `getUser`, reject with a 409-style error unless suspended/active as appropriate) and flip those tests deliberately, or accept idempotent re-runs. Affects: T057, T059, T071.
27. **T103 #6 CONFIRMED and pinned at three levels, not fixed.** (a) Service: `DashboardStatsServiceImplTest...getReportsToday_keeps_failing` - the "reports today" tile is permanently flagged unavailable and, because a degraded answer is never cached, EVERY `/admin/stats` load re-calls all five upstream endpoints (the 60 s Cache-Aside never engages while any single tile fails). (b) Client: `ReportServiceClientImplTest...without_an_admin_role_header` - `getReportsToday` calls the unfiltered `GET /reports` and, unlike every other call in that class, sends NO `X-User-Role` header, so even if report-service dropped the `reportedId` requirement it would still answer 403. (c) Mechanism: `ServiceClientCircuitBreakerTest...reports_today_failures_should_currently_open_the_breaker_that_report_history_shares` - ten failed `getReportsToday` calls open the shared `reportService` breaker and the next healthy `getReportHistory` is short-circuited without touching the network. Fix options are as listed in T103 #6 (own breaker instance, ignore 4xx, or a real report-service "reports today" endpoint with the header). When fixed, flip those three tests. Affects: T060, T071, T103.
28. **`UserServiceClientImpl.getUser` maps EVERY 4xx to "user not found" (null).** A wrong `INTERNAL_SERVICE_KEY` makes User Service answer 403, which this adapter turns into null, which `ReviewQueueServiceImpl` turns into 404 `USER_NOT_FOUND`: a configuration error looks like a missing user and never trips the breaker. Pinned by `getUser_should_currently_also_return_null_for_a_403_from_a_bad_internal_key`. Fix: treat only 404 as null and let other 4xx throw. Related, already known as T059 #2: `setStatus` on an unknown id throws a raw `WebClientResponseException.NotFound` (pinned) which surfaces as 500. Affects: T057, T102.
29. **Test-profile / coverage notes for admin-service.** `application-test.yml` excludes Mongo (3 autoconfigs) and Kafka only; admin-service is HTTP-only plus one Mongo outbox collection (no SQL/JPA), so nothing else needs switching off, and `AdminServiceApplicationTests` mocks `AdminOutboxRepository`, `MongoTemplate` and `KafkaTemplate`. The five `@CircuitBreaker` fallbacks ARE exercised, by `ServiceClientCircuitBreakerTest` (full context with the five `WebClient` beans replaced by name via `@MockBean(name = ...)`), which also proves the breaker opens after ten failures, is isolated per upstream, and that `getSuspendedUsers` / `setStatus` deliberately have no fallback. That test class boots a second Spring context (about 15 s cold), the only slow test in the module. The `AdminOutboxRelay` `@Scheduled(fixedDelay = 500)` also ticks inside those two contexts against a mocked repository (harmless, returns an empty list). Affects: T081 follow-up phases.
