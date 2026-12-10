# SPECS.md — Karwan Task Decomposition

## How This Works

1. **You review each task spec** — change scope, add constraints, or mark tasks as skip.
2. **Each task is a standalone subagent job** — self-contained enough that an agent can implement it given only this spec + REQUIREMENTS.md + CLAUDE.md.
3. **Dependencies are explicit** — a task cannot start until all its `Depends on` tasks are complete.
4. **Acceptance criteria are the contract** — a task is done only when every checkbox passes.

Start implementation by saying: `implement T001` (or any task ID). Agents will be spawned per task.

---

## Phase Overview

```
Phase 0: Foundation & Contracts         (T001–T005)
Phase 1: Infrastructure                 (T006–T010)
Phase 2: API Gateway                    (T011–T014)
Phase 3: User Service (.NET)            (T015–T020)
Phase 4: Discovery Service (Java)       (T021–T028)
Phase 5: Connection Service (Java)      (T029–T034)
Phase 6: Chat Service (.NET)            (T035–T040)
Phase 7: Rating Service (Java)          (T041–T046)
Phase 8: Notification Service (.NET)    (T047–T050)
Phase 9: Report Service (Java)          (T051–T055)
Phase 10: Admin Service (Java)          (T056–T061)
Phase 11: Angular Frontend              (T062–T072)
Phase 12: Testing                       (T081–T086)
Phase 13: Observability                 (T087–T090)
Phase 14: Saga + Outbox                 (T091–T096)
Phase 15: Transport Layer — Connector Tuning (Bonus) (T097–T101)
```

---

## Phase 0 — Foundation & Contracts

### T001 — Monorepo Scaffold

**Service:** Root  
**Language:** N/A  
**Depends on:** none  
**Skills/Commands:** `mkdir`, `dotnet new`, `mvn archetype`

**Spec:**
Create the top-level folder structure:

```
/ShareConnectSave
  /contracts
    /kafka         ← JSON schema files per topic
    /openapi       ← OpenAPI YAML per service
  /services
    /api-gateway           (.NET 9)
    /user-service          (.NET 9)
    /chat-service          (.NET 9)
    /notification-service  (.NET 9)
    /discovery-service     (Java 21 / Spring Boot 3)
    /connection-service    (Java 21 / Spring Boot 3)
    /rating-service        (Java 21 / Spring Boot 3)
    /report-service        (Java 21 / Spring Boot 3)
    /admin-service         (Java 21 / Spring Boot 3)
  /frontend                (Angular 17)
  /infra
    docker-compose.yml
    docker-compose.override.yml   ← dev overrides (hot reload, volume mounts)
  .editorconfig
  .gitignore
```

Initialize each service as an empty project:
- .NET services: `dotnet new web -n <service-name>`
- Java services: Spring Initializr with Spring Web, Spring Data JPA, Spring Kafka, Validation, Actuator, Lombok
- Angular: `ng new frontend --routing --style=scss`

**Acceptance criteria:**
- [ ] All service folders exist with a compiling empty project
- [ ] `docker-compose.yml` has a stub entry for every service (image: to be built, healthcheck placeholder)
- [ ] `.gitignore` covers .NET, Java, Node, Angular, Docker artifacts
- [ ] `.editorconfig` enforces 4-space indent for Java/C#, 2-space for TypeScript/HTML

---

### T002 — Kafka Topic + Contract Definitions

**Service:** `/contracts`  
**Language:** JSON  
**Depends on:** T001  
**Skills/Commands:** none (file authoring only)

**Spec:**
Create one JSON schema file per Kafka topic in `/contracts/kafka/`. Each file defines the message shape. Use JSON Schema draft-07.

Topics to define (see REQUIREMENTS.md for fields):
- `user.verified.schema.json`
- `connection.accepted.schema.json`
- `connection.expired.schema.json`
- `chat.closed.schema.json`
- `rating.submitted.schema.json`
- `trust.score.updated.schema.json`
- `report.filed.schema.json`

Also create `/contracts/kafka/README.md` documenting topic names, partitions (default 3), retention (7 days), and which services produce/consume each.

**Acceptance criteria:**
- [ ] All 7 schema files exist and are valid JSON Schema
- [ ] Every required field from REQUIREMENTS.md integration contracts table is present
- [ ] README lists producer and consumer for every topic

---

### T003 — Shared Error Envelope Contract

**Service:** `/contracts`  
**Language:** JSON + C# + Java  
**Depends on:** T001  
**Skills/Commands:** none

**Spec:**
Define the shared HTTP error response shape used by all services.

1. Create `/contracts/openapi/error-envelope.yaml` — OpenAPI component schema for `ErrorResponse`.
2. Create `/services/user-service/src/Contracts/ErrorResponse.cs` as a C# record (copy this pattern to all .NET services in their respective tasks).
3. Create a shared Java library at `/services/shared-java-lib/` — a minimal Maven module with `ErrorResponse.java` and `GlobalExceptionHandler.java` (`@ControllerAdvice`). All Java services will depend on this module.

**Acceptance criteria:**
- [ ] `ErrorResponse` has fields: `code` (string), `message` (string), `traceId` (string)
- [ ] Java `GlobalExceptionHandler` maps `MethodArgumentNotValidException` → 400 with code `VALIDATION_ERROR`
- [ ] Java `GlobalExceptionHandler` maps unhandled `Exception` → 500 with code `INTERNAL_ERROR`
- [ ] C# record matches same JSON shape

---

### T004 — Docker Compose Infrastructure Services

**Service:** `/infra`  
**Language:** YAML  
**Depends on:** T001  
**Skills/Commands:** `docker compose up`

**Spec:**
Define all infrastructure dependencies in `docker-compose.yml`:

- **SQL Server 2022** — single instance, each service gets its own database (not schema) created on first run
- **MongoDB 7** — single instance, databases: `chat_db`, `report_db`
- **Kafka (Bitnami)** + Zookeeper — single broker for dev
- **Redis 7** — used by Discovery Service (cache) and SignalR backplane
- **Kafka UI** (provectuslabs/kafka-ui) — dev convenience, port 9000

All infra services have healthchecks. Application service stubs reference infra by container name (see REQUIREMENTS.md service URL table).

**Acceptance criteria:**
- [ ] `docker compose up` starts all infra without errors
- [ ] SQL Server reachable at `localhost:1433`
- [ ] MongoDB reachable at `localhost:27017`
- [ ] Kafka broker reachable at `localhost:9092`
- [ ] Redis reachable at `localhost:6379`
- [ ] Kafka UI accessible at `http://localhost:9000`

---

### T005 — OpenAPI Specs (All Services)

**Service:** `/contracts/openapi`  
**Language:** YAML  
**Depends on:** T002, T003  
**Skills/Commands:** none

**Spec:**
Author one OpenAPI 3.1 YAML file per service. These are the contracts subagents implement against.

Files:
- `user-service.yaml`
- `discovery-service.yaml`
- `connection-service.yaml`
- `chat-service.yaml`
- `rating-service.yaml`
- `notification-service.yaml`
- `report-service.yaml`
- `admin-service.yaml`

Each file must cover all endpoints from REQUIREMENTS.md for that service. Include:
- Request/response schemas (reference `error-envelope.yaml` for errors)
- Auth note: "JWT validated at gateway; services receive X-User-Id header"
- All HTTP status codes (200/201/400/401/403/404/409/500)

**Acceptance criteria:**
- [ ] All 8 YAML files exist and validate against OpenAPI 3.1 spec
- [ ] Every endpoint from REQUIREMENTS.md is represented
- [ ] Error responses reference the shared `ErrorResponse` component

---

## Phase 1 — Infrastructure

### T006 — SQL Server Database Schemas

**Service:** All relational services  
**Language:** SQL + Flyway migrations  
**Depends on:** T004  
**Skills/Commands:** Flyway

**Spec:**
Create Flyway migration scripts for each service that uses SQL Server. Each service gets its own database. Place migrations at `services/<service>/src/main/resources/db/migration/` (Java) or `services/<service>/Migrations/` (.NET EF Core).

**User Service DB (`users_db`):**
- `users` — id, google_id, phone, name, photo_url, gender, preferred_language, status, created_at
- `otp_attempts` — id, phone, attempt_count, locked_until
- `identity_verifications` — id, user_id, status, verified_at

**Discovery Service DB (`discovery_db`):**
- `scan_sessions` — id, user_id, destination_lat, destination_lng, destination_label, departure_time, started_at, ended_at
- `ble_tokens` — id, user_id, token_hash, expires_at

**Connection Service DB (`connections_db`):**
- `connection_requests` — id, requester_id, recipient_id, status, created_at, expires_at, updated_at

**Rating Service DB (`ratings_db`):**
- `ratings` — id, rater_id, rated_id, connection_id, tags (JSON array), created_at
- `trust_scores` — id, user_id, score, badge_level, request_limit, updated_at

**Report Service DB (`reports_db` in MongoDB — handled in T051)**

**Admin Service DB:** reads from `users_db`, `ratings_db`, `reports_db` — no own schema

**Acceptance criteria:**
- [ ] Migrations run cleanly on fresh SQL Server instance
- [ ] All tables have appropriate indexes (user_id FK, status, created_at)
- [ ] Geospatial columns on `scan_sessions` use SQL Server `geography` type for destination point

---

### T007 — MongoDB Setup

**Service:** Chat Service, Report Service  
**Language:** YAML + init scripts  
**Depends on:** T004  
**Skills/Commands:** Docker, MongoDB

**Spec:**
Create MongoDB initialization scripts in `/infra/mongo-init/`:

**`chat_db`:**
- Collection: `messages` — fields: `_id`, `chat_id`, `sender_id`, `content`, `sent_at`, TTL index on `sent_at` (2 hours default, configurable)
- Collection: `chat_rooms` — fields: `_id`, `connection_id`, `user_a_id`, `user_b_id`, `status`, `created_at`, `closed_at`

**`report_db`:**
- Collection: `reports` — fields: `_id`, `reporter_id`, `reported_id`, `reason`, `context` (free text), `filed_at`, `status`

Both collections include a `createIndexes` call in the init script.

**Acceptance criteria:**
- [ ] Init script runs on `docker compose up` via `mongo-init` volume mount
- [ ] TTL index on `messages.sent_at` is created and `expireAfterSeconds` is set
- [ ] Collections have compound indexes on `chat_id` and `user_id` fields

---

### T008 — Redis Setup

**Service:** Discovery Service (cache), Chat + Notification Services (SignalR backplane)  
**Language:** YAML  
**Depends on:** T004  
**Skills/Commands:** Docker

**Spec:**
Redis is already in Docker Compose (T004). This task configures logical database separation:
- DB 0: Discovery Service (nearby scan cache)
- DB 1: SignalR backplane (Chat + Notification services)

Create `/infra/redis.conf` with:
- `maxmemory 256mb`
- `maxmemory-policy allkeys-lru`
- No persistence (dev) — `save ""`

Document the DB index convention in `/infra/README.md`.

**Acceptance criteria:**
- [ ] Redis starts with the config file mounted
- [ ] `redis-cli ping` returns PONG
- [ ] DB separation documented

---

### T009 — Kafka Topics Init

**Service:** Kafka  
**Language:** Shell / Docker  
**Depends on:** T004  
**Skills/Commands:** `kafka-topics.sh`

**Spec:**
Create an init script `/infra/kafka-init.sh` that creates all topics defined in T002:

```
user.verified          — partitions: 3, replication: 1
connection.accepted    — partitions: 3, replication: 1
connection.expired     — partitions: 3, replication: 1
chat.closed            — partitions: 3, replication: 1
rating.submitted       — partitions: 3, replication: 1
trust.score.updated    — partitions: 3, replication: 1
report.filed           — partitions: 3, replication: 1
```

Wire this script as a `kafka-init` service in Docker Compose that runs after Kafka is healthy.

**Acceptance criteria:**
- [ ] All 7 topics visible in Kafka UI after `docker compose up`
- [ ] Init service exits 0 after creating topics
- [ ] Topics are idempotent (re-running script on existing topics doesn't error)

---

### T010 — Scoop + JDK 21 Install Script

**Service:** Developer environment  
**Language:** PowerShell  
**Depends on:** none  
**Skills/Commands:** Scoop

**Spec:**
Create `/dev-setup.ps1` — a one-shot developer environment setup script for Windows (no admin required):

```powershell
# Installs: Scoop, JDK 21, IntelliJ IDEA Community, .NET 9 SDK check, Node 20, Docker Desktop check
```

Script should:
1. Install Scoop if not present
2. Add `java` and `extras` buckets
3. Install `temurin21-jdk` via Scoop
4. Install `intellij-idea-community-edition` via Scoop
5. Check `dotnet --version` (>= 9) and warn if missing
6. Check `node --version` (>= 20) and warn if missing
7. Check `docker --version` and warn if missing
8. Print a summary of what was installed vs already present

**Acceptance criteria:**
- [ ] Script runs without admin on Windows 11
- [ ] After running: `java -version` shows 21, `javac -version` shows 21
- [ ] Script is idempotent — re-running doesn't reinstall

---

## Phase 2 — API Gateway

### T011 — YARP Gateway Project Setup

**Service:** `api-gateway`  
**Language:** .NET 9  
**Depends on:** T001, T003  
**Skills/Commands:** `dotnet run`

**Spec:**
Set up the YARP reverse proxy as the single entry point. Install `Yarp.ReverseProxy` NuGet package.

Configure `appsettings.json` routes to all 8 downstream services (use container names as defined in REQUIREMENTS.md). Each route pattern: `/<service-prefix>/{**catch-all}`.

**Acceptance criteria:**
- [ ] Gateway starts and proxies a request to a running downstream stub
- [ ] Unknown routes return 404

---

### T012 — JWT Validation Middleware

**Service:** `api-gateway`  
**Language:** .NET 9  
**Depends on:** T011  
**Skills/Commands:** none

**Spec:**
Add JWT Bearer authentication middleware. This validates the **app's own JWT** — the one
`user-service` issues from `POST /auth/google` (T016) — not Google's raw Sign-In token.
Google's token only ever carries Google's own fields (`sub`, `email`, `name`, `picture`);
it has no concept of this app's `role`/`gender`, so those claims can only come from a
token this app itself signed, after `user-service` already looked the user up.

Validate:
- Signature — fetched from `user-service`'s own JWKS endpoint
  (`http://user-service:8080/.well-known/jwks.json`, RS256/RSA public key), cached the same
  way Google's JWKS would have been (~24h), not Google's JWKS endpoint
- Expiry
- Audience/issuer — this app's own configured values (`process.env.JWT_AUDIENCE`,
  `process.env.JWT_ISSUER`), not `GOOGLE_CLIENT_ID`

On valid JWT: extract `sub` (user ID), `role`, `gender` claims. Inject as headers before forwarding:
```
X-User-Id: <sub>
X-User-Role: <role>
X-User-Gender: <gender>
```

Strip the `Authorization` header before forwarding downstream (services must not receive the raw JWT).

Public routes (no JWT required): `POST /user/auth/google` — gateway-facing path (with the
`/user` prefix YARP's route table requires), not the un-prefixed path `user-service`'s own
OpenAPI spec documents. This is the only call that ever involves Google's raw token, and
that handling happens inside `user-service` (T016), never at the gateway.

`POST /user/auth/otp/send` and `POST /user/auth/otp/verify` (T017) are **not** public —
unlike Google sign-in, a caller always already holds a JWT by the time it verifies a phone
(Google sign-in completes first per T063's flow), so both routes require the normal
validated JWT / injected `X-User-*` headers like any other authenticated route.

**Acceptance criteria:**
- [ ] Request with valid JWT → headers injected, Authorization stripped, proxied
- [ ] Request with expired/invalid JWT → 401 returned, not forwarded
- [ ] Public routes pass through without JWT

---

### T013 — Rate Limiting Middleware

**Service:** `api-gateway`  
**Language:** .NET 9  
**Depends on:** T012  
**Skills/Commands:** none

**Spec:**
Use .NET 9 built-in rate limiting (`Microsoft.AspNetCore.RateLimiting`).

Policies:
- **Global:** 100 req/min per IP (sliding window)
- **Connection requests:** 10 req/min per `X-User-Id` on `POST /connection/connections` (fixed window) — gateway-facing path (YARP's `/connection` prefix + connection-service's own `/connections`), not the un-prefixed path connection-service's own OpenAPI spec documents
- **OTP:** 5 req/10min per phone number on `POST /user/auth/otp/send` — gateway-facing path, same reasoning

429 responses use the shared error envelope: `{ "code": "RATE_LIMIT_EXCEEDED", ... }`.

**Acceptance criteria:**
- [ ] Exceeding global limit returns 429
- [ ] Exceeding connection limit returns 429 with `RATE_LIMIT_EXCEEDED`
- [ ] Rate limit headers (`X-RateLimit-Remaining`) present on all responses

---

### T014 — Gateway Docker Image

**Service:** `api-gateway`  
**Language:** Dockerfile  
**Depends on:** T013  
**Skills/Commands:** `docker build`

**Spec:**
Multi-stage Dockerfile:
1. `build` stage: `mcr.microsoft.com/dotnet/sdk:9.0`
2. `runtime` stage: `mcr.microsoft.com/dotnet/aspnet:9.0`

Wire into `docker-compose.yml`. Add healthcheck: `GET /health` → 200.

**Acceptance criteria:**
- [ ] `docker compose up api-gateway` starts without error
- [ ] Healthcheck passes
- [ ] Image size under 200 MB

---

## Phase 3 — User Service (.NET)

### T015 — User Service Project + EF Core Setup

**Service:** `user-service`  
**Language:** .NET 9  
**Depends on:** T001, T003, T006  
**Skills/Commands:** `dotnet ef migrations add`

**Spec:**
Set up the User Service with:
- EF Core + SQL Server provider
- `UsersDbContext` with entities matching T006 schema
- EF Core migrations (keep in sync with Flyway scripts from T006 — pick one approach, document it)
- `IUserRepository`, `IOtpRepository`, `IIdentityVerificationRepository` interfaces + EF implementations
- Health endpoint: `GET /health`

Use `process.env.*` for all connection strings. Never hardcode.

**Acceptance criteria:**
- [ ] `dotnet ef database update` creates all tables
- [ ] `GET /health` returns 200
- [ ] Service starts connected to SQL Server container

---

### T016 — Google OAuth + JWT Issuance

**Service:** `user-service`  
**Language:** .NET 9  
**Depends on:** T015  
**Skills/Commands:** none

**Spec:**
`POST /auth/google`  
Body: `{ "id_token": "<google id token>" }`

1. Validate the Google ID token using Google's token info endpoint.
2. Extract `sub`, `email`, `name`, `picture`.
3. Upsert user in `users` table.
4. Issue a signed JWT with claims: `sub` = user_id (our UUID), `role` = "user", `gender` (from profile if set).
   Sign with RS256 using an RSA private key held only by `user-service` — never a shared
   symmetric secret — and expose the matching public key at `GET /.well-known/jwks.json`
   (standard JWKS shape: `{ "keys": [...] }`) so the gateway (T012) can fetch and cache it
   to validate this token on every later request, without ever holding the private key
   itself.
5. Return: `{ "access_token": "...", "refresh_token": "...", "is_new_user": true/false }`

New users (`is_new_user: true`) must complete profile setup before discovery is enabled. Set `status = incomplete` until phone is verified and gender is set.

**Acceptance criteria:**
- [ ] Valid Google token → JWT issued, user upserted
- [ ] Invalid Google token → 401 with `INVALID_GOOGLE_TOKEN`
- [ ] Returned JWT validates against the gateway's JWKS config

---

### T017 — Phone OTP Verification

**Service:** `user-service`  
**Language:** .NET 9  
**Depends on:** T016  
**Skills/Commands:** none

**Spec:**
`POST /auth/otp/send` — sends OTP to phone number (use Twilio via `process.env.TWILIO_*`).  
`POST /auth/otp/verify` — verifies OTP, marks phone as verified on user record.

Brute-force protection: after 5 failed attempts within 10 minutes, lock the phone number for 15 minutes. Track in `otp_attempts` table.

On successful verification: update user `status` to `active` if profile is also complete.

**Acceptance criteria:**
- [ ] Correct OTP → phone marked verified, user status updated
- [ ] Wrong OTP → 400 with `INVALID_OTP`, attempt count incremented
- [ ] After 5 failures → 429 with `OTP_LOCKED`, lockout time in response

---

### T018 — Profile CRUD

**Service:** `user-service`  
**Language:** .NET 9  
**Depends on:** T016  
**Skills/Commands:** none

**Spec:**
- `GET /users/me` — returns own profile (all fields)
- `PATCH /users/me` — update name, preferred_language, gender, status (`looking` | `unavailable`)
- `POST /users/me/photo` — multipart upload. Stores photo, sets `photo_url`. Required before identity verification can be started. If Google provided a photo on sign-in, this is pre-populated but user can replace it.
- `GET /users/:id` — returns public profile (name, photo, rating, badges, destination — no gender, no phone)

**Acceptance criteria:**
- [ ] `PATCH` validates gender is one of `female | male | unspecified`
- [ ] `GET /users/:id` never returns gender or phone fields
- [ ] `PATCH` with invalid status value returns 400
- [ ] `POST /users/me/photo` sets `photo_url`, overwrites any Google-provided photo
- [ ] After `POST /users/me/photo`, `GET /users/me` reflects the new `photo_url`

---

### T019 — Identity Verification Badge

**Service:** `user-service`  
**Language:** .NET 9  
**Depends on:** T018  
**Skills/Commands:** none

**Spec:**
`POST /users/me/verify-identity`  
Body: multipart form — `selfie` (image file)

Pre-condition check: user must have a `photo_url` set on their profile before this endpoint can be called.
- If `photo_url` is null (Google account had no photo and user hasn't uploaded one): return 422 with `NO_BASE_PHOTO` and a message directing them to upload a profile photo first via `PATCH /users/me`.
- If `photo_url` is set: proceed with face match.

Steps:
1. Download the base photo from `photo_url`.
2. Compare selfie against base photo using Azure Face API (`process.env.AZURE_FACE_*`) or fallback stub returning `verified: true` for dev.
3. On match (confidence > 0.8): create `identity_verifications` record with `status = verified`, set `identity_badge = true` on user.
4. On mismatch: record `status = failed`, return 422 with `IDENTITY_MISMATCH`.

**Acceptance criteria:**
- [ ] No `photo_url` on profile → 422 with `NO_BASE_PHOTO` before any face API call
- [ ] Matching faces → badge set on user, 200 returned
- [ ] Confidence below threshold → 422 with `IDENTITY_MISMATCH`
- [ ] Dev mode (env flag `IDENTITY_VERIFY_STUB=true`) always returns verified
- [ ] User who uploads photo via `PATCH /users/me` can then call this endpoint successfully

---

### T020 — Kafka Producer: user.verified

**Service:** `user-service`  
**Language:** .NET 9  
**Depends on:** T017, T018, T009  
**Skills/Commands:** none

**Spec:**
When a user's status transitions to `active` (phone verified + profile complete), publish a `user.verified` event to Kafka.

Use `Confluent.Kafka` NuGet. Message schema from T002. Produce to topic `user.verified` with `user_id` as the partition key.

**Acceptance criteria:**
- [ ] Status transition to `active` → event visible in Kafka UI
- [ ] Event matches `user.verified.schema.json` contract
- [ ] Kafka unavailable → log error, do not fail the HTTP request (fire-and-forget with retry in background)

---

## Phase 4 — Discovery Service (Java)

### T021 — Spring Boot Project Setup

**Service:** `discovery-service`  
**Language:** Java 21 / Spring Boot 3  
**Depends on:** T001, T008, T009  
**Skills/Commands:** `mvn spring-boot:run`

**Spec:**
Initialize with: Spring Web, Spring Data JPA, Spring Kafka, Spring Data Redis, Validation, Actuator, Lombok, MapStruct, Flyway, Resilience4j.

Set up:
- `application.yml` with profiles: `dev`, `prod`
- `DataSource` config via `process.env.DISCOVERY_DB_*`
- Redis config via `process.env.REDIS_URL`
- Flyway migration location: `classpath:db/migration`
- `GET /actuator/health` → 200
- `GlobalExceptionHandler` from shared-java-lib (T003)
- `spring.threads.virtual.enabled: true` in `application.yml` — Spring MVC's default
  thread-per-request model holds a Tomcat platform thread for a request's full
  duration, including idle time blocked on outbound HTTP (e.g. this service's
  WebClient call to User Service in T023/T027). Virtual threads (Java 21) unmount
  from the OS thread while blocked, so a burst of slow-but-live downstream calls
  can't exhaust the platform thread pool. This is every Java service's default
  going forward (Discovery, Connection, Rating, Report, Admin) — establish it here
  since T021 is the template the other four "Spring Boot Setup" tickets copy.
  Complements, not replaces, the Resilience4j circuit breaker (T027): virtual
  threads absorb a SLOW dependency, the circuit breaker absorbs a DOWN one.

**Acceptance criteria:**
- [ ] Service starts and connects to SQL Server + Redis
- [ ] `/actuator/health` returns `{ "status": "UP" }`
- [ ] Flyway migrations run on startup
- [ ] `application.yml` has `spring.threads.virtual.enabled: true`

---

### T022 — Geospatial Schema + Scan Session

**Service:** `discovery-service`  
**Language:** Java  
**Depends on:** T021, T006  
**Skills/Commands:** none

**Spec:**
Flyway migration creates `scan_sessions` and `ble_tokens` tables (matching T006 schema).

JPA entities: `ScanSession`, `BleToken`.

`POST /scan/start` — authenticated (reads `X-User-Id` header)  
Body: `{ "destination_lat", "destination_lng", "destination_label", "departure_time" }`  
Creates a scan session, returns `{ "session_id", "mode": "gps" }`.

`POST /scan/stop` — closes the session, clears location from Redis.

During an active session, the client sends location updates:  
`PUT /scan/location` — Body: `{ "lat", "lng" }` — stored in Redis only (key: `scan:{session_id}:location`, TTL 30s). Never written to SQL.

**Acceptance criteria:**
- [ ] `POST /scan/start` creates DB record, returns session_id
- [ ] `PUT /scan/location` writes to Redis, not SQL
- [ ] After `POST /scan/stop`, Redis key is deleted
- [ ] Location key TTL is 30 seconds (auto-expires if client goes silent)

---

### T023 — GPS Discovery Query

**Service:** `discovery-service`  
**Language:** Java  
**Depends on:** T022  
**Skills/Commands:** none

**Spec:**
`GET /scan/nearby` — returns users within the active session's filter criteria.

Query logic (all server-side):
1. Read caller's current location from Redis (`scan:{session_id}:location`).
2. Read all active scan sessions from Redis (key: `scan:active_sessions` — a Redis Set of session IDs populated when sessions start/stop).
3. For each candidate session, apply filters:
   - Distance ≤ radius (default 1 km, configurable per session)
   - Route overlap ≥ threshold (compute bearing similarity between destinations)
   - Departure time within ±30 min
   - Not in caller's block list (fetched from User Service via WebClient, cached in Redis DB 0, TTL 5 min)
   - Candidate status = `looking`
   - Women-only mode: if caller has `X-User-Gender: female` and has women-only enabled, filter to `female` only
4. For each match: call User Service `GET /users/:id` (WebClient, Resilience4j circuit breaker, fallback: return cached profile or omit).
5. Cache full result set in Redis (key: `scan:{session_id}:nearby`, TTL 10s).

Return: array of user cards.

**Acceptance criteria:**
- [ ] Users outside radius are excluded
- [ ] Block list filtering works (bidirectional)
- [ ] Women-only filter excludes non-female users when enabled
- [ ] Result cached in Redis for 10 s
- [ ] User Service circuit breaker: if open, return cached profile data, log warning

---

### T024 — BLE Token Generation

**Service:** `discovery-service`  
**Language:** Java  
**Depends on:** T022  
**Skills/Commands:** none

**Spec:**
`POST /scan/ble/token` — generates a rotating BLE token for the current user.

1. Generate a random 16-byte token, store its HMAC-SHA256 hash in `ble_tokens` table with `expires_at = now + 5 minutes`.
2. Return the raw token (client broadcasts this over BLE).
3. Old tokens for this user (expired) are deleted.

`POST /scan/ble/resolve` — resolves a detected BLE token to a user profile (called when back online).  
Body: `{ "tokens": ["<raw_token_1>", ...] }`  
Returns: array of user card objects for resolved users (same shape as GPS nearby results).

**Acceptance criteria:**
- [ ] Token hash stored, raw token returned to client
- [ ] Token expires after 5 minutes (DB record AND functional — expired tokens not resolvable)
- [ ] Resolve endpoint returns profile data for valid tokens only
- [ ] Expired or unknown tokens silently omitted from resolve response

---

### T025 — Kafka Consumer: user.verified + trust.score.updated

**Service:** `discovery-service`  
**Language:** Java  
**Depends on:** T021, T009  
**Skills/Commands:** none

**Spec:**
Two `@KafkaListener` consumers:

1. `user.verified` → add user to Redis Set `scan:eligible_users`. This is the gate — only verified users appear in discovery.
2. `trust.score.updated` → update cached trust data for the user. If `request_limit = 0`, remove from `scan:eligible_users` (suspended users cannot appear in scan).

Use consumer group: `discovery-service`.

**Acceptance criteria:**
- [ ] New verified user → appears in discovery within 1 Kafka poll cycle
- [ ] Trust suspended user → removed from `scan:eligible_users`
- [ ] Consumer group offset committed after processing

---

### T026 — Redis Caching Layer

**Service:** `discovery-service`  
**Language:** Java  
**Depends on:** T021  
**Skills/Commands:** none

**Spec:**
Centralise all Redis interactions in a `DiscoveryCacheService`. Keys and TTLs:

| Key pattern | TTL | Content |
|---|---|---|
| `scan:{session_id}:location` | 30 s | `{lat, lng}` JSON |
| `scan:{session_id}:nearby` | 10 s | Array of user cards |
| `scan:active_sessions` | — (Set, managed) | Set of active session IDs |
| `scan:eligible_users` | — (Set, managed) | Set of user IDs eligible for discovery |
| `user:{id}:profile_cache` | 5 min | Public profile JSON |
| `user:{id}:blocklist_cache` | 5 min | Array of blocked user IDs |

**Acceptance criteria:**
- [ ] All cache reads/writes go through `DiscoveryCacheService`, not raw `RedisTemplate` calls in controllers
- [ ] Cache miss on profile → WebClient fetch, store result
- [ ] All TTLs configurable via `application.yml`

---

### T027 — Resilience4j Circuit Breaker (User Service calls)

**Service:** `discovery-service`  
**Language:** Java  
**Depends on:** T026  
**Skills/Commands:** none

**Spec:**
Wrap all `WebClient` calls to User Service with a Resilience4j circuit breaker named `userService`.

Config in `application.yml`:
- `slidingWindowSize: 10`
- `failureRateThreshold: 50`
- `waitDurationInOpenState: 30s`
- Fallback: return cached profile from Redis if available, else return a minimal placeholder `{ "id": "<id>", "name": "Unknown", "unavailable": true }`

**Acceptance criteria:**
- [ ] 5 consecutive failures → circuit opens, subsequent calls hit fallback immediately
- [ ] After 30 s → circuit half-opens, next call attempts real request
- [ ] Circuit state visible on `/actuator/health`

---

### T028 — Discovery Service Docker Image

**Service:** `discovery-service`  
**Language:** Dockerfile  
**Depends on:** T027  
**Skills/Commands:** `docker build`

**Spec:**
Multi-stage Dockerfile:
1. `build` stage: `eclipse-temurin:21-jdk` + Maven wrapper
2. `runtime` stage: `eclipse-temurin:21-jre-alpine`

Wire into `docker-compose.yml`. Healthcheck: `GET /actuator/health`.

**Acceptance criteria:**
- [ ] `docker compose up discovery-service` starts and health passes
- [ ] Image size under 300 MB

---

## Phase 5 — Connection Service (Java)

### T029 — Spring Boot Setup + DB Schema

**Service:** `connection-service`  
**Language:** Java 21  
**Depends on:** T001, T006  
**Skills/Commands:** `mvn spring-boot:run`

**Spec:**
Same setup pattern as T021. Dependencies: Spring Web, JPA, Kafka, Validation, Actuator, Lombok, MapStruct, Flyway.

Flyway migration: `connection_requests` table (see T006 schema).

JPA entity: `ConnectionRequest` with `status` as an enum (`PENDING`, `ACCEPTED`, `DECLINED`, `EXPIRED`).

**Acceptance criteria:**
- [ ] Service starts, Flyway runs, `/actuator/health` returns UP

---

### T030 — Request Lifecycle Endpoints

**Service:** `connection-service`  
**Language:** Java  
**Depends on:** T029  
**Skills/Commands:** none

**Spec:**
- `POST /connections` — send a request. Body: `{ "recipient_id" }`. Reads sender from `X-User-Id`. Creates record with status `PENDING`, `expires_at = now + 10 min`. Returns `{ "connection_id" }`.
- `POST /connections/:id/accept` — caller must be the recipient. Transitions to `ACCEPTED`.
- `POST /connections/:id/decline` — caller must be the recipient. Transitions to `DECLINED`.
- `GET /connections/pending` — returns caller's pending inbound requests.
- `GET /connections/active` — returns caller's accepted (open) connection.

State machine rules:
- Only `PENDING` → `ACCEPTED` or `DECLINED` transitions are valid.
- A user can only have one active connection at a time.
- Requester cannot have more than `request_limit` pending outbound requests (limit from Trust Service via Kafka, cached locally).

**Acceptance criteria:**
- [ ] Invalid state transition returns 409 with `INVALID_STATE_TRANSITION`
- [ ] Duplicate active connection returns 409 with `ACTIVE_CONNECTION_EXISTS`
- [ ] Non-recipient trying to accept/decline returns 403

---

### T031 — Request TTL Expiry Job

**Service:** `connection-service`  
**Language:** Java  
**Depends on:** T030  
**Skills/Commands:** none

**Spec:**
Scheduled task (`@Scheduled`, runs every 1 minute): find all `PENDING` requests where `expires_at < now`, transition them to `EXPIRED`.

For each expired request, publish `connection.expired` Kafka event.

**Acceptance criteria:**
- [ ] Pending request past `expires_at` → transitioned to `EXPIRED` within 1 minute
- [ ] `connection.expired` event published per expired request
- [ ] Scheduler does not fail if Kafka is temporarily unavailable (log + retry)

---

### T032 — Kafka Producer: connection.accepted + connection.expired

**Service:** `connection-service`  
**Language:** Java  
**Depends on:** T030, T031, T009  
**Skills/Commands:** none

**Spec:**
On `ACCEPTED` transition: publish `connection.accepted` event.  
On `EXPIRED` transition (from scheduler): publish `connection.expired` event.  

Both use `KafkaTemplate`. Message schemas from T002. Partition key: `connection_id`.

**Acceptance criteria:**
- [ ] Acceptance → event in Kafka UI within 500 ms
- [ ] Event schemas match contracts from T002

---

### T033 — Kafka Consumer: trust.score.updated

**Service:** `connection-service`  
**Language:** Java  
**Depends on:** T032  
**Skills/Commands:** none

**Spec:**
Listen to `trust.score.updated`. Cache `request_limit` per `user_id` in a local in-memory map (ConcurrentHashMap, TTL managed manually or via Caffeine cache). Used by T030 to enforce send limits.

**Acceptance criteria:**
- [ ] Updated limit takes effect on next request send attempt (within 1 Kafka poll cycle)

---

### T034 — Connection Service Docker Image

**Service:** `connection-service`  
**Language:** Dockerfile  
**Depends on:** T033  
**Skills/Commands:** `docker build`

Same pattern as T028.

**Acceptance criteria:**
- [ ] `docker compose up connection-service` starts and health passes

---

## Phase 6 — Chat Service (.NET)

### T035 — Chat Service Setup + MongoDB

**Service:** `chat-service`  
**Language:** .NET 9  
**Depends on:** T001, T007  
**Skills/Commands:** `dotnet run`

**Spec:**
Add `MongoDB.Driver` NuGet. Configure via `process.env.MONGO_CONNECTION_STRING`. Repositories: `IChatRoomRepository`, `IMessageRepository`.

Entities match T007 schema. TTL index on `messages.sent_at` is created programmatically on startup (idempotent `CreateIndex` call).

**Acceptance criteria:**
- [ ] Service starts connected to MongoDB
- [ ] TTL index exists on `messages.sent_at` on first run

---

### T036 — SignalR Hub + Real-time Messaging

**Service:** `chat-service`  
**Language:** .NET 9  
**Depends on:** T035  
**Skills/Commands:** none

**Spec:**
`ChatHub : Hub` with methods:
- `JoinRoom(chatId)` — add connection to SignalR group `chat:{chatId}`
- `SendMessage(chatId, content)` — persist to MongoDB, broadcast to group
- `LeaveRoom(chatId)` — remove from group

REST endpoints:
- `GET /chats/:id/messages` — returns last N messages (N configurable, max 50)
- `POST /chats/:id/met` — marks met successfully, triggers chat close flow

SignalR backplane: Redis DB 1 (`Microsoft.AspNetCore.SignalR.StackExchangeRedis`).

**Acceptance criteria:**
- [ ] Two clients in same group receive messages in real-time
- [ ] Messages persisted to MongoDB before broadcast
- [ ] `GET /chats/:id/messages` returns messages sorted ascending by `sent_at`

---

### T037 — Chat Lifecycle (Open / Auto-close)

**Service:** `chat-service`  
**Language:** .NET 9  
**Depends on:** T036  
**Skills/Commands:** none

**Spec:**
Chat room states: `OPEN` → `CLOSING` → `CLOSED`.

- Open: created when `connection.accepted` Kafka event received (T038).
- `POST /chats/:id/met`: transitions to `CLOSING`, starts 5-min grace timer (background `Task.Delay`), then `CLOSED`.
- Auto-close: `IHostedService` polls every 5 minutes, closes rooms open longer than 2 hours.

On close (any path): delete all messages from MongoDB (not just TTL expiry — explicit delete), publish `chat.closed` Kafka event.

**Acceptance criteria:**
- [ ] Met Successfully → room closes after 5-min grace, messages deleted
- [ ] Room open > 2 hours → auto-closed
- [ ] `chat.closed` event published on all close paths
- [ ] Messages are explicitly deleted, not just left to TTL (belt-and-suspenders)

---

### T038 — Kafka Consumer: connection.accepted

**Service:** `chat-service`  
**Language:** .NET 9  
**Depends on:** T037, T009  
**Skills/Commands:** none

**Spec:**
Consume `connection.accepted`. On receipt: create a new `chat_room` document with status `OPEN`, notify both users via SignalR (send `ChatOpened` event to each user's personal SignalR group `user:{id}`).

**Acceptance criteria:**
- [ ] Kafka event → chat room created within 1 poll cycle
- [ ] Both users receive `ChatOpened` SignalR notification

---

### T039 — Kafka Producer: chat.closed

**Service:** `chat-service`  
**Language:** .NET 9  
**Depends on:** T037  
**Skills/Commands:** none

**Spec:**
On chat room close: publish `chat.closed` event using `Confluent.Kafka`. Schema from T002. Partition key: `chat_id`.

**Acceptance criteria:**
- [ ] Chat close → event in Kafka UI
- [ ] Event matches `chat.closed.schema.json` contract

---

### T040 — Chat Service Docker Image

Same pattern as T014. Depends on T039.

---

## Phase 7 — Rating Service (Java)

### T041 — Spring Boot Setup + DB Schema

**Service:** `rating-service`  
**Language:** Java 21  
**Depends on:** T001, T006  

Same setup pattern as T021. Flyway migration: `ratings`, `trust_scores` tables.

---

### T042 — Rating Submission Endpoint

**Service:** `rating-service`  
**Language:** Java  
**Depends on:** T041  

**Spec:**
`POST /ratings`  
Body: `{ "connection_id", "rated_user_id", "tags": ["friendly", "on_time"] }`  
Reads rater from `X-User-Id`.

Validation:
- Tags must be from the allowed set (REQUIREMENTS.md §7).
- Cannot rate the same connection twice.
- `connection_id` must match a closed chat (validate via Kafka-sourced data or HTTP to Connection Service).

Persist to `ratings` table. Publish `rating.submitted` Kafka event.

**Acceptance criteria:**
- [ ] Valid rating → persisted, event published
- [ ] Duplicate rating → 409 with `RATING_ALREADY_SUBMITTED`
- [ ] Invalid tag → 400 with `INVALID_RATING_TAG`

---

### T043 — Trust Score Algorithm

**Service:** `rating-service`  
**Language:** Java  
**Depends on:** T042  

**Spec:**
`TrustScoreCalculator` — pure domain service, no I/O. Inputs: full rating history for a user. Output: `TrustScoreResult { score, badgeLevel, requestLimit }`, where `requestLimit` is the `RequestLimit` enum (`UNLIMITED`/`THROTTLED`/`SUSPENDED`) already persisted by T041 — not a raw number.

Algorithm:
- Base score: weighted average of last 50 ratings (recent ratings weighted higher).
- Negative tag multipliers: `abusive` and `asked_for_money` count double.
- Badge levels: `none` (< 4.0), `trusted` (≥ 4.5, ≥ 10 ratings).
- Request limits: `UNLIMITED` (score ≥ 3.5), `THROTTLED` (2.5–3.5) — caps at 3/day, `SUSPENDED` (< 2.5 or ≥ 3 `report.filed` events) — 0 allowed.

**Boundary mapping (Tech Lead decision):** `RequestLimit` stays an internal category and never leaves Rating Service as a string — the `trust.score.updated` Kafka contract and `GET /trust/:userId` HTTP contract both already declare `request_limit` as a plain integer, and discovery-service (T025)/connection-service (T030, T033) already ship against that integer contract. This ticket adds `RequestLimit.wireValue()`: `UNLIMITED -> Integer.MAX_VALUE`, `THROTTLED -> 3`, `SUSPENDED -> 0`. T044 (Kafka producer) and T045 (HTTP endpoint) both call this method rather than each inventing their own mapping.

**Acceptance criteria:**
- [ ] Unit tests cover: new user (no ratings), high score, low score, suspension threshold
- [ ] Algorithm is a pure function — no DB calls, fully unit testable
- [ ] `RequestLimit.wireValue()` covers all three categories and is unit tested

---

### T044 — Kafka Consumer + Producer

**Service:** `rating-service`  
**Language:** Java  
**Depends on:** T043, T009  

**Spec:**
- Consume `chat.closed`: store `{ connection_id, user_a_id, user_b_id }` locally — used to validate rating submissions.
- Consume `rating.submitted` (self-published): recalculate trust score for `rated_user_id`, publish `trust.score.updated`. The published `request_limit` field is `TrustScoreResult.requestLimit().wireValue()` (T043) — a plain integer, never the enum's name — matching the existing `trust.score.updated.schema.json` contract that discovery-service/connection-service already consume.
- Consume `report.filed`: if report count for target ≥ threshold (configurable, default 3), force recalculate — may push score to suspension.

**Acceptance criteria:**
- [ ] `chat.closed` consumed → connection stored for rating validation
- [ ] `rating.submitted` → score recalculated and `trust.score.updated` published within 2 s
- [ ] 3 reports against a user → trust score recalculated immediately

---

### T045 — Trust Score Badges + Throttle Enforcement

**Service:** `rating-service`  
**Language:** Java  
**Depends on:** T044  

**Spec:**
`GET /trust/:userId` — returns current trust score, badge level, and request limit for a user. Used by Admin Service and Connection Service. `request_limit` in the response is `TrustScoreResult.requestLimit().wireValue()` (T043) — a plain integer, same mapping T044's Kafka producer uses, matching `contracts/openapi/rating-service.yaml`'s `TrustScoreResponse.request_limit: integer`.

Update `trust_scores` table on every recalculation.

**Cross-service requirement — closes a gap left open by T033:**
T033 built `connection-service`'s `InMemoryRequestLimitCache` as write-only: it is populated solely by the `trust.score.updated` consumer, and a cache miss silently falls back to `DEFAULT_REQUEST_LIMIT` (5) — a *permissive* default. Until this ticket, that was unavoidable because no endpoint existed to read the real value. Two real failure modes stem from this: (1) a pod restart wipes the in-memory cache and silently re-permissions every low-trust user to the default until Rating Service happens to republish an event for them; (2) with multiple connection-service replicas sharing one Kafka consumer group, a replica that never consumed a given user's partition never learns their real limit at all.

This ticket must also update `connection-service` to make `getLimit()` a genuine Cache-Aside read: on a cache miss, synchronously call this new `GET /trust/:userId` endpoint, cache the returned `request_limit`, and return it — instead of silently defaulting. Build the client mirroring Discovery Service's existing `UserServiceClient` pattern exactly: WebClient + Resilience4j `@CircuitBreaker` (`client/RatingServiceClient.java` + `RatingServiceClientImpl.java` + `RatingServiceClientConfig.java` + `RatingServiceProperties`, `resilience4j.circuitbreaker.instances.ratingService` block in `application.yml`, `rating-service.base-url` config). When the circuit is open (Rating Service unreachable), fall back to `DEFAULT_REQUEST_LIMIT` via a `fallbackMethod` — same fail-open posture as today, now an explicit, reviewed decision rather than an accidental one.

**Acceptance criteria:**
- [ ] Response matches current `trust_scores` table record
- [ ] `trusted` badge only returned when conditions met (≥ 4.5, ≥ 10 ratings)
- [ ] `connection-service`'s `getLimit()` calls `GET /trust/:userId` on a cache miss and caches the result (no more silent default-on-miss for a user Rating Service actually has data for)
- [ ] Simulated Rating Service outage (circuit open) → `getLimit()` falls back to `DEFAULT_REQUEST_LIMIT`, `createConnection` still succeeds
- [ ] Restarting connection-service no longer resets a known low-trust user's limit back to default — a fresh `getLimit()` call re-fetches their real limit from Rating Service

---

### T046 — Rating Service Docker Image

Same pattern as T028. Depends on T045.

---

## Phase 8 — Notification Service (.NET)

### T047 — FCM Setup

**Service:** `notification-service`  
**Language:** .NET 9  
**Depends on:** T001  

**Spec:**
Integrate Firebase Admin SDK (`FirebaseAdmin` NuGet). Config: `process.env.FCM_CREDENTIALS_JSON` (path to service account JSON).

`IFcmNotificationService` with `SendAsync(userId, title, body, data)` — looks up user's FCM device token (stored in User Service, fetched via HTTP).

**Acceptance criteria:**
- [ ] Service starts and Firebase app initialised
- [ ] `SendAsync` with a real FCM token delivers a notification (smoke test in dev)

---

### T048 — SignalR Notification Hub

**Service:** `notification-service`  
**Language:** .NET 9  
**Depends on:** T047  

**Spec:**
`NotificationHub : Hub`. On connect, users join their personal group `user:{X-User-Id}`.

The service publishes SignalR events to user groups (does not receive from clients). Events:
- `ConnectionRequest` — new inbound request
- `RequestAccepted` — your request was accepted
- `RequestDeclined` — your request was declined
- `RequestExpired` — your request expired
- `ChatOpened` — (also sent by Chat Service, Notification Service deduplicates)

Redis backplane (DB 1) shared with Chat Service.

**Acceptance criteria:**
- [ ] User connected to hub receives their targeted events
- [ ] Redis backplane means events work across multiple Notification Service replicas

---

### T049 — Kafka Consumers

**Service:** `notification-service`  
**Language:** .NET 9  
**Depends on:** T048, T009  

**Spec:**
Kafka consumers:
- `connection.requested` → notify recipient via SignalR + FCM (`RequestReceived`) — added post-T030 so the recipient learns of a new inbound request in real time, instead of only discovering it via `GET /connections/pending` polling
- `connection.accepted` → notify requester via SignalR + FCM (`RequestAccepted`)
- `connection.expired` → notify requester via SignalR + FCM (`RequestExpired`)

Connection Service sends `connection.requested` when a request is created and `connection.accepted` when recipient accepts — this service fans out both.

Event staleness (accepted, by design — see the `kafka-outbox` skill's "Event staleness after
an outage" section): if the Kafka outage/backlog window outlives a request's 10-minute TTL,
this consumer may process `connection.requested` for a connection that has already moved to
`EXPIRED` by the time the message arrives. Do not add a synchronous call back to Connection
Service to check "is this still current" before notifying — that reintroduces the tight
coupling Kafka exists to remove. Send the notification regardless; the recipient's own next
action (opening the request) hits Connection Service directly and sees the real, current
status. Partition key is `connection_id` for all three topics (set by Connection Service in
T032), so a same-connection `connection.requested`/`connection.expired` pair always arrives
in the order they actually happened, even after a large replay.

**Acceptance criteria:**
- [ ] Event consumed → SignalR notification delivered to connected client within 1 s
- [ ] FCM push sent if user not connected to hub
- [ ] Consumer does not call back to Connection Service to re-validate state before notifying — notifies from the event payload alone, even for a since-expired connection

---

### T050 — Notification Service Docker Image

Same pattern as T014. Depends on T049.

---

## Phase 9 — Report Service (Java)

### T051 — Spring Boot + Spring Data MongoDB Setup

**Service:** `report-service`  
**Language:** Java 21  
**Depends on:** T001, T007  

**Spec:**
Dependencies: Spring Web, Spring Data MongoDB, Spring Kafka, Validation, Actuator, Lombok, MapStruct.

Configure MongoDB via `process.env.MONGO_CONNECTION_STRING`. `ReportRepository extends MongoRepository<Report, String>`.

This service is the only Java service using MongoDB — demonstrates Spring Data MongoDB alongside the JPA services.

**Acceptance criteria:**
- [ ] Service starts connected to MongoDB
- [ ] `ReportRepository.findByReportedId()` query works

---

### T052 — Report Submission

**Service:** `report-service`  
**Language:** Java  
**Depends on:** T051  

**Spec:**
`POST /reports`  
Body: `{ "reported_user_id", "reason", "context" }`  
Reads reporter from `X-User-Id`.

Persist to MongoDB `reports` collection. Count how many reports the target has received (all time). Publish `report.filed` Kafka event including `report_count_for_target`.

**Acceptance criteria:**
- [ ] Report persisted to MongoDB
- [ ] `report.filed` event published
- [ ] `report_count_for_target` in event is accurate

---

### T053 — Escalation Threshold Logic

**Service:** `report-service`  
**Language:** Java  
**Depends on:** T052  

**Spec:**
On each new report, if `report_count_for_target` ≥ escalation threshold (configurable, default 3): mark the user's reports as `escalated` in MongoDB, include `escalated: true` in the Kafka event.

`GET /reports/queue` — admin endpoint (requires `X-User-Role: admin`), returns all `escalated` reports sorted by target's report count descending.

**Acceptance criteria:**
- [ ] 3rd report against same user → `escalated: true` in Kafka event
- [ ] `GET /reports/queue` returns only escalated reports
- [ ] Non-admin calling queue endpoint → 403

---

### T054 — Kafka Producer: report.filed

Already covered in T052. This task adds retry + dead letter handling.

**Spec:**
Wrap `KafkaTemplate.send()` with a retry policy (3 attempts, exponential backoff). Failed events after retries → logged with full payload for manual replay.

**Acceptance criteria:**
- [ ] Transient Kafka failure → retried up to 3 times
- [ ] Permanent failure → logged with payload, HTTP response still 201 (report saved)

---

### T055 — Report Service Docker Image

Same pattern as T028. Depends on T054.

---

## Phase 10 — Admin Service (Java)

### T056 — Spring Boot + Spring Security Setup

**Service:** `admin-service`  
**Language:** Java 21  
**Depends on:** T001  

**Spec:**
Dependencies: Spring Web, Spring Security, JPA (read-only access to `users_db`, `ratings_db`), Actuator, Lombok.

Spring Security config: all endpoints require `X-User-Role: admin` header. Implement as a `OncePerRequestFilter` that reads the header (set by gateway) and populates `SecurityContext`. No JWT re-validation.

**Acceptance criteria:**
- [ ] Request without `X-User-Role: admin` → 403
- [ ] `/actuator/health` is public (excluded from security filter)

---

### T057 — Review Queue Endpoints

**Service:** `admin-service`  
**Language:** Java  
**Depends on:** T056  

**Spec:**
- `GET /admin/queue` — lists accounts in manual review (status = `suspended` in User Service, pulled via HTTP to User Service)
- `GET /admin/users/:id` — full user view: profile, trust score (from Rating Service), report history (from Report Service)
- `POST /admin/users/:id/reinstate` — sets user status back to `active`, publishes `trust.score.updated` with reinstated limits

All inter-service calls use WebClient with Resilience4j.

**Acceptance criteria:**
- [ ] Suspended user appears in queue
- [ ] Reinstate → user active within 1 poll cycle
- [ ] User detail page aggregates data from 3 services correctly

---

### T058 — Trust Score Override

**Service:** `admin-service`  
**Language:** Java  
**Depends on:** T057  

**Spec:**
`PATCH /admin/users/:id/trust-score`  
Body: `{ "score", "reason" }`

Calls Rating Service `PATCH /trust/:userId` with override. Logs the override action with admin's `X-User-Id` and reason.

**Acceptance criteria:**
- [ ] Override applied to Rating Service
- [ ] Override audit log entry created (in-memory log for now, file-backed in prod)

---

### T059 — Account Suspend

**Service:** `admin-service`  
**Language:** Java  
**Depends on:** T057, T102  

T102 added post-T057: this ticket calls `UserServiceClient.setStatus`, which has no real
endpoint to call until T102 ships — see Phase 16.  

**Spec:**
`POST /admin/users/:id/suspend`  
Body: `{ "reason" }`

Calls User Service to set status = `suspended`. Publishes `trust.score.updated` with `request_limit: 0` to remove from discovery.

**Acceptance criteria:**
- [ ] Suspended user removed from Discovery's `scan:eligible_users` within 1 Kafka poll
- [ ] User's active connection requests expired immediately (via Connection Service HTTP call)

---

### T060 — Dashboard Queries

**Service:** `admin-service`  
**Language:** Java  
**Depends on:** T056  

**Spec:**
`GET /admin/stats` — returns:
- Total active users
- Total scans today
- Total connections today (accepted)
- Total reports today
- Top 5 most-reported users (last 7 days)

Data sourced via HTTP calls to respective services. Cache response 60 s in Caffeine.

**Acceptance criteria:**
- [ ] All 5 metrics returned
- [ ] Response cached, subsequent calls within 60 s don't hit downstream services

---

### T061 — Admin Service Docker Image

Same pattern as T028. Depends on T060.

---

## Phase 11 — Angular Frontend

### T062 — Angular PWA Setup

**Service:** `frontend`  
**Language:** TypeScript / Angular 17  
**Depends on:** T001  
**Skills/Commands:** `ng serve`, `ng build`

**Spec:**
`ng add @angular/pwa` — adds service worker, `manifest.webmanifest`, icons.

Configure `ngsw-config.json`:
- Cache strategy `freshness` for API calls (network-first)
- Cache strategy `performance` for assets (cache-first)
- Static routes (`/profile`, `/settings`) pre-cached

`environments/environment.ts` — all API URLs via `process.env.*` (Angular env replacement).

**Acceptance criteria:**
- [ ] `ng build --configuration production` succeeds
- [ ] Lighthouse PWA score ≥ 90
- [ ] App installable on Android Chrome

---

### T063 — Auth Flow (Google Sign-In + OTP)

**Service:** `frontend`  
**Language:** TypeScript  
**Depends on:** T062, T016, T017  

**Spec:**
Two screens: `LoginComponent`, `OtpVerifyComponent`.

- `LoginComponent`: renders Google Sign-In button (`@angular/google-signin-ewf-fortlet` or direct GSI script). On success → call `POST /auth/google`, store JWT in `localStorage`.
- `OtpVerifyComponent`: phone input + 6-digit OTP input. Calls `POST /auth/otp/send` and `POST /auth/otp/verify`.
- `AuthGuard` — redirects unauthenticated users to login.
- `AuthInterceptor` — adds `Authorization: Bearer <jwt>` to all API requests.

**Acceptance criteria:**
- [ ] Full Google → OTP flow completes and JWT is stored
- [ ] Protected routes redirect to login when unauthenticated
- [ ] Expired JWT → refresh attempted, then logout

---

### T064 — Radar UI Component

**Service:** `frontend`  
**Language:** TypeScript / CSS  
**Depends on:** T062, T109 _(added post-T063: Radar is the first real protected-with-content
screen a user reaches, and must come after mandatory Profile Setup — see Phase 18)_  

**Spec:**
`RadarComponent` — animated SVG radar:
- Current user at center
- Rotating sweep animation (CSS `@keyframes`)
- Discovered users appear as animated dots, positioned by approximate bearing and distance
- Tap a dot → opens `UserCardComponent`

`UserCardComponent` — shows: name, photo, rating stars, destination, "leaving in X min", route match %, preferred language, Send Request button. Photo requires a valid JWT to fetch (REQUIREMENTS.md §2, decided during Phase 3 integration testing) — cannot be a plain `<img src="{{photo_url}}">`; fetch it via an authenticated call and bind the resulting blob URL instead. `T067`'s `InboundRequestComponent` reuses this component for the sender's card, so this applies there too, not just the Radar screen.

Mode indicator badge: "GPS" (green) or "BLE" (orange, with range note).

**Start Scan / exit status lifecycle** (REQUIREMENTS.md §3, decided during Phase 3 integration testing — status is not left to only the Settings toggle): tapping Start Scan calls `PATCH /user/users/me` with `{"status": "looking"}` before/alongside starting the scan itself; exiting or closing the scan calls `PATCH /user/users/me` with `{"status": "unavailable"}`. This is the SAME endpoint/field `SettingsComponent`'s status toggle (T070) writes — no separate API, just two different UI triggers for one field. The Settings toggle must remain fully usable independently (e.g. to go "unavailable" mid-scan without leaving the radar screen, or "looking" without ever starting a scan).

**Acceptance criteria:**
- [ ] Radar sweep animation runs continuously while scan is active
- [ ] User card renders all required fields
- [ ] User card's photo is fetched with an authenticated request (not a bare `<img src>`) and still renders correctly
- [ ] Mode badge switches correctly
- [ ] Tapping Start Scan sets `status: looking` via `PATCH /users/me`
- [ ] Exiting/closing the scan sets `status: unavailable` via `PATCH /users/me`
- [ ] Settings toggle (T070) still correctly reflects/overrides status when used independently of scanning

---

### T065 — BLE Mode (Web Bluetooth API)

**Service:** `frontend`  
**Language:** TypeScript  
**Depends on:** T064, T024  

**Spec:**
`BleDiscoveryService`:
1. Detect when device goes offline (`fromEvent(window, 'offline')`).
2. On offline: call `POST /scan/ble/token` (while still resolving from cache), then start BLE advertising (not supported via Web Bluetooth — note: Web Bluetooth supports scanning only, not advertising). Re-architect: use BLE scanning to detect nearby devices that are advertising a known service UUID via a native companion (or flag as future mobile app feature).

**Revised scope for PWA:**  
Web Bluetooth API supports scanning but not advertising from a browser. Update: BLE offline mode in the PWA shows a "Nearby offline users (BLE scan)" UI that initiates a Bluetooth scan for devices advertising the app's service UUID. This requires the companion device to be running a native app or a specific BLE peripheral. For MVP, show the UI and scan, but if no devices found show "No BLE companions found nearby. Enable data to use GPS discovery."

On reconnect: call `POST /scan/ble/resolve` with any detected tokens.

iOS: detect via `navigator.bluetooth === undefined`, show "Bluetooth discovery not supported on iOS. Enable data to continue."

**Acceptance criteria:**
- [ ] Goes offline → BLE mode UI activates
- [ ] `navigator.bluetooth` unavailable → iOS message shown
- [ ] Returns online → GPS mode resumes, resolve called with detected tokens

---

### T066 — Discovery Filters Panel

**Service:** `frontend`  
**Language:** TypeScript  
**Depends on:** T064  

**Spec:**
Slide-up filter panel with:
- Radius slider (0.5 km – 5 km)
- Departure time window (±15 / ±30 / ±60 min)
- Women-only toggle (only shown if user gender = female)

Filters stored in `ScanSessionService`, sent with `POST /scan/start` body.

**Acceptance criteria:**
- [ ] Women-only toggle hidden for non-female users
- [ ] Filter changes apply on next scan start
- [ ] Default values match REQUIREMENTS.md (1 km, ±30 min)

---

### T067 — Connection Request Flow

**Service:** `frontend`  
**Language:** TypeScript  
**Depends on:** T064, T030, T048  

**Spec:**
- Send button on `UserCardComponent` → calls `POST /connections`, shows "Request sent" state.
- `NotificationService` (Angular) subscribes to SignalR hub. On `ConnectionRequest` event → shows in-app banner + sound.
- `InboundRequestComponent` — Accept / Decline buttons, shows sender's card.
- On `RequestAccepted` event → navigate to chat.
- On `RequestDeclined` / `RequestExpired` → show toast.

**Acceptance criteria:**
- [ ] Full send → accept → chat navigation works
- [ ] Decline and expiry show correct feedback
- [ ] SignalR reconnects automatically on connection drop

---

### T068 — Chat UI

**Service:** `frontend`  
**Language:** TypeScript  
**Depends on:** T067, T036  

**Spec:**
`ChatComponent`:
- Message list (reverse scroll, newest at bottom)
- Text input + send button
- "Met Successfully" button (prominent, above input)
- Shows both users' names in header
- Offline banner when disconnected from SignalR

On `ChatOpened` SignalR event → navigate here.  
On `ChatClosed` event → navigate to rating screen.

**Acceptance criteria:**
- [ ] Messages appear in real-time without refresh
- [ ] Met Successfully → confirmation dialog → rating screen
- [ ] Offline state shows banner, input disabled

---

### T069 — Rating Flow

**Service:** `frontend`  
**Language:** TypeScript  
**Depends on:** T068, T042  

**Spec:**
`RatingComponent` — shown after chat closes.
- Shows the other user's name and photo (same authenticated-fetch requirement as `UserCardComponent`, REQUIREMENTS.md §2 — not a bare `<img src>`)
- Tag grid (positive tags green, negative tags red)
- Multi-select (can pick multiple tags)
- Submit button → calls `POST /ratings`
- On timeout path: "Skip" button available

**Acceptance criteria:**
- [ ] At least one tag required on Met Successfully path (submit disabled otherwise)
- [ ] Skip available on timeout path
- [ ] After submit → navigate to home/radar
- [ ] Other user's photo is fetched with an authenticated request and still renders correctly

---

### T070 — Profile + Settings

**Service:** `frontend`  
**Language:** TypeScript  
**Depends on:** T063, T018  

**Spec:**
`ProfileComponent` — edit name, photo (upload), preferred language, gender (one-time set, cannot change after first scan). Displaying the CURRENT photo (before/after upload) needs the same authenticated-fetch treatment as `UserCardComponent` (REQUIREMENTS.md §2) — a bare `<img src="{{photo_url}}">` will 401.  
`SettingsComponent` — status toggle (Looking / Not available), women-only mode toggle (conditional on gender), account info. This toggle is one of TWO places `status` gets written — see T064's Start Scan / exit lifecycle for the other. Toggling here must work correctly regardless of whether a scan is currently active (e.g. flipping to "unavailable" from Settings while radar is still open on another tab/screen).

**Acceptance criteria:**
- [ ] Gender field locked after first scan session
- [ ] Women-only toggle only visible for female users
- [ ] Profile photo upload works (multipart POST to User Service)
- [ ] Current profile photo displays correctly via an authenticated fetch, not a bare `<img src>`
- [ ] Status toggle reflects the current value correctly even when it was last changed by starting/exiting a scan (T064), not just by this component itself

---

### T071 — Admin Dashboard UI

**Service:** `frontend`  
**Language:** TypeScript  
**Depends on:** T057, T058, T059, T060, T102, T103  

T102 and T103 are listed explicitly, not just inherited through T057/T059: T057 already shows
`[x]` done in PROGRESS.md even though its User Service and Report Service calls are currently
broken (see Phase 16), so dependency-checking `T057` alone would NOT catch the gap — this UI's
"User detail" and "Queue list" pages are the first place that breakage becomes visible on screen
(nulled-out profile fields, an empty suspended-accounts queue, a report-history section that
never loads) instead of just an exception in a server log. Do not start this ticket until T102
AND T103 both show `[x]` in PROGRESS.md, even if T057/T059/T060 are already done.

**Spec:**
`AdminModule` — lazy loaded, guarded by `AdminGuard` (checks `X-User-Role` claim in JWT).

Pages:
- Queue list (flagged accounts)
- User detail (profile + trust score + reports)
- Stats dashboard (T060 data)

**Acceptance criteria:**
- [ ] Non-admin JWT → cannot access admin routes
- [ ] Suspend and reinstate actions update UI immediately
- [ ] Stats dashboard refreshes every 60 s

---

### T072 — Offline State Handling

**Service:** `frontend`  
**Language:** TypeScript  
**Depends on:** T065  

**Spec:**
`OfflineService` — monitors `online`/`offline` events. When offline:
- Static cached screens work
- Discovery switches to BLE (T065)
- Chat shows offline banner, disables input
- All API error responses from service worker fallback → show user-friendly message

**Acceptance criteria:**
- [ ] Profile screen loads from cache when offline
- [ ] Chat input disabled when SignalR disconnected
- [ ] API failure → toast "You appear to be offline" instead of raw error

---

## Phase 12 — Testing

### T081 — Unit Tests: Java Services

**Service:** All Java services  
**Language:** Java / JUnit 5 + Mockito  
**Depends on:** T028, T034, T046, T055, T061  

**Spec:**
Per service, minimum test coverage:
- All `@Service` methods with mocked repositories
- `TrustScoreCalculator` fully unit tested (T043 has specific cases)
- Kafka producer: verify `KafkaTemplate.send()` called with correct topic + payload
- Controller layer: `@WebMvcTest` for each endpoint (happy path + validation errors)

Target: 80% line coverage on service + domain layers.

**Acceptance criteria:**
- [ ] `mvn test` passes for all Java services
- [ ] Coverage report generated (Jacoco)
- [ ] `TrustScoreCalculator` has ≥ 10 test cases

---

### T082 — Unit Tests: .NET Services

**Service:** All .NET services  
**Language:** C# / xUnit + Moq  
**Depends on:** T020, T040, T050  

**Spec:**
Per service:
- All service-layer methods with mocked dependencies
- Controller tests using `WebApplicationFactory<Program>`
- Kafka producer tests: mock `IProducer`, verify publish calls

**Acceptance criteria:**
- [ ] `dotnet test` passes for all .NET services
- [ ] Coverage ≥ 80% on service layer (Coverlet)

---

### T083 — Integration Tests: Java (Testcontainers)

**Service:** Discovery, Connection, Rating  
**Language:** Java / Testcontainers  
**Depends on:** T081  

**Spec:**
Use Testcontainers to spin up real SQL Server + Kafka containers per test class. Test the full stack: HTTP request → JPA → Kafka → consumer → DB assertion.

Minimum: one integration test per Kafka producer/consumer pair.

**Acceptance criteria:**
- [ ] Tests spin up containers automatically
- [ ] Kafka round-trip test: produce event → consumer processes → DB state verified
- [ ] Tests are independent (no shared state between test classes)

---

### T084 — Integration Tests: .NET (Testcontainers)

**Service:** User Service, Chat Service  
**Language:** C# / Testcontainers.MsSql + Testcontainers.MongoDb  
**Depends on:** T082  

Same pattern as T083 for .NET services.

---

### T085 — E2E Tests (Playwright)

**Service:** `frontend` + all services  
**Language:** TypeScript / Playwright  
**Depends on:** T072, all backend services  

**Spec:**
Three E2E scenarios:
1. **Happy path:** User A and User B both sign in → scan → A sends request → B accepts → chat opens → both tap Met → rating submitted.
2. **Expiry path:** Request expires after TTL → both users see expiry notification.
3. **Report flow:** User reports another → report appears in admin queue.

Run against `docker compose` environment.

**Acceptance criteria:**
- [ ] All 3 scenarios pass
- [ ] Tests run headless in CI (`playwright test --reporter=list`)

---

### T086 — Load Test: Discovery Query

**Service:** `discovery-service`  
**Language:** k6  
**Depends on:** T083  

**Spec:**
k6 script: 50 virtual users, each running `GET /scan/nearby` for 60 s.  
Assert P95 latency ≤ 500 ms (REQUIREMENTS.md NFR).

**Acceptance criteria:**
- [ ] P95 ≤ 500 ms at 50 VU
- [ ] No errors above 1%

---

## Phase 13 — Observability

### T087 — OpenTelemetry: Java Services

**Service:** All Java services  
**Language:** Java  
**Depends on:** T028, T034, T046, T055, T061  

**Spec:**
Add `opentelemetry-spring-boot-starter` to all Java services. Configure OTLP exporter to `process.env.OTEL_EXPORTER_OTLP_ENDPOINT`. Auto-instrumentation covers HTTP + JDBC + Kafka.

Log format: JSON (Logback with `logstash-logback-encoder`). Every log line includes `traceId`, `spanId`, `service.name`.

**Acceptance criteria:**
- [ ] Trace IDs appear in logs
- [ ] HTTP spans visible in OTLP-compatible backend (e.g., Jaeger in Docker Compose)
- [ ] Kafka consumer/producer spans linked to HTTP parent

---

### T088 — OpenTelemetry: .NET Services

**Service:** All .NET services  
**Language:** C#  
**Depends on:** T020, T040, T050  

**Spec:**
Add `OpenTelemetry.Extensions.Hosting`, `OpenTelemetry.Instrumentation.AspNetCore`, `OpenTelemetry.Instrumentation.Http`, `OpenTelemetry.Exporter.OpenTelemetryProtocol`.

Log format: Serilog JSON sink. Every log includes `TraceId`, `SpanId`.

**Acceptance criteria:**
- [ ] Same traceId propagates from Gateway → .NET service → Kafka → Java service
- [ ] Logs structured as JSON

---

### T089 — Jaeger in Docker Compose

**Service:** `/infra`  
**Language:** YAML  
**Depends on:** T004  

**Spec:**
Add Jaeger all-in-one to `docker-compose.yml`. OTLP endpoint on port 4317. Jaeger UI on port 16686.

**Acceptance criteria:**
- [ ] `http://localhost:16686` shows Jaeger UI
- [ ] Traces from T087/T088 visible after running a request

---

### T090 — Health Checks Consolidation

**Service:** All services  
**Language:** Mixed  
**Depends on:** all service Docker images  

**Spec:**
Verify every service's Docker healthcheck passes in `docker compose ps`. Add a `/infra/healthcheck.sh` script that polls all 9 service health endpoints and exits 0 only when all are UP.

**Acceptance criteria:**
- [ ] `docker compose ps` shows all services as `healthy`
- [ ] `./infra/healthcheck.sh` exits 0 when stack is fully up

---

## Quick Reference

| ID | Title | Phase | Lang | Depends |
|---|---|---|---|---|
| T001 | Monorepo Scaffold | 0 | — | — |
| T002 | Kafka Topic Contracts | 0 | JSON | T001 |
| T003 | Shared Error Envelope | 0 | C#/Java | T001 |
| T004 | Docker Compose Infra | 0 | YAML | T001 |
| T005 | OpenAPI Specs | 0 | YAML | T002,T003 |
| T006 | SQL Server Schemas | 1 | SQL | T004 |
| T007 | MongoDB Setup | 1 | YAML | T004 |
| T008 | Redis Setup | 1 | YAML | T004 |
| T009 | Kafka Topics Init | 1 | Shell | T004 |
| T010 | Scoop + JDK Install Script | 1 | PS1 | — |
| T011 | YARP Gateway Setup | 2 | .NET | T001,T003 |
| T012 | JWT Validation Middleware | 2 | .NET | T011 |
| T013 | Rate Limiting | 2 | .NET | T012 |
| T014 | Gateway Docker | 2 | Docker | T013 |
| T015 | User Service Setup | 3 | .NET | T001,T003,T006 |
| T016 | Google OAuth + JWT | 3 | .NET | T015 |
| T017 | Phone OTP | 3 | .NET | T016 |
| T018 | Profile CRUD | 3 | .NET | T016 |
| T019 | Identity Verification | 3 | .NET | T018 |
| T020 | Kafka: user.verified | 3 | .NET | T017,T018,T009 |
| T021 | Discovery Setup | 4 | Java | T001,T008,T009 |
| T022 | Geospatial + Scan Session | 4 | Java | T021,T006 |
| T023 | GPS Discovery Query | 4 | Java | T022 |
| T024 | BLE Token | 4 | Java | T022 |
| T025 | Kafka Consumers (Discovery) | 4 | Java | T021,T009 |
| T026 | Redis Cache Layer | 4 | Java | T021 |
| T027 | Resilience4j Circuit Breaker | 4 | Java | T026 |
| T028 | Discovery Docker | 4 | Docker | T027 |
| T029 | Connection Service Setup | 5 | Java | T001,T006 |
| T030 | Request Lifecycle Endpoints | 5 | Java | T029 |
| T031 | TTL Expiry Job | 5 | Java | T030 |
| T032 | Kafka Producer (Connection) | 5 | Java | T030,T031,T009 |
| T033 | Kafka Consumer (Trust) | 5 | Java | T032 |
| T034 | Connection Docker | 5 | Docker | T033 |
| T035 | Chat Service Setup | 6 | .NET | T001,T007 |
| T036 | SignalR Hub | 6 | .NET | T035 |
| T037 | Chat Lifecycle | 6 | .NET | T036 |
| T038 | Kafka Consumer (connection.accepted) | 6 | .NET | T037,T009 |
| T039 | Kafka Producer (chat.closed) | 6 | .NET | T037 |
| T040 | Chat Docker | 6 | Docker | T039 |
| T041 | Rating Service Setup | 7 | Java | T001,T006 |
| T042 | Rating Submission | 7 | Java | T041 |
| T043 | Trust Score Algorithm | 7 | Java | T042 |
| T044 | Kafka Consumer+Producer (Rating) | 7 | Java | T043,T009 |
| T045 | Trust Score Endpoints | 7 | Java | T044 |
| T046 | Rating Docker | 7 | Docker | T045 |
| T047 | FCM Setup | 8 | .NET | T001 |
| T048 | SignalR Notification Hub | 8 | .NET | T047 |
| T049 | Kafka Consumers (Notification) | 8 | .NET | T048,T009 |
| T050 | Notification Docker | 8 | Docker | T049 |
| T051 | Report Service Setup (MongoDB) | 9 | Java | T001,T007 |
| T052 | Report Submission | 9 | Java | T051 |
| T053 | Escalation Threshold | 9 | Java | T052 |
| T054 | Kafka Producer + Retry (Report) | 9 | Java | T052 |
| T055 | Report Docker | 9 | Docker | T054 |
| T056 | Admin Service + Spring Security | 10 | Java | T001 |
| T057 | Review Queue Endpoints | 10 | Java | T056 |
| T058 | Trust Score Override | 10 | Java | T057 |
| T059 | Account Suspend | 10 | Java | T057 |
| T060 | Dashboard Queries | 10 | Java | T056 |
| T061 | Admin Docker | 10 | Docker | T060 |
| T062 | Angular PWA Setup | 11 | TS | T001 |
| T063 | Auth Flow | 11 | TS | T062,T016,T017 |
| T064 | Radar UI | 11 | TS | T062,T109 |
| T065 | BLE Mode | 11 | TS | T064,T024 |
| T066 | Discovery Filters Panel | 11 | TS | T064 |
| T067 | Connection Request Flow | 11 | TS | T064,T030,T048 |
| T068 | Chat UI | 11 | TS | T067,T036 |
| T069 | Rating Flow | 11 | TS | T068,T042 |
| T070 | Profile + Settings | 11 | TS | T063,T018 |
| T071 | Admin Dashboard UI | 11 | TS | T057,T058,T059,T060 |
| T072 | Offline State Handling | 11 | TS | T065 |
| T081 | Unit Tests: Java | 12 | Java | T028,T034,T046,T055,T061 |
| T082 | Unit Tests: .NET | 12 | C# | T020,T040,T050 |
| T083 | Integration Tests: Java | 12 | Java | T081 |
| T084 | Integration Tests: .NET | 12 | C# | T082 |
| T085 | E2E Tests (Playwright) | 12 | TS | T072 |
| T086 | Load Test: Discovery | 12 | k6 | T083 |
| T087 | OTel: Java | 13 | Java | T028+ |
| T088 | OTel: .NET | 13 | C# | T020+ |
| T089 | Jaeger in Docker Compose | 13 | YAML | T004 |
| T090 | Health Checks Consolidation | 13 | Shell | all |
| T091 | Outbox: shared-java-lib module | 14 | Java | T003 |
| T092 | Outbox: .NET shared middleware | 14 | .NET | T003 |
| T093 | Outbox: apply to all Java services | 14 | Java | T091 |
| T094 | Outbox: apply to all .NET services | 14 | .NET | T092 |
| T095 | Idempotency: consumer dedup (Java) | 14 | Java | T093 |
| T096 | Saga state: ConnectionLifecycleSaga | 14 | Java+.NET | T094,T095 |
| T097 | Tomcat Connector Tuning | 15 | Java | T028 |
| T098 | Kestrel Limits Tuning | 15 | .NET | T014 |
| T099 | Load Test: Connector Saturation | 15 | k6 | T097,T086 |
| T100 | Graceful Shutdown & Connection Draining | 15 | Java+.NET | T097,T098 |
| T101 | Where ngrok Actually Sits (write-up) | 15 | Markdown | T097,T098 |

---

## Phase 14 — Saga + Outbox

### T091 — Outbox Module: shared-java-lib

**Service:** `shared-java-lib`  
**Language:** Java  
**Depends on:** T003  
**Skills/Commands:** `mvn install`

**Spec:**
Add to the shared Maven library (T003):

1. `OutboxEvent` JPA entity:
   ```java
   @Entity @Table(name = "outbox")
   class OutboxEvent {
     UUID id;              // event_id, used by consumers for dedup
     String topic;
     String partitionKey;
     String payload;       // JSON
     String status;        // 'pending' | 'processed' | 'failed'
     Instant createdAt;
     Instant processedAt;
   }
   ```

2. `OutboxRepository extends JpaRepository<OutboxEvent, UUID>`

3. `OutboxRelay` — `@Component` with `@Scheduled(fixedDelay = 500)`:
   - Fetches top 50 `status='pending'` records ordered by `created_at`
   - Publishes each to Kafka via `KafkaTemplate`
   - On success: marks `status='processed'`, sets `processedAt`
   - On failure after 3 retries: marks `status='failed'`, logs full payload

4. `OutboxService.publish(topic, partitionKey, payload)` — used by services to write to outbox in the same transaction as the business record.

All Java services that produce Kafka events import this module and call `OutboxService.publish()` instead of calling `KafkaTemplate` directly.

**Acceptance criteria:**
- [ ] `OutboxRelay` publishes pending events within 500 ms of insert
- [ ] If Kafka is down: events stay as `pending`, no data loss
- [ ] `OutboxRelay` is idempotent — re-running never double-publishes a `processed` event
- [ ] Module installs with `mvn install -pl shared-java-lib`

---

### T092 — Outbox Middleware: .NET Services

**Service:** `shared .NET lib`  
**Language:** .NET 9  
**Depends on:** T003  
**Skills/Commands:** none

**Spec:**
Create a shared class library project `Karwan.Outbox` (NuGet-style, referenced by all .NET services).

1. `OutboxMessage` EF Core entity (same shape as T091 Java entity).
2. `OutboxRelay : BackgroundService` — polls every 500 ms, publishes via `IProducer<string, string>`, marks processed.
3. `IOutboxService.PublishAsync(topic, partitionKey, payload)` — writes to outbox table in caller's `DbContext` transaction.

Registration: `services.AddOutbox<TDbContext>()` extension method.

**Acceptance criteria:**
- [ ] Same guarantees as T091 — no double publish, no lost events
- [ ] Works with the existing `UsersDbContext` and `ChatDbContext` transaction scopes

---

### T093 — Apply Outbox to All Java Services

**Service:** Connection, Rating, Report services  
**Language:** Java  
**Depends on:** T091, T032, T044, T054  

**Spec:**
Replace all direct `KafkaTemplate.send()` calls in Java services with `OutboxService.publish()`.

For each service:
1. Add `outbox` table Flyway migration (same schema as T091 entity).
2. Inject `OutboxService` where `KafkaTemplate` was used.
3. Wrap business record write + outbox write in a single `@Transactional` block.
4. Remove direct `KafkaTemplate` injection from business services (only `OutboxRelay` uses it now).

Services affected: Connection (T032), Rating (T044), Report (T054).

**Acceptance criteria:**
- [ ] Kill Kafka mid-request → business record saved, outbox record saved, event published when Kafka recovers
- [ ] No direct `KafkaTemplate` calls remain outside of `OutboxRelay`
- [ ] Each service's `outbox` table visible in SQL Server

---

### T094 — Apply Outbox to All .NET Services

**Service:** User Service, Chat Service  
**Language:** .NET 9  
**Depends on:** T092, T020, T039  

Same pattern as T093 for .NET services (User: T020, Chat: T039).

**Acceptance criteria:**
- [ ] Same transactional guarantees as T093
- [ ] `outbox` table present in `users_db` and `chat_db`

---

### T095 — Consumer Idempotency (Java)

**Service:** All Java Kafka consumers  
**Language:** Java  
**Depends on:** T093  

**Spec:**
Add to `shared-java-lib`:

1. `ProcessedEvent` JPA entity: `(event_id UUID PK, processed_at INSTANT)`.
2. `IdempotencyFilter` — called at the start of every `@KafkaListener` method:
   - Check if `event_id` exists in `processed_events` table.
   - If yes: log `"Duplicate event {event_id}, skipping"` and return early.
   - If no: process, then insert `processed_events` record.
3. Pruning job: delete `processed_events` records older than 7 days (runs daily).

All Java `@KafkaListener` methods must call `idempotencyFilter.check(eventId)` as their first line.

**Acceptance criteria:**
- [ ] Publishing the same event twice → processed exactly once
- [ ] Duplicate log line appears on second delivery
- [ ] `processed_events` pruned after 7 days

---

### T096 — ConnectionLifecycleSaga State Tracking

**Service:** Connection Service (Java), Chat Service (.NET)  
**Language:** Java + .NET  
**Depends on:** T094, T095  

**Spec:**
Implement saga state tracking for the `ConnectionLifecycleSaga` across both services.

**Connection Service (Java):**
- Add `saga_state` table (see REQUIREMENTS.md schema).
- On `ACCEPTED` transition: insert saga record `{ saga_id: connection_id, saga_type: 'ConnectionLifecycle', current_step: 'CHAT_OPENING', status: 'in_progress' }`.
- Consume `connection.chat-opened` event (new topic — add to T002 contracts; Chat Service publishes it right after successfully creating the room, via its own outbox): update saga to `{ current_step: 'CHAT_OPEN', status: 'in_progress' }`. This transition is what lets the timeout job below tell "opened fine, still chatting" apart from "never opened."
- Consume `chat.closed` event: update saga to `{ current_step: 'COMPLETED', status: 'completed' }`.
- Scheduled timeout job (`@Scheduled`, runs every minute): query `saga_state` WHERE `current_step = 'CHAT_OPENING'` AND `status = 'in_progress'` AND `updated_at` older than 5 minutes — filtered on this specific step name, not just `status`, so a row that already advanced to `CHAT_OPEN` never matches again regardless of how long the chat runs. For any match: compensating transaction → revert connection status to `PENDING`, update saga `status: 'compensating'`, publish `connection.chat-failed` event (new topic — add to T002 contracts).

**Chat Service (.NET):**
- Add `saga_state` EF Core entity.
- On `connection.accepted` Kafka event: insert saga record `{ current_step: 'CHAT_OPEN', status: 'in_progress' }`.
- On successfully creating the chat room: publish `connection.chat-opened` event (new topic — add to T002 contracts), via this service's own outbox in the same transaction as room creation.
- On chat close (any path): update saga to `completed`.
- If chat room creation fails: publish `connection.chat-failed` event.

**Acceptance criteria:**
- [ ] Saga record created when connection accepted
- [ ] Happy path: saga reaches `completed` after chat closes
- [ ] `connection.chat-opened` received → Connection Service saga moves to `CHAT_OPEN`, and the timeout job leaves it alone even after 5+ minutes of continued chatting
- [ ] Compensating path: kill Chat Service after accept (so `connection.chat-opened` is never published) → Connection Service detects timeout → reverts to PENDING within 5 min → saga shows `compensating`
- [ ] `connection.chat-failed` and `connection.chat-opened` topics added to Kafka init script (T009)

---

## Phase 15 — Transport Layer: Connector Tuning (Bonus, beyond the original 96 tasks)

Everything ngrok doesn't teach you. ngrok tunnels traffic to a local port — it says nothing about
what happens once a request arrives at that port: how many connections the server can hold open,
what happens when its worker thread pool is full, whether an in-flight request survives a restart.
This phase makes that layer (Tomcat for Java services, Kestrel for .NET services) visible and
deliberately tuned on two representative services — discovery-service and api-gateway — rather
than across all nine, then proves the tuning matters by breaking it under real load on purpose.

### T097 — Tomcat Connector Tuning

**Service:** discovery-service (Java)
**Language:** Java
**Depends on:** T028

**Spec:**
Add explicit `server.tomcat.threads.max`, `threads.min-spare`, `accept-count`,
`connection-timeout`, `max-connections` to discovery-service's `application.yml` under the `dev`
profile, replacing Spring Boot's untouched defaults with small, deliberately visible values
(`threads.max: 10`, `accept-count: 5`) so saturation is reachable and observable in local testing.
Confirm Actuator exposes `tomcat.threads.busy` / `tomcat.threads.config.max` /
`tomcat.threads.current`. Document, in plain English, the acceptor-thread → worker-thread-pool →
OS-level accept-count backlog chain, and what happens to a request once both are exhausted (the OS
refuses the connection outright).

**Acceptance criteria:**
- [ ] `application.yml` dev profile has explicit, commented Tomcat connector settings
- [ ] `/actuator/metrics/tomcat.threads.busy` and `/actuator/metrics/tomcat.threads.config.max`
      return real numbers matching configuration
- [ ] Plain-English explanation of the connector chain exists in the skill file or a new docs file

---

### T098 — Kestrel Limits Tuning

**Service:** api-gateway (.NET)
**Language:** C#
**Depends on:** T014

**Spec:**
Configure `KestrelServerOptions` in `Program.cs` via `ConfigureKestrel(...)`: `MaxConcurrentConnections`,
`MaxConcurrentUpgradedConnections` (the WebSocket-upgrade-specific limit, counted separately from
plain HTTP — relevant here because the gateway proxies Chat/Notification Service's SignalR hubs),
`KeepAliveTimeout`, `RequestHeadersTimeout` — all from environment variables, no hardcoded values.
Document why upgraded connections need their own separate limit from plain HTTP ones.

**Acceptance criteria:**
- [ ] All four Kestrel limits configured from env vars
- [ ] A plain HTTP connection and a SignalR upgrade are demonstrably counted against two separate
      limits (manually verified)
- [ ] Plain-English explanation of the upgraded-vs-plain distinction exists in a code comment or
      skill file

---

### T099 — Load Test: Connector Saturation

**Service:** discovery-service (k6 against it)
**Language:** k6
**Depends on:** T097, T086

**Spec:**
Extend T086's existing k6 script. Run it twice against discovery-service: once with T097's
deliberately undersized pool (`threads.max: 10`) at a concurrency well past that limit, capturing
k6's latency/error output plus sampled `tomcat.threads.busy` showing saturation; once with the
pool sized to comfortably cover the same concurrency, showing no saturation. Record both runs'
output side by side as the evidence.

**Acceptance criteria:**
- [ ] Undersized run shows measurably worse latency/errors with threads pinned at max
- [ ] Correctly-sized run shows no connector-induced errors at the same concurrency
- [ ] Both runs' output captured verbatim in the ticket's QA file

---

### T100 — Graceful Shutdown & Connection Draining

**Service:** discovery-service (Java), api-gateway (.NET)
**Language:** Java + .NET
**Depends on:** T097, T098

**Spec:**
Enable Spring Boot's graceful shutdown (`server.shutdown: graceful`,
`spring.lifecycle.timeout-per-shutdown-phase`) on discovery-service. On api-gateway, make the host
shutdown grace period explicit (`ConfigureHostOptions(opts => opts.ShutdownTimeout = ...)`) and log
`IHostApplicationLifetime.ApplicationStopping`. Demonstrate with a deliberately slow endpoint: a
request in flight when `docker compose stop` is issued completes cleanly with graceful shutdown
enabled, and is cut off without it — captured as explicit before/after evidence.

**Acceptance criteria:**
- [ ] Without graceful shutdown: slow in-flight request is cut off by a mid-request stop
- [ ] With graceful shutdown: the identical request completes despite a mid-request stop
- [ ] Both services log a clear message when shutdown begins

---

### T101 — Where ngrok Actually Sits (write-up)

**Service:** docs (no running service)
**Language:** Markdown
**Depends on:** T097, T098

**Spec:**
Write `docs/request-path.md`: a labeled diagram tracing one request end to end — client → ngrok
edge (TLS terminates here) → plain HTTP tunnel → api-gateway's Kestrel connector (T098) → YARP →
downstream service's own connector (T097) → controller code. Explain where TLS terminates, what
ngrok's free tier gives you zero control over (backlog, connection limits) versus what T097/T098
do give you control over, and what a real load balancer would add in ngrok's place.

**Acceptance criteria:**
- [ ] Diagram shows every hop with the tool/layer responsible, naming T097/T098 where they apply
- [ ] States where TLS terminates and why it matters
- [ ] Clearly contrasts what ngrok does NOT control against what T097/T098 do control

---

## Phase 16 — Cross-Service Gaps for Admin Service (Bonus, discovered via T057 downstream-endpoint audit)

T057 (Admin Service's review queue) shipped already calling three endpoints on User Service and
one on Report Service that don't exist in either service's real codebase — the downstream
contracts were assumed when T057 was ticketed, never actually specified or built. Two of the
three User Service gaps and the one Report Service gap are self-documented as `KNOWN GAP` in
admin-service's own client interfaces (`UserServiceClient.java`, `ReportServiceClient.java`); a
third (the admin user-detail view hitting the wrong, privacy-minimized public DTO) was found only
by manually diffing the client's expected JSON shape against the real controller's response. This
phase builds the missing companion endpoints so T057 actually works end to end and T059 (which
is explicitly blocked on the same User Service gap) can proceed.

### T102 — Admin Internal Account-Status Endpoints

**Service:** user-service (.NET)
**Language:** C#
**Depends on:** T057, T018

**Spec:**
Add an `AccountStatus` field to `User` (separate from the existing availability `Status` column)
plus three internal-only endpoints (Docker-network reachable only, same trust boundary as the
existing `GET /users/internal/{id}/fcm-token`): `GET /users/internal?accountStatus=suspended`,
`GET /users/internal/{id}`, and `PUT /users/internal/{id}/account-status`. Response shapes must
match admin-service's already-shipped `UserServiceClientImpl` wire DTOs exactly
(`user_id`/`display_name`/`account_status`/`suspended_at`). Companion fix: update
admin-service's `UserServiceClientImpl` to call the new `/users/internal/...` paths instead of
the public `/users`/`/users/{id}` paths it currently (incorrectly) targets.

**Acceptance criteria:**
- [ ] All three internal endpoints return the exact wire shapes `UserServiceClientImpl` expects
- [ ] `AccountStatus`/`SuspendedAt` are new columns, independent of the existing `Status` column
- [ ] admin-service's `UserServiceClientImpl` updated to call the new internal paths
- [ ] `UserServiceClient.java`'s `KNOWN GAP` comments removed now that the gap is closed

---

### T103 — Report History by Target Endpoint

**Service:** report-service (Java)
**Language:** Java
**Depends on:** T057, T053

**Spec:**
Add `GET /reports?reportedId={userId}` to `ReportController`, exposing the already-existing
`ReportRepository.findByReportedId()` query (used internally since T053's escalation check) as a
new endpoint. Returns `List<ReportResponse>` — the same response type `/reports` and
`/reports/queue` already use; no new DTO needed, and no shape mismatch exists against
admin-service's already-shipped `ReportServiceClientImpl.ReportDto`, only a missing route.

**Acceptance criteria:**
- [ ] Returns every report filed against the target user, any status, not just escalated
- [ ] Empty array (not 404) when the target has zero reports
- [ ] `ReportServiceClient.java`'s `KNOWN GAP` comment removed now that the gap is closed

---

### T104 — Admin Bulk-Expire Connections Endpoint

**Service:** connection-service (Java)
**Language:** Java
**Depends on:** T030

**Spec:**
Add `PUT /admin/connections/users/{userId}/expire-active` to `ConnectionController` (or a new
`AdminConnectionController`, matching whichever shape fits the existing controller layout best),
callable only with `X-User-Role: admin`. Transitions every connection request where `userId` is
either `requester_id` or `recipient_id` and `status` is `PENDING` or `ACCEPTED` to `EXPIRED`, in a
single call — admin-service's suspend flow (T059) needs this to immediately clear a suspended
user's active connections rather than waiting for T031's per-request TTL expiry job. Reuses the
existing `connection.expired` Kafka producer path (T032's `OutboxRelay`) per-transitioned-row, same
as the TTL expiry job does — do not add a second Kafka producer or a bulk/summary event type.

**Acceptance criteria:**
- [ ] Every `PENDING`/`ACCEPTED` connection where the user is requester or recipient transitions to `EXPIRED`
- [ ] A `connection.expired` event is published per transitioned connection, via the existing outbox/relay path
- [ ] Returns `200 OK` with a count of connections expired (`0` is a valid, non-error result when the user had none active)
- [ ] Rejects with `403` when `X-User-Role` is not `admin`

---

## Phase 17 — Cross-Service Gaps for Admin Service — Dashboard Stats (Bonus, discovered via T060 downstream-endpoint audit)

T060 (Admin Service's dashboard) was ticketed against four downstream services' aggregate-stats
endpoints that, like Phase 16's gaps, were assumed in SPECS.md but never actually specified or
built — confirmed by reading `contracts/openapi/user-service.yaml`, `discovery-service.yaml`,
`connection-service.yaml`, and `report-service.yaml` directly against each of T060's 5 metrics.
Tech Lead decision: ship one narrow, admin-only stats endpoint per owning service (Database per
Service — each service answers its own aggregate query over its own data) rather than have
Admin Service query another service's database directly or ship with 3 of 5 metrics stubbed.
Report Service's "total reports today" metric does NOT get a new endpoint here — T060's own
audit found the existing admin-only `GET /reports` is good enough to filter/count client-side —
only "top 5 most-reported" needs new Report Service work, since `/reports/queue` (T053) is
reportedly NOT a substitute (escalated-only, stale snapshot count, wrong window).

### T105 — Admin Stats Endpoint — Total Active Users

**Service:** user-service (.NET)
**Language:** C#
**Depends on:** T102

**Spec:**
Add `GET /users/internal/stats`, internal-only (Docker-network reachable only, guarded by the
same `X-Internal-Service-Key` check as T102's three internal endpoints — reuse
`TryAuthorizeInternalCall`, do not duplicate the guard a fifth time). Returns
`{ "total_active_users": <count> }`: the count of users where `AccountStatus` is NOT `suspended`
AND `IsOnboardingComplete` is `true` — a genuinely active, verified user in circulation, not
merely a row in the table (an incomplete signup or a suspended account is not "active" for this
metric, same two-different-axes reasoning T102 already established for `AccountStatus` vs.
`Status`). Companion fix: admin-service's `UserServiceClient` gets a new `getStats()` method
calling this endpoint.

**Acceptance criteria:**
- [ ] `total_active_users` = count of users with `AccountStatus != suspended` AND `IsOnboardingComplete = true`
- [ ] Endpoint rejects a request missing or mismatching `X-Internal-Service-Key`, same as T102's other internal endpoints
- [ ] admin-service's `UserServiceClient` gains a `getStats()` call against this endpoint

---

### T106 — Admin Stats Endpoint — Total Scans Today

**Service:** discovery-service (Java)
**Language:** Java
**Depends on:** T022

**Spec:**
Add `GET /admin/scan/stats` via a new `AdminScanController`. **Tech Lead decision (2026-10-25):**
unlike T104/T107's plain `@RequestHeader` guard clause, this endpoint is guarded with real Spring
Security method security — `@EnableMethodSecurity` + `@PreAuthorize("hasRole('ADMIN')")` directly
on the controller method — deliberately chosen *because* `AdminScanController` is a brand-new
class with no sibling method on an existing manual-guard controller to stay consistent with,
making it a clean place to learn the annotation-based style. This is a third real pattern for the
exact same "is this caller an admin" question, alongside T056's path-matcher
`SecurityFilterChain`/`AdminRoleAuthenticationFilter` (admin-service) and T104/T107's manual
`@RequestHeader` guard clause (connection-service) — all three enforce the identical rule from
the identical `X-User-Role` header, at three different layers (filter-chain config, a hand-written
`if`, and a method-level annotation), worth comparing side by side. Needs: the
`spring-boot-starter-security` dependency (not yet in discovery-service's `pom.xml`); a
`DiscoveryAdminRoleAuthenticationFilter` (`OncePerRequestFilter`, same shape as T056's
`AdminRoleAuthenticationFilter`) that reads `X-User-Role` and populates
`SecurityContextHolder` only when it equals `admin`, so `@PreAuthorize`'s `hasRole(...)` check has
an `Authentication` to evaluate; a `SecurityConfig` with `csrf().disable()`,
`sessionManagement(STATELESS)`, and `authorizeHttpRequests().anyRequest().permitAll()` — method
security does the actual gating here, not the filter chain's own authorization rule, so every
non-admin endpoint (`/scan/*`, `/actuator/health`) stays reachable exactly as before this ticket;
and an `AccessDeniedHandler` returning this project's shared `{code, message, traceId}`
`ErrorResponse` envelope (same reasoning as T056's own `AdminAccessDeniedHandler` — a Spring
Security rejection happens before `GlobalExceptionHandler` ever sees it). Returns
`{ "total_scans_today": <count> }`: a SQL Server count query against
`scan_sessions.started_at >= <start of current UTC day>`. This is deliberately a SQL query, not a
Redis read — `scan:active_sessions` (T023) only ever holds sessions that are *currently* active,
which answers a different question ("how many people are scanning right now") than "how many scan
sessions started today" (includes sessions already stopped).

**Acceptance criteria:**
- [ ] `total_scans_today` counts `scan_sessions` rows with `started_at` on or after the current UTC day's start
- [ ] Authorization is enforced via `@PreAuthorize("hasRole('ADMIN')")` on the controller method, not a manual `@RequestHeader` guard clause
- [ ] Every non-admin discovery-service endpoint (`/scan/*`, `/actuator/health`) remains reachable with no role check, unaffected by this ticket's `SecurityConfig`
- [ ] A rejection (missing/wrong `X-User-Role`) returns this project's standard `{code, message, traceId}` error envelope, not Spring Security's bare default 403
- [ ] Rejects with `403` when `X-User-Role` is not `admin`
- [ ] admin-service gets a new `DiscoveryServiceClient.getStats()` call against this endpoint

---

### T107 — Admin Stats Endpoint — Total Connections Accepted Today

**Service:** connection-service (Java)
**Language:** Java
**Depends on:** T030, T104

**Spec:**
Add `GET /admin/connections/stats` as a new method on T104's existing `AdminConnectionController`
(nests naturally under `/admin/connections`, same `X-User-Role: admin` guard-clause shape as its
own `expireActiveConnections` method — reuse the class, do not create a second admin controller).
Returns `{ "total_connections_accepted_today": <count> }`: a count of `connection_requests` rows
where `status = ACCEPTED` and the timestamp of the transition *into* `ACCEPTED` falls on the
current UTC day — use whichever column `acceptConnection` (T030) already writes for that
transition (e.g. `updated_at`), not `created_at` (the request's original send time, which could
be days earlier than today's accept).

**Acceptance criteria:**
- [ ] `total_connections_accepted_today` counts connections whose status transitioned to `ACCEPTED` on the current UTC day
- [ ] Rejects with `403` when `X-User-Role` is not `admin`
- [ ] admin-service gets a new `ConnectionServiceClient.getStats()` call against this endpoint

---

### T108 — Top Reported Users Endpoint

**Service:** report-service (Java)
**Language:** Java
**Depends on:** T053

**Spec:**
Add `GET /reports/top-reported?days=7&limit=5` to the existing `ReportController` (admin-only,
same `X-User-Role` guard as `/reports` and `/reports/queue`), defaulting `days` to 7 and `limit`
to 5 when omitted. Returns the top `limit` reported users by raw report count over a rolling
`days`-day window, across every report status — a live MongoDB aggregation
(`$match` on `createdAt >= now - days`, `$group` by `reportedId` with a count, `$sort` descending,
`$limit`), NOT a reuse of `/reports/queue`'s shape: that endpoint only returns already-`escalated`
reports sorted by a point-in-time snapshot count taken when escalation happened, which silently
excludes a user with multiple recent reports who hasn't crossed the escalation threshold yet, and
can be stale relative to "right now" — a fundamentally different query, per T060's own audit.
Response: `List<TopReportedUserDto>` — `{ reported_id, report_count }` per entry.

**Acceptance criteria:**
- [ ] Returns up to `limit` `reported_id`/`report_count` pairs, ordered by count descending, over the last `days` days
- [ ] Includes reports of every status, not just `escalated`
- [ ] Defaults to `days=7`, `limit=5` when query params are omitted
- [ ] Rejects with `403` when `X-User-Role` is not `admin`
- [ ] admin-service gets a new `ReportServiceClient.getTopReported()` call against this endpoint

---

## Phase 18 — Mandatory Profile Setup (Bonus, discovered via T063 flow-completeness check)

REQUIREMENTS.md §1 defines onboarding as four stages: Google sign-in, phone OTP, **profile setup
(name, photo, preferred language, gender)**, then an *optional* identity-verification badge. T063
(Auth Flow) built the first two and explicitly stopped at "JWT stored, user authenticated," on the
assumption a later Phase 11 ticket would build the third. No ticket in the original T062–T072 list
actually does — T070 ("Profile + Settings") only covers *editing* an already-complete profile,
never the first-time onboarding step. Confirmed against the backend's own gate, not just the
Figma spec: `User.IsProfileComplete()` (user-service) requires `Name`, `PhotoUrl`,
`PreferredLanguage`, and `Gender != "Unspecified"` — until all four are set, `IsOnboardingComplete`
never flips true, the `user.verified` Kafka event never fires, and the user never appears in
Discovery (T025's consumer: *"only verified users appear in discovery"*). Without this ticket, a
brand-new user who completes Google sign-in and OTP has no way to ever become discoverable —
today's auth flow lands them on `/` with nothing left to do. Identity Verification (Figma Screen
05) is correctly optional and is NOT part of this phase — tracked separately as a non-blocking
follow-up (see `.claude/notes/follow-ups.md`, "From T063/T109 discussion").

### T109 — Profile Setup (Onboarding)

**Service:** `frontend`
**Language:** TypeScript / CSS
**Depends on:** T063, T018

**Spec:**
`ProfileSetupComponent` — the mandatory, first-time-only screen between OTP verification and the
rest of the app (Figma Screen 04). Google already supplies `name` and often a `photo_url` at
`POST /auth/google` time (see `AuthController.GoogleSignIn`); this screen's job is collecting
whatever Google didn't provide plus the two fields it never provides at all (preferred language,
gender), and persisting all of it before letting the user past this screen.

- On screen load, call `GET /users/me` (user-service, via the gateway) to pre-fill whatever is
  already known (`name`, `photo_url` if Google provided one, `preferred_language`'s default `"en"`).
- Name field (editable, pre-filled from Google).
- Photo: if `photo_url` is already set, show it (authenticated fetch — see REQUIREMENTS.md §2,
  plain `<img src>` 401s); if null, require an upload before the user can continue (same
  `NO_BASE_PHOTO` precondition T019's identity verification will later depend on — this is the
  one and only place that base photo ever gets set for a Google account with no photo).
- Preferred language selector.
- Gender selector — three options (`female | male | unspecified`), with a persistent, visible
  warning that this is locked after the user's first Discovery scan (T064's own acceptance
  criteria enforce the lock server-side; this screen only needs to warn, not enforce, since the
  lock cannot trigger before a scan has ever happened).
- "Continue" button: calls `PATCH /users/me` with `{name, preferred_language, gender}` (all
  three, even if only some changed — simpler than tracking per-field dirty state for a one-time
  screen) and, if a new photo was selected, `POST /users/me/photo` (multipart). Both responses can
  carry a fresh `access_token` (present only when `onboarding_complete` flips as a result — see
  `UpdateProfileResponse`/`PhotoUploadResponse`'s `[JsonIgnore(WhenWritingNull)]` contract) — when
  present, `AuthService.storeToken()` must be called with it, the same reissue-on-claim-change
  pattern T018 established server-side.
- On success, navigate to `/` (same as T063's OTP-verified landing — Radar/T064 is not built yet
  at the time this ticket ships, so this screen's "done" state still has nowhere protected to go;
  do not invent a different destination).
- `AuthGuard` must be applied to this route (`canActivate: [AuthGuard]`) — this is the first
  genuinely protected screen in the app; Login/OTP are deliberately public. Establishes the
  pattern T064 (and every later protected route) must follow — see
  `.claude/notes/follow-ups.md`'s "AuthGuard is never wired to any route" finding from T063's
  review, which this ticket resolves.
- Per the `figma-compliance` skill: this screen is one of the `--gradient-auth-bg` family (Figma
  line "these screens render as a centered card ... on `--gradient-auth-bg`": Login, OTP, Profile
  Setup) — reuse `src/frontend/src/app/auth/auth-shared.css` rather than re-declaring the
  gradient/bokeh/card chrome. Whether this screen's module lives under the existing `AuthModule`
  or a new `ProfileSetupModule` is an implementation decision for whoever picks up this ticket,
  not dictated here — either is consistent with the project's lazy-loaded feature-module rule, as
  long as it isn't declared in `AuthModule`'s existing `AuthRoutingModule` as a public route (it
  must sit behind `AuthGuard`, which `/auth/login` and `/auth/otp` must NOT).

**Acceptance criteria:**
- [ ] Screen pre-fills name/photo from `GET /users/me` where Google already supplied them
- [ ] Gender selector shows the "locked after first scan" warning
- [ ] A Google account with no photo cannot continue without uploading one (`NO_BASE_PHOTO`
      precondition respected client-side, not just server-side)
- [ ] "Continue" calls `PATCH /users/me` (and `POST /users/me/photo` if a new photo was chosen)
      and stores a refreshed `access_token` when the response includes one
- [ ] Route is guarded by `AuthGuard` — an unauthenticated visit redirects to `/auth/login`
- [ ] Reuses `auth-shared.css`'s gradient/bokeh/card chrome rather than re-declaring it
- [ ] On success, navigates to `/` (no protected home screen exists yet to send the user to instead)

---

## Phase 19 — Optional Identity Verification (Bonus, discovered via T063/T109 discussion)

Unlike Phase 18's mandatory Profile Setup, Identity Verification (Figma Screen 05) is explicitly
optional per REQUIREMENTS.md §1 ("Identity verification badge: optional step after profile
setup") and does NOT gate Discovery visibility — `User.IdentityBadge` is a condition tracked
entirely separately from `IsOnboardingComplete` (user-service), by design, so a fully onboarded,
fully discoverable user may never attempt it. Confirmed non-blocking: `T025`'s Kafka consumer
gates Discovery on `user.verified` (phone + profile complete, Phase 18), never on
`identity_badge`. Because nothing downstream depends on this ticket, it is sequenced LAST —
after every other Phase 11/18 Angular ticket — rather than inserted early the way Phase 18 was.
The backend has existed since T019 (Phase 3) with nothing in the frontend ever calling it.

### T110 — Identity Verification (Selfie/Liveness Badge)

**Service:** `frontend`
**Language:** TypeScript / CSS
**Depends on:** T070, T019

**Spec:**
`IdentityVerificationComponent` — Figma Screen 05, reached from `ProfileComponent`/
`SettingsComponent` (T070) via a "Verify your identity" entry point (not from the mandatory
onboarding flow — this is a user-initiated action taken any time after onboarding, possibly
never). Calls `POST /users/me/verify-identity` (multipart form, field name `selfie`) via
`user-service.IdentityVerificationController`.

- Entry point: a button/row in `ProfileComponent` or `SettingsComponent`, visible only when
  `identity_badge` is currently `false` on the user's own profile (`GET /users/me`) — already
  verified users see their badge instead, not a re-verify action.
- Camera/selfie capture UI, then submit. This is synchronous, not a polling/async flow: the
  real `VerifyIdentityAsync` call runs the face-match inline and the HTTP response IS the
  final result — do not build a "pending, check back later" polling loop; none of the backend
  supports one (there is no separate status endpoint actually implemented — `identity_badge` on
  `GET /users/me`/`PATCH /users/me` responses is the only enduring signal, see IMPLEMENTATION
  NOTE below).
- Success (`200`): update local profile state's `identity_badge` to `true` from the returned
  profile, show the "Verified" badge, navigate back to Profile.
- `422 NO_BASE_PHOTO`: user has no `photo_url` set at all — redirect to `ProfileComponent`'s
  photo upload (T070) instead of showing a generic error; this should be rare in practice once
  Phase 18 ships, since Profile Setup already requires a photo before onboarding completes, but
  must still be handled (an account onboarded before this ticket shipped, or one whose photo
  was somehow cleared, can still hit it).
- `422 IDENTITY_MISMATCH`: show the error message from the response envelope and let the user
  retry with a new selfie — do not lock them out or count attempts client-side; the backend
  itself has no attempt-lockout for this endpoint (unlike OTP's 5-attempt lockout), so don't
  invent one.
- Per the `figma-compliance` skill: Screen 05 is NOT part of the `--gradient-auth-bg` family
  (Login/OTP/Profile Setup) — it is reached post-onboarding from Profile/Settings, so follow
  whatever shared chrome T070's screens establish instead of importing `auth-shared.css`.

**IMPLEMENTATION NOTE (contract drift, confirmed before writing this spec):**
`contracts/openapi/user-service.yaml` documents a separate `GET /identity/status` returning an
`IdentityStatusResponse` enum (`not_started | pending | verified | rejected`) — but
`IdentityVerificationController.cs` (T019, shipped) has no such action; it only has
`POST /users/me/verify-identity`, which responds synchronously with the full profile on success.
Build against the controller that actually exists, not the openapi doc — do not implement a
polling loop or a separate status call that has nothing to hit. If this drift needs fixing in
the contract docs, that is a documentation cleanup for whoever picks up this ticket, not a
reason to build a backend call that doesn't exist.

**Acceptance criteria:**
- [ ] Entry point only appears when `identity_badge` is `false`
- [ ] Successful verification updates the badge state from the response and navigates back,
      with no polling/pending UI state
- [ ] `NO_BASE_PHOTO` routes the user to upload a photo instead of showing a dead-end error
- [ ] `IDENTITY_MISMATCH` allows an immediate retry with a new selfie, no client-side attempt cap
- [ ] Does not block or redirect away from Discovery/Radar at any point — this screen is reachable
      only from Profile/Settings, never inserted into the onboarding or Discovery flow

---

## Phase 20 — Oracle Cloud Deployment (Bonus, beyond the original 96 tasks)

Goal: take Karwan from "runs on the Tech Lead's laptop" to "reachable on a public HTTPS URL, updated
automatically on every push to `main`," using only free tiers. Decisions already made (do not
re-litigate in tickets): hosting on OCI Always Free, on the x86 `VM.Standard.E2.1.Micro` shape
(1 GB) as decided in Plan B below (the original Ampere A1 / ARM64 target is a later upgrade, not the
starting point); SQL Server stays SQL Server — it needs roughly 2 GB of RAM at minimum (more than the
1 GB host has) and has no ARM64 image for a later ARM host, so the four SQL-backed databases run on
the Azure SQL Database free offer instead of in a container on the VM; public name
`karwan.duckdns.org` (DuckDNS, no domain purchase);
Caddy is the only public door (automatic Let's Encrypt TLS); CI/CD is GitHub Actions on GitHub-hosted
runners with images in GHCR; CD reaches the VM over a Tailscale tunnel so SSH is never exposed to the
internet. Free-tier figures (OCI, Azure, Tailscale, GitHub) are from memory — every ticket that
depends on one must re-verify it against the vendor's current page at execution time.

**Plan B — Micro host (decided 2026-12-03).** Plain English: the plan was to rent the big free ARM
server (up to 2 OCPU / 12 GB on the Always Free allowance), but Oracle's free ARM pool in the home
region (ap-hyderabad-1) was full: about 590 launch attempts over about 40 hours all failed with "Out of
host capacity", and Pay-As-You-Go (which raises placement priority) and an Azure VM were both declined.
So the pipeline is built on the small free x86 machine that is always available (`Karwan-micro`,
`VM.Standard.E2.1.Micro`, 1/8 OCPU burstable, 1 GB, Ubuntu 24.04 x86_64, 50 GB boot volume, reserved IP
129.225.94.34), and moving to a bigger host later must be a *configuration change, not a rewrite*. The
contract every ticket in this phase follows (details in `.claude/notes/phase20-micro-plan-b.md`):
- **Architecture is a variable.** Images build for `linux/amd64` by default; the Dockerfile shape stays
  multi-arch-capable (build stage on `$BUILDPLATFORM`, runtime stage on `$TARGETPLATFORM`). The CI
  variable `PLATFORMS` defaults to `linux/amd64`; adding `linux/arm64` later is opt-in (and only then
  needs QEMU). The EF migration bundle's runtime identifier is a variable too (`linux-x64` now).
- **What runs is a variable.** Compose profiles select it: always-on (no profile, the "slice"): `caddy`,
  `web`, `api-gateway`, `user-service`; profile `full`: discovery, connection, chat, rating,
  notification, report, admin, `kafka`, `kafka-init`, `mongodb`, `redis`; profile `jobs`:
  `user-service-migrate`. `COMPOSE_PROFILES` comes from the deploy `.env` (empty on the Micro, `full` on a
  bigger host). One compose file serves both sizes; non-slice services keep their exact service names.
- **The deploy target is a variable.** `DEPLOY_HOST` and `DEPLOY_USER` are CI environment
  secrets/variables, never hardcoded in workflows or scripts. Moving hosts = change those, move the
  reserved IP, run the same pipeline.
- **Memory is budgeted for 1 GB.** 2 GB swap file on the host, `mem_limit` on every container (starting
  values caddy 48m, web 32m, api-gateway 160m, user-service 224m; tune with `docker stats`), nothing is
  ever built on the VM (CI builds, the VM only pulls from GHCR), and Kafka/MongoDB/Redis never run on it.
- **Kafka is absent on the Micro**, so user-service must tolerate a missing broker. It has no outbox: it
  calls the Kafka producer directly (fire-and-forget), so `user.verified` events are dropped and logged
  on the slice (a known gap until an outbox exists); requests must keep working. Verified in code, not
  assumed (T116).
- **CI builds all nine services (it proves the pipeline); CD deploys only what `COMPOSE_PROFILES`
  selects**, and health gating/rollback cover only started services. T124 verifies the slice end to end;
  Kafka-dependent flows (chat, notifications, discovery, ratings) are out of scope until `full` runs.

Two kinds of ticket live here. **[MANUAL]** tickets are console/CLI steps the Tech Lead runs by hand
(creating an account, clicking through a cloud console); their deliverable is a verified outcome, not
code, so `/start-task` is skipped. **[CODE]** tickets go through the normal `/start-task` →
`/review-task` flow. Repo facts these specs rely on (verified 2026-11-14): the gateway's routes are
service-prefixed with no `/api` prefix (`/user/**`, `/discovery/**`, `/connection/**`, `/chat/**`,
`/rating/**`, `/notification/**`, `/report/**`, `/admin/**`); SignalR hubs are reached through the
gateway at `/chat/hubs/chat` and `/notification/hubs/notifications`; SQL-backed services are
user-service (.NET, EF Core, no auto-migrate at startup), and discovery, connection and rating
(Java, Flyway on startup); chat, report and admin use MongoDB; there is no frontend container or
Dockerfile yet; `src/infra/docker-compose.yml` is dev-only (`:dev` images, every port published,
`Development` environment, dev default secrets, Bitnami Kafka).

### T111 — [MANUAL] OCI Account, Network & Host VM

**Service:** `infra`
**Language:** N/A
**Depends on:** none

**Spec:**
Create the cloud machine and the network around it.
- Create or verify the Oracle Cloud account. Pick the home region deliberately (it cannot be changed
  later; choose the one nearest your users). Decide whether to upgrade to Pay-As-You-Go: it stays free
  within Always Free limits and avoids both idle-instance reclaim and "out of capacity" failures —
  record the decision. Outcome (Plan B): home region `ap-hyderabad-1`; PAYG declined to keep cost
  capped at zero, which is why the ARM VM could not be placed.
- Create compartment `karwan` and a VCN with internet connectivity (VCN wizard) and one public subnet.
- Security list ingress: TCP 80 and 443 from `0.0.0.0/0`; TCP 22 only from your current public IP
  (temporary — removed in T114). Nothing else.
- Reserve a public IP (Networking → Reserved public IPs).
- Create the host instance `Karwan-micro`: shape `VM.Standard.E2.1.Micro` (AMD, 1/8 OCPU burstable,
  1 GB, Always Free), image Canonical Ubuntu 24.04 (x86_64 build), boot volume 50 GB (the minimum is
  about 47 GB; this keeps room in the 200 GB Always Free block allowance for a later 100 GB ARM boot
  volume), your SSH public key, public subnet, ephemeral public IP at creation (swapped next).
- Attach the reserved IP to the instance's VNIC (replace the ephemeral IP: remove the public IP from the
  primary private IP first, then assign the reserved one — a private IP can hold only one public IP).
- Create `docs/deploy/RUNBOOK.md` with a "Values" table (region, instance OCID, reserved public IP,
  VM username, PAYG decision). No secrets.
- Optional upgrade path (not required for this phase): an Always Free ARM VM `karwan-vm`
  (`VM.Standard.A1.Flex`, up to 2 OCPU / 12 GB — verify the current allowance, ticket text once said
  4 OCPU / 24 GB and Oracle's docs now say 2 / 12) created with `scripts/deploy/retry-launch.sh`
  (distinct name so its existence guard does not mistake the Micro for it). If it ever lands: move the
  reserved IP, change `DEPLOY_HOST`, set `PLATFORMS`/`COMPOSE_PROFILES` — no pipeline rewrite.

**Acceptance criteria:**
- [ ] Instance `Karwan-micro` is Running on shape `VM.Standard.E2.1.Micro`
- [ ] `ssh ubuntu@<reserved-ip>` works from the Tech Lead's machine and `uname -m` prints `x86_64`
- [ ] The public IP shown on the VNIC is the *reserved* one, not ephemeral
- [ ] Security list allows 80/443 from anywhere and 22 only from the Tech Lead's IP
- [ ] `docs/deploy/RUNBOOK.md` records region, OCID, reserved IP, the PAYG decision and the Plan B host choice

---

### T112 — [MANUAL] VM Bootstrap: Docker, Deploy User, Host Firewall

**Service:** `infra`
**Language:** N/A
**Depends on:** T111

**Spec:**
Turn the blank Ubuntu machine into a Docker host.
- `apt update && apt upgrade`; set timezone UTC; enable `unattended-upgrades`.
- Create user `deploy` (no password, key login, member of group `docker`) and directory
  `/opt/karwan` owned by `deploy`. The `docker` group is root-equivalent — note it as an accepted,
  documented risk.
- Install Docker Engine + the compose plugin from Docker's official apt repository for the host's
  architecture (amd64 on the Micro; derive it from `dpkg --print-architecture` rather than typing it,
  so the same steps work unchanged on a later ARM host). Never `docker build` on this host (1/8 OCPU):
  CI builds images, the VM only pulls them.
- `/etc/docker/daemon.json`: `json-file` log driver with `max-size` 10m and `max-file` 3, so
  container logs cannot fill the disk.
- Host firewall: Oracle's Ubuntu images ship iptables rules that reject everything except SSH
  *even when the OCI security list allows it*. Insert ACCEPT rules for TCP 80 and 443 above the
  REJECT rule and persist them (`netfilter-persistent save`).
- Create a 2 GB swap file (`fallocate`, `chmod 600`, `mkswap`, `swapon`, an `/etc/fstab` entry) and set
  `vm.swappiness=10`. On a 1 GB host swap is part of the memory budget, not just a safety net: it absorbs
  the transient spike of the migration job (T116/T123) and keeps the kernel's out-of-memory killer from
  picking a container at random; the low swappiness means it is used only under real pressure.
- Disable SSH password authentication.

**Acceptance criteria:**
- [ ] `docker run --rm hello-world` succeeds as `deploy` without sudo (its output names the `amd64` image)
- [ ] `docker compose version` prints v2.x
- [ ] `swapon --show` lists a 2 GB swap file that survives a reboot, `sysctl vm.swappiness` prints 10, and `free -h` shows about 1 GB RAM plus the swap
- [ ] `docker info` shows the json-file log driver with rotation options
- [ ] `sudo iptables -S` shows ACCEPT for 80 and 443 and the rules survive a reboot
- [ ] `/opt/karwan` exists, owned by `deploy`
- [ ] Password SSH login is rejected

---

### T113 — [MANUAL] DuckDNS Name

**Service:** `infra`
**Language:** N/A
**Depends on:** T111

**Spec:**
Give the reserved IP a human name.
- Sign in at duckdns.org (GitHub or Google account); create subdomain `karwan` (if taken, record
  the fallback name chosen — every later ticket reads it from `SITE_ADDRESS`, never hardcodes it).
- Set the subdomain's IP to the reserved IP from T111. Store the DuckDNS token in a password
  manager only (never in the repo); it is needed only if the IP ever changes.
- Verify resolution from outside the corporate network (`nslookup karwan.duckdns.org 1.1.1.1` and
  `8.8.8.8`). If the corporate network blocks dynamic-DNS domains, do the one-time setup from a
  personal network; fallback name `<ip-with-dashes>.sslip.io` is documented in the runbook.
- End-to-end reachability test: on the VM run a throwaway web server on port 80, open
  `http://karwan.duckdns.org` from a phone on mobile data, then stop the server. This proves the
  name, the OCI security list and the host iptables rules all line up before Caddy exists.

**Acceptance criteria:**
- [ ] `nslookup karwan.duckdns.org` returns the reserved IP from two public resolvers
- [ ] The throwaway page loads over mobile data via the DuckDNS name
- [ ] Throwaway server stopped; nothing listens on port 80
- [ ] Final `SITE_ADDRESS` value recorded in `docs/deploy/RUNBOOK.md`; token not stored in the repo

---

### T114 — [MANUAL] Tailscale Private Admin Path (Close Public SSH)

**Service:** `infra`
**Language:** N/A
**Depends on:** T112

**Spec:**
Replace "SSH open to the internet" with "SSH only inside a private network."
- Create a tailnet (sign in with GitHub). Install Tailscale on the Tech Lead's laptop and on the VM.
- Edit the tailnet policy file (ACL) *before* tagging the VM: `tagOwners` for `tag:prod` and
  `tag:ci` (owner: the Tech Lead's account); an `acls` rule allowing `tag:ci` → `tag:prod:22`; an
  `ssh` rule allowing `tag:ci` and the Tech Lead's own devices to SSH to `tag:prod` as user `deploy`
  (Tailscale SSH, so no SSH keys live in GitHub). Enable MagicDNS.
- On the VM: `sudo tailscale up --ssh --advertise-tags=tag:prod`; disable key expiry for the VM.
- Create an OAuth client with the `auth_keys` write scope restricted to `tag:ci`; save its client ID
  and secret in the password manager for T121.
- Verify `ssh deploy@<vm-magicdns-name>` works from the laptop over the tailnet.
- Only then remove the TCP 22 ingress rule from the OCI security list. Document the break-glass path
  (OCI console → instance → console connection) in case Tailscale breaks.

**Acceptance criteria:**
- [ ] `ssh deploy@<magicdns-name>` works from the laptop with no public port 22
- [ ] `ssh deploy@<reserved-ip>` from outside the tailnet times out
- [ ] ACL file in the runbook (copy committed to `docs/deploy/tailscale-acl.hujson`) grants `tag:ci` only SSH to `tag:prod`
- [ ] OAuth client exists, scoped to `tag:ci`; credentials stored only in the password manager
- [ ] VM key expiry disabled; break-glass path written in the runbook

---

### T115 — [MANUAL] Azure SQL Free Databases

**Service:** `infra`
**Language:** N/A
**Depends on:** T111

**Spec:**
Provide SQL Server databases without running SQL Server on the VM (SQL Server needs roughly 2 GB of RAM
at minimum, more than the 1 GB host has, and has no ARM64 image for a later ARM host). The slice
(T119) exercises only `UserServiceDb`; the other three are still created now so the `full` profile has
them when a bigger host exists. The firewall rule below is on the reserved IP, not on the VM, so moving
to a bigger host later keeps it working.
- Create an Azure account and resource group `karwan-rg`. Create one logical SQL server in the Azure
  region closest to the OCI region (cross-cloud latency is paid on every query), with SQL
  authentication and a strong admin password.
- Create four databases from the portal using **Apply free offer**: `UserServiceDb`,
  `DiscoveryServiceDb`, `ConnectionServiceDb`, `RatingServiceDb`. Set the free-limit behaviour to
  *auto-pause until next month* (zero-cost, never auto-bills). Re-verify the offer's current limits
  (databases per subscription, monthly vCore-seconds, storage) and record them.
- Set each database's auto-pause delay to the shortest value the portal allows and record it in the
  runbook. The delay is how long a database stays awake (and keeps spending the free allowance) after
  its last query; the default may be as long as an hour. T116's idle-aware design budgets awake time
  against this number.
- Networking: public endpoint on; one firewall rule allowing only the OCI reserved IP; "Allow Azure
  services" off.
- Confirm from the VM that port 1433 of `<server>.database.windows.net` is reachable (`nc -vz`) and,
  if a `sqlcmd` build for the host's architecture is available, that a login works.
- Record connection-string *templates* (with `Encrypt=True;TrustServerCertificate=False;Connection
  Timeout=60`) in the runbook; passwords live only in the password manager / GitHub secret (T121).
- Record the cold-start fact: a paused free database needs roughly 30–60 s to resume on first
  connect — T116 makes the services tolerate it.

**Acceptance criteria:**
- [ ] Four free-offer databases exist with the exact names above and the auto-pause behaviour set
- [ ] Each database's auto-pause delay is set to the portal's minimum and the value is recorded in the runbook
- [ ] Firewall allows only the reserved OCI IP
- [ ] `nc -vz <server>.database.windows.net 1433` succeeds from the VM, and a login attempt from an unlisted network is refused by the firewall
- [ ] Runbook records the verified free-offer limits and the connection-string templates (no passwords)

---

### T116 — [CODE] Cloud Database Resilience & Migration Job

**Service:** `user-service, discovery-service, connection-service, rating-service, infra`
**Language:** .NET, Java, YAML
**Depends on:** T115

**Spec:**
Make the SQL-backed services survive a database that sleeps, let it actually sleep, and decide how
schemas get created.
- user-service (and any other .NET service with a SQL `DbContext`): enable EF Core
  `EnableRetryOnFailure` (max 5 retries, max delay 30 s) and a configurable command timeout of at
  least 60 s, driven by configuration/env, so a paused database resuming does not crash startup or
  fail the first requests.
- discovery, connection, rating (Spring Boot + Hikari + Flyway): in the `docker` profile (or a new
  `cloud` profile) set a Hikari connection timeout and initialization-fail-timeout that tolerate a
  60 s resume, and a small `maximum-pool-size` (the free tier has a low concurrent-worker cap).
  Also `minimum-idle: 0`, no keepalive, and a `max-lifetime` below Azure's idle-connection cut
  (about 25 minutes — verify), so the pool never opens connections on a timer.
- Idle-aware background work (Option A, decided 2026-11-14). Plain English: a serverless free
  database is like a shop that switches its lights off when it is empty, but charges for every
  minute the lights are on, and only switches them off after a long quiet spell (the auto-pause
  delay). A timer that knocks on the door every second keeps the lights on all month and spends the
  free allowance in days. So nobody knocks on a timer: real work arrives through a delivery hatch (a
  nudge right after a commit) and routine housekeeping is swept once a night. Technically:
  - connection-service and rating-service outbox relays (the only SQL outbox relays; each service
    writes outbox rows only through its `OutboxServiceImpl`) become push-first: the `IOutboxService`
    implementation publishes a small in-process Spring event after saving the row, and a
    `@TransactionalEventListener(phase = AFTER_COMMIT)` in the relay drains pending rows
    immediately, in its own transaction (`REQUIRES_NEW`), off the request thread (a single-thread
    executor that coalesces bursts). Events still reach Kafka within about a second, because the
    business commit has already woken the database.
  - The existing `@Scheduled(fixedDelay = 500)` stays only as a safety net (it covers a crash between
    commit and nudge), plus one drain at application start. Its interval becomes
    `fixedDelayString=${outbox.relay.safety-poll-ms}` (env `OUTBOX_RELAY_SAFETY_POLL_MS`); the
    local/dev default stays 500 so the dev stack behaves exactly as today; the cloud value is
    86400000 (24 h).
  - `ConnectionExpiryScheduler` (polls SQL every 60 s today) becomes configurable by env: local
    default unchanged at 60 s; in the cloud it runs once a day in the same maintenance window as the
    existing 03:00 pruners. Every read path that could show a connection request past its deadline
    must treat it as expired lazily (verify; add the smallest deadline check to the read query where
    missing) so a late sweep is invisible to users.
  - discovery-service's `BleTokenCleanupTask` (every 90 s, deletes expired BLE seeds from SQL; env
    `BLE_CLEANUP_INTERVAL_MS`) is a further SQL timer: its cloud value is 86400000 (24 h), and BLE
    seed lookups must ignore expired seeds on read (verify) so a late purge is invisible.
  - One wake per day per database: the pruners (cron `0 0 3 * * *`) stay, and every cloud-side daily
    job (safety drain, expiry sweep, BLE purge) runs in that same window. No timer or health check
    may touch SQL outside it.
  - Container health checks must not touch the database: Java services enable Spring's probe groups
    (`management.endpoint.health.probes.enabled=true`) and the production compose healthcheck calls
    `/actuator/health/liveness` (T119); plain `/actuator/health` stays unchanged. The .NET `/health`
    endpoints return Ok without database access, so nothing changes there.
  - Budget (from memory — verify at execution): the free offer's ~100,000 vCore-seconds a month at a
    0.5 vCore minimum is ~55 hours of awake time, and a database stays awake for the whole
    auto-pause delay after each query, so the budget is roughly 1–2 wakes a day at a 60-minute delay
    or ~7 a day at 15 minutes (T115 records the delay actually set). Background work uses at most one
    wake a day; user traffic gets the rest.
- user-service has EF migrations but nothing applies them at startup. Produce a one-shot
  *migration job*: an EF migrations bundle built self-contained for a runtime identifier given by a
  build argument `RID` (default `linux-x64` for the Micro host; `linux-arm64` for a later ARM host, always
  matching the image platform chosen by `PLATFORMS`), packaged in a
  tiny image `karwan-user-service-migrate`, run by the deploy script (T123) *from the VM* (the only
  allowlisted IP) before the new version starts. It is the largest transient memory user on the 1 GB
  host (about 256 MB), so it gets its own `mem_limit` (T119) and relies on swap. Java services keep running Flyway at startup
  (existing behaviour). Record in the ticket that running DDL under the app's own login is a
  consciously deferred risk (see the PROGRESS.md backlog item on prod migration strategy).
- No broker on the Micro (Plan B). Plain English: user-service publishes `user.verified` directly, with
  no outbox table (that is a later phase's job). `Produce()` only queues the message locally and
  returns, so a missing broker should only mean the event is later logged as failed and lost; it must
  never crash the service, hang a request thread or fail the health check. user-service must therefore
  start, pass its health check and serve requests with no Kafka broker reachable. Verify this against
  `KafkaUserVerifiedEventPublisher` and the producer configuration in `Program.cs`; do not assume
  (check the producer's queue and message-timeout settings so a long outage cannot exhaust memory on the
  1 GB host). If it currently crashes or blocks, fix it here and record the fix.
- Everything is environment-driven; no connection string, timeout or runtime identifier is hardcoded.

**Acceptance criteria:**
- [ ] With the database paused, starting each SQL-backed service eventually succeeds (retry/timeout visible in logs) instead of exiting
- [ ] With no Kafka broker reachable, user-service starts, passes `/health`, completes a request that publishes `user.verified` (the request succeeds, the failed publish is logged once the delivery times out), and its memory stays bounded during a long broker outage
- [ ] The migration image's `RID` is a build argument defaulting to `linux-x64` (and builds with `linux-arm64` too)
- [ ] The migration job image applies all user-service migrations against an empty database and is idempotent on re-run
- [ ] With the safety poll set to 24 h, an event written by connection-service or rating-service reaches Kafka within a few seconds
- [ ] Killing a service between commit and nudge loses no event: the next start-up drain (or safety poll) delivers it
- [ ] With default values the local dev stack behaves unchanged (relay still ticks at 500 ms, expiry at 60 s, BLE cleanup at 90 s)
- [ ] A connection request past its deadline is shown as expired on read even before the nightly sweep has run, and an expired BLE seed is ignored on lookup before the nightly purge
- [ ] No database query is issued by any timer or health check outside the 03:00 window (verified from service logs and/or a database-side query count)
- [ ] After traffic stops, each Azure database reaches Paused within the auto-pause delay plus a margin and stays paused until the next window or user traffic, observed over 24 h in the Azure portal, with the "free amount remaining" figure recorded before and after
- [ ] No hardcoded connection strings, timeouts or secrets were added
- [ ] Existing local `docker-compose.yml` workflow still works unchanged

---

### T117 — [CODE] Frontend Container (nginx) & Cloud Build Configuration

**Service:** `frontend`
**Language:** Angular, Dockerfile, nginx
**Depends on:** none

**Spec:**
Package the Angular PWA as an image the VM can run.
- Add an `angular.json` build configuration `cloud`: production optimization, output hashing, the
  service worker (`ngsw-config.json`), and `process.env.API_BASE_URL` defined as the relative path
  `"/api"` (same origin as the page, so no CORS and no hardcoded host). Other defines (map, Google
  client ID, chat lifetime) match the existing `production` configuration. Do not modify the
  existing `production`, `tunnel` or `tunnel-prod` configurations.
- `src/frontend/Dockerfile`, multi-stage: build stage `FROM --platform=$BUILDPLATFORM node:<version
  Angular requires>-alpine` running `npm ci` and `ng build --configuration cloud`; runtime stage
  `nginx:alpine` serving `dist/.../browser`.
- `src/frontend/nginx.conf`: SPA fallback (`try_files $uri $uri/ /index.html`); `Cache-Control:
  no-cache` for `index.html`, `ngsw.json`, `ngsw-worker.js`, `safety-worker.js`; long immutable
  cache for hashed assets; gzip; a `/healthz` endpoint returning 200; listens on port 80 (internal
  network only).
- `src/frontend/.dockerignore` (node_modules, dist, .angular).
- Build-time injection stays the mechanism (esbuild `define`); nothing is read at runtime.

**Acceptance criteria:**
- [ ] `docker build` of the frontend image succeeds
- [ ] A deep link such as `/profile` returns `index.html` with HTTP 200
- [ ] `ngsw.json` and `index.html` are served with `no-cache`; hashed JS/CSS with long-lived cache headers
- [ ] The built JavaScript contains the string `/api` as the API base and contains no `localhost:8080`
- [ ] `/healthz` returns 200
- [ ] `ng build` for `production`, `development` and `tunnel-prod` configurations is unchanged

---

### T118 — [CODE] Multi-Arch-Ready Dockerfiles

**Service:** `all backend services`
**Language:** Dockerfile
**Depends on:** none

**Spec:**
Make every backend image buildable for the platform chosen by one variable — `linux/amd64` by default
(the Micro host) and `linux/arm64` later (a bigger ARM host) — quickly on an x86 CI runner.
- In each of the nine backend Dockerfiles, pin the *build* stage to the runner's own architecture
  (`FROM --platform=$BUILDPLATFORM ... AS build`) so `dotnet publish` and `mvn package` run natively;
  only the final runtime stage is built for the requested `--platform` (`linux/amd64` by default, so on
  an x86 runner nothing is emulated at all; `linux/arm64` works the same way, with QEMU only for that
  opt-in case). This is safe because a framework-dependent .NET publish and a Spring Boot jar are
  architecture-independent — verify no RID-specific native assets are copied.
- Confirm the runtime base images are multi-arch (`mcr.microsoft.com/dotnet/aspnet:9.0`,
  `eclipse-temurin:21-jre-alpine`) and that `curl` (used by the compose healthchecks) is present in
  each runtime stage.
- Add `.dockerignore` coverage. The five Java services build with context `src/services`, where a per-service
  `.dockerignore` is ignored (Docker reads `.dockerignore` only from the build-context root), so add a single
  `src/services/.dockerignore` (`bin/`, `obj/`, `target/`, `.git`, `node_modules`). The .NET services build with
  their own folder as context, so each keeps (or gains) a per-service `.dockerignore` (`bin/`, `obj/`, `.git`).
- Without the `$BUILDPLATFORM` pin, a cross-platform build runs its build stage under CPU emulation and
  takes many times longer. It does not matter for the default amd64 build on an x86 runner, but it is
  what keeps the later move to ARM cheap — record measured local build times for amd64 and, once, for
  arm64 (with and without the pin).

**Acceptance criteria:**
- [ ] `docker buildx build --platform linux/amd64 --load` succeeds for all nine backend services and `docker image inspect --format '{{.Architecture}}'` prints `amd64` for each
- [ ] `docker buildx build --platform linux/arm64 --load` succeeds for at least one .NET and one Java service and prints `arm64` (the upgrade path stays open)
- [ ] The build stage of each Dockerfile uses `--platform=$BUILDPLATFORM`
- [ ] `curl` is present in every runtime image (healthchecks keep working)
- [ ] `src/services/.dockerignore` exists and excludes `bin/`, `obj/`, `target/`, `.git` and `node_modules`; each .NET service has its own `.dockerignore`
- [ ] Existing `docker compose build` on the Tech Lead's x86 machine still works

---

### T119 — [CODE] Production Compose Stack

**Service:** `infra`
**Language:** YAML
**Depends on:** T116, T117, T118

**Spec:**
A production topology file, standalone — not an override of the dev file — at
`src/infra/prod/docker-compose.prod.yml`, plus `src/infra/prod/.env.prod.example`.
- Services: `web`, `api-gateway`, user, discovery, connection, chat, rating, notification, report,
  admin, `kafka`, `kafka-init` (one-shot topic job, adapted from `kafka-init.sh`), `mongodb`,
  `redis`. Excluded on purpose: `sqlserver`, `sqlserver-init` (Azure SQL replaces them), `kafka-ui`.
- Profiles — one file, two sizes (Plan B). Plain English: the compose file describes the whole shop, and a
  profile says which counters open today. Always-on (no `profiles:` key, the "slice" that fits 1 GB):
  `web`, `api-gateway`, `user-service` (plus `caddy`, T120). Compose profile `full`: discovery,
  connection, chat, rating, notification, report, admin, `kafka`, `kafka-init`, `mongodb`, `redis`.
  Profile `jobs`: `user-service-migrate`. `COMPOSE_PROFILES` is read from `.env` (empty on the Micro,
  `full` on a bigger host), so moving to a bigger machine is a one-line config change. Consequences to
  honour: the slice services must not `depends_on` anything in `full` (in particular `user-service` has no
  `depends_on: kafka`; it keeps its `KAFKA_BOOTSTRAP` pointing at `kafka:9092`, which simply does not
  resolve while `full` is off — T116 makes that harmless); `api-gateway` depends only on `user-service`
  (the JWKS endpoint), and gateway `/health` must not probe downstream destinations (verify; YARP
  answers 502 for routes whose service is not running, which is expected on the slice). Every non-slice
  service keeps its exact service name (the gateway config hardcodes them).
- `user-service-migrate`: a one-shot job service, image
  `ghcr.io/${GHCR_OWNER}/karwan-user-service-migrate:${IMAGE_TAG}` (built in T116), compose profile `jobs`.
  A plain `docker compose up` never starts it; `deploy.sh` (T123) runs it with
  `docker compose --profile jobs run --rm user-service-migrate`.
- Images: `ghcr.io/${GHCR_OWNER}/karwan-<service>:${IMAGE_TAG:?}`; no `build:` blocks; the tag is an
  immutable git SHA.
- Networks: `edge` (for the proxy, `web`, `api-gateway`) and `backend` (everything else, plus
  `api-gateway`). No service has `ports:` (the proxy is added in T120). Datastores are reachable
  only on `backend`.
- Kafka: replace `bitnami/kafka:latest` (Bitnami's public images moved to a legacy repository) with
  a pinned `apache/kafka` tag verified to be multi-arch (amd64 and arm64), KRaft single node, a single
  *internal* advertised listener (no host listener). Translate the `KAFKA_CFG_*` settings to the
  `KAFKA_*` names that image uses. Kafka runs only under profile `full`.
- Runtime: `restart: unless-stopped`; `mem_limit` on every service, as variables with commented
  defaults: the slice is sized for a 1 GB host (`caddy` 48m, `web` 32m, `api-gateway` 160m,
  `user-service` 224m, sum about 464m beside the 300-400 MB the OS and Docker daemon need, with a 2 GB
  swap file behind it; `user-service-migrate` about 256m, transient, relies on swap) and the `full`
  services carry defaults sized to fit a 12 GB host with headroom (the Always Free ARM allowance);
  .NET services cap their heap with `DOTNET_GCHeapHardLimit` and use workstation GC so the limit is
  not a surprise OOM kill; `JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=75` for the Java (`full`) services;
  `ASPNETCORE_ENVIRONMENT=Production`;
  `SPRING_PROFILES_ACTIVE=docker` (or `cloud` per T116); log rotation inherited from the host
  daemon config; healthchecks and `depends_on: service_healthy` gates carried over from the dev file.
- Java service healthchecks (all Java services, for uniformity) call `/actuator/health/liveness`,
  never `/actuator/health`. Plain English: the plain endpoint asks "is the process alive and can it
  reach its database?" by running a database query on every check (every 30 s), which would keep a
  sleeping serverless Azure SQL database awake around the clock; the liveness group asks only "is the
  process alive?". T116 enables Spring's probe groups. .NET services keep `/health`, the gateway keeps
  `/health`, and `web` keeps its own `/healthz`.
- Configuration: every secret is `${VAR:?message}` with no default — in particular
  `INTERNAL_SERVICE_KEY` (the dev file defaults it to a known string) and `BLE_TOKEN_HMAC_SECRET`.
  Fix the dev-file inconsistency where report/admin default their Kafka bootstrap to the host
  listener: in prod every service uses the internal listener. The FCM service-account JSON is mounted
  from `./secrets/fcm-service-account.json`.
- `JWT__RSAPRIVATEKEYPEM` is REQUIRED with no default (`${...:?message}`). An empty value makes user-service
  generate a throwaway signing key at every start, which would invalidate every issued token on every
  deploy. `JWT_SECRET` is NOT wired into the prod file: the gateway validates tokens against user-service's
  JWKS endpoint and never reads it (it appears only in the dev override file).
- Volumes: `user-photos-data` (always); `kafka-data` and `mongodb-data` (only used under profile `full`).
- Bind mounts: every file or directory the prod compose file bind-mounts (`redis.conf`, `kafka-init.sh`,
  `mongo-init/`, and the `secrets/` directory that holds the FCM service-account file) lives under
  `src/infra/prod/` as an adapted copy of its `src/infra/` counterpart, so the whole directory can be copied
  to the VM as one unit (T123). Nothing is mounted from outside `src/infra/prod/`.
- `.env.prod.example` lists every variable the stack reads, with a comment on each, and no real
  value. MongoDB and Redis stay unauthenticated on the private `backend` network for now — record
  that as an accepted risk and a backlog item, not a silent decision.

**Acceptance criteria:**
- [ ] `docker compose -f docker-compose.prod.yml --env-file .env config` renders with a filled copy of `.env.prod.example` and fails loudly with any secret missing
- [ ] No service in the file publishes a host port
- [ ] No `sqlserver`, `sqlserver-init` or `kafka-ui` service; no `build:` block; no `:latest` or `:dev` tag
- [ ] Kafka image is a pinned `apache/kafka` tag and topics are created by the init job (both only under profile `full`)
- [ ] With `COMPOSE_PROFILES` empty, `docker compose config --services` lists only the slice (`web`, `api-gateway`, `user-service`, plus `caddy` once T120 lands); with `COMPOSE_PROFILES=full` it lists the whole stack
- [ ] Every service has a `mem_limit`, the slice limits sum to 500 MB or less by default, and `user-service` has no `depends_on` on anything in `full`
- [ ] Every variable referenced in the file appears in `.env.prod.example`
- [ ] `user-service-migrate` exists under compose profile `jobs`, is not started by `docker compose up`, and runs via `docker compose --profile jobs run --rm user-service-migrate`
- [ ] `JWT__RSAPRIVATEKEYPEM` has no default (rendering fails when it is missing) and `JWT_SECRET` is not referenced
- [ ] Every bind-mounted path in the file resolves inside `src/infra/prod/`
- [ ] Datastore services are attached only to the `backend` network
- [ ] Every Java service healthcheck calls `/actuator/health/liveness`; none calls `/actuator/health`

---

### T120 — [CODE] Caddy Edge Proxy & Automatic TLS

**Service:** `infra`
**Language:** YAML, Caddyfile
**Depends on:** T119, T113, T126

**Spec:**
The single public door.
- Add a `caddy` service to `docker-compose.prod.yml`: pinned `caddy:2.x`, publishes `80:80` and
  `443:443` — the only published ports in the whole stack — on the `edge` network, volumes
  `caddy_data:/data` (certificates; losing it means re-issuing and risking rate limits) and
  `caddy_config:/config`. It belongs to the always-on slice (no profile) and carries
  `mem_limit: ${CADDY_MEM_LIMIT:-48m}` (the image is multi-arch, so it needs no change on a later ARM host).
- `src/infra/prod/Caddyfile`: global options `email {$ACME_EMAIL}` and
  `acme_ca {$ACME_CA:https://acme-v02.api.letsencrypt.org/directory}` so the first run can use the
  Let's Encrypt *staging* endpoint (no rate limit) by env var. Site block `{$SITE_ADDRESS}`:
  `encode zstd gzip`; `handle_path /api/*` → `reverse_proxy api-gateway:8080` (`handle_path` strips
  the `/api` prefix because the gateway's routes begin at `/user`, `/chat`, … and have no `/api`
  segment; WebSockets for SignalR pass through automatically); every other path →
  `reverse_proxy web:80`; JSON access log to stdout. HTTP→HTTPS redirect is Caddy's default.
- Same-origin means the gateway's `Cors:AllowedOrigins` stays empty — do not add CORS config.
- Do not enable HSTS in this ticket (it is irreversible for the browser's cache if the cert setup is
  wrong); T124 enables it after the first production certificate is confirmed.
- Validate offline with `caddy validate` (containerized) against the Caddyfile.

**Acceptance criteria:**
- [ ] `caddy validate` passes for the Caddyfile with sample env values
- [ ] Compose shows `80` and `443` published by `caddy` only, and `caddy` starts with `COMPOSE_PROFILES` empty (it is part of the slice) with a `mem_limit`
- [ ] `/api/health` is proxied to the gateway's `/health`; `/` goes to `web`; the `/api` prefix is stripped
- [ ] The staging/production CA switch is a single env var with a production default
- [ ] `caddy_data` is a named volume (not a bind to a temp path)
- [ ] Hostname comes only from `{$SITE_ADDRESS}`; no hostname or IP appears in the repo

---

### T121 — [MANUAL] GitHub Repo, Environment, Secrets & GHCR Access

**Service:** `infra`
**Language:** N/A
**Depends on:** T114, T119

**Spec:**
Wire GitHub to everything it will need, without putting a secret in git.
- Decide repo visibility. Public: free Actions minutes and free public GHCR images. Private: monthly
  free minutes and a GHCR storage quota (re-verify both numbers on GitHub's billing page).
- Settings → Actions: default `GITHUB_TOKEN` permission read-only (workflows elevate per job).
  Branch protection on `main` requiring the CI check.
- Create Environment `production` (deployment branch `main`; optionally a required reviewer).
- Environment *secrets*: `TS_OAUTH_CLIENT_ID`, `TS_OAUTH_SECRET` (from T114); `DEPLOY_HOST` (the VM's
  MagicDNS name after T114; the reserved IP before it) and `DEPLOY_USER` (`deploy`) — the deploy target
  lives only here, so moving to a different VM is a change to these two values (replaces the old
  `VM_TAILNET_HOST` name); `PROD_ENV_FILE` (the whole production `.env`, generated from
  `.env.prod.example`: JWT RSA key pair via `openssl`, `BLE_TOKEN_HMAC_SECRET` and
  `INTERNAL_SERVICE_KEY` via `openssl rand -hex 32`, the four Azure SQL connection strings from T115,
  `SITE_ADDRESS`, `ACME_EMAIL`, `ACME_CA` set to the staging URL for the first run);
  `FCM_SERVICE_ACCOUNT_B64` (base64 of the service-account JSON); `GHCR_PULL_TOKEN` (a PAT with
  `read:packages`) only if the packages are private. Environment *variables*: `GHCR_OWNER`
  (lowercase owner name), `PLATFORMS` (`linux/amd64`; add `linux/arm64` only when an ARM host exists)
  and `COMPOSE_PROFILES` (empty on the Micro slice; `full` on a bigger host). `PROD_ENV_FILE` also
  carries the `mem_limit` variables from T119 (1 GB defaults).
- After the first image push (T122) link each GHCR package to the repo and grant the repo write
  access so `GITHUB_TOKEN` can push (Package settings → Manage Actions access).
- Google Cloud Console: add `https://karwan.duckdns.org` to the OAuth client's *Authorized
  JavaScript origins* (the client ID is baked into `angular.json`). Firebase console: add the domain
  under authorized domains if Firebase Auth is used.

**Acceptance criteria:**
- [ ] Environment `production` exists with every secret and the `GHCR_OWNER`, `PLATFORMS` and `COMPOSE_PROFILES` variables listed in the Spec, and the deploy host/user exist only as `DEPLOY_HOST`/`DEPLOY_USER`
- [ ] `PROD_ENV_FILE` contains no placeholder values; secrets were generated, not typed from memory
- [ ] Default workflow token permission is read-only; `main` requires the CI check
- [ ] The Google OAuth client lists the production origin
- [ ] No secret value appears anywhere in the repo or its history

---

### T122 — [CODE] CI Workflow (Test, Build, Push to GHCR)

**Service:** `infra`
**Language:** YAML
**Depends on:** T117, T118

**Spec:**
`.github/workflows/ci.yml` — build once, test once, publish an immutable image per commit.
- Triggers: `pull_request`, and `push` to `main`. Path filters decide which service groups changed
  (a change under `shared-java-lib` rebuilds every Java service; each .NET service and the frontend
  are independent).
- Test jobs run only the tests that exist and report "no tests" visibly instead of failing. Do **not**
  add tests here (the project's testing phase, T081–T086, owns that). The Angular project currently
  has only `ng test` (Karma, needs a browser) and no `test:unit` script: run `test:unit` when it
  exists, otherwise skip with a notice and still run the production build as a compile check.
- Image jobs (matrix of the ten images: nine backend + `web`, plus the user-service migration image
  from T116): Buildx; log in to GHCR with `GITHUB_TOKEN`; build the platforms in the `PLATFORMS`
  variable (default `linux/amd64`, built natively on the x86 runner with no emulation; QEMU is set up
  only when `PLATFORMS` includes a non-native platform such as `linux/arm64`, so moving to ARM needs a
  variable change, not a workflow edit); CI builds all the images even though CD deploys only the
  slice, because building everything is what proves the pipeline; **push only on
  `main`** (PRs build but do not push); tags `ghcr.io/<owner>/karwan-<service>:<sha7>` and `:main`;
  the OCI label `org.opencontainers.image.source` set to the repo URL (this is what links the package
  to the repo); build cache via `type=gha` scoped per service; the frontend builds with
  `--configuration cloud`.
- Unchanged services: a service whose path filter reports no change is NOT rebuilt. Its current `:main`
  image is retagged to `<sha7>` with `docker buildx imagetools create`, so every service has an image
  for every deployed SHA and the single `IMAGE_TAG` used by the compose file (T119) always resolves.
  The very first run (no `:main` image exists yet) builds every service.
- Least privilege: top-level `permissions: contents: read`; `packages: write` only on the push job.
  Cancel superseded PR runs (concurrency). Pin each third-party action to a version (verify the
  current major versions at implementation time).
- Write the pushed tag into the job summary; this is the artifact the CD workflow deploys.

**Acceptance criteria:**
- [ ] A PR touching one service builds only that service's image and does not push
- [ ] A push to `main` publishes `karwan-<service>:<sha7>` for every changed service, as `linux/amd64` by default, and setting `PLATFORMS` to include `linux/arm64` produces that platform too with no workflow edit
- [ ] Missing test suites are reported, not failed; no test files were added by this ticket
- [ ] Workflow permissions are read-only except the push job; no secrets other than `GITHUB_TOKEN` used
- [ ] Published packages are linked to the repository (source label present)
- [ ] Unchanged services are skipped by the path filters
- [ ] Every service has an image tagged `<sha7>` for each deployed commit (unchanged ones retagged from `:main`, not rebuilt); the first run builds all images

---

### T123 — [CODE] CD Workflow & Deploy Script (Health-Gated, Auto-Rollback)

**Service:** `infra`
**Language:** YAML, Bash
**Depends on:** T114, T119, T121, T122

**Spec:**
`.github/workflows/deploy.yml` and `src/infra/prod/deploy.sh`.
- Triggers: `workflow_run` of CI completing successfully on `main`, and `workflow_dispatch` with an
  input `tag` (redeploy or roll back to any earlier image). Environment `production`; concurrency
  group `deploy-prod` with no cancellation (two deploys must never interleave).
- Steps: join the tailnet with the official Tailscale GitHub Action using the OAuth client and
  `tag:ci` (the runner becomes an ephemeral device that disappears afterward); verify the VM is
  reachable at `DEPLOY_HOST` as `DEPLOY_USER` (both come from the environment, never hardcoded in the
  workflow or the script); copy the WHOLE `src/infra/prod/` directory (compose file, `Caddyfile`, `deploy.sh`, `redis.conf`, `kafka-init.sh`, `mongo-init/`, `secrets/`) to `/opt/karwan` on the VM;
  write `.env` from `PROD_ENV_FILE` plus `IMAGE_TAG`, `GHCR_OWNER` and `COMPOSE_PROFILES` (mode 600) and
  the FCM secret file; run `deploy.sh <tag>` over Tailscale SSH as `DEPLOY_USER`.
- `deploy.sh` (`set -euo pipefail`, idempotent): save the currently deployed tag as `.previous_tag`;
  log in to GHCR when a pull token is provided; `docker compose pull` (pulls only the images of the
  profiles selected by `COMPOSE_PROFILES`, so the 1 GB slice never downloads Kafka or the Java
  services); run the user-service migration job (T116) and fail the deploy if it fails; log `free -m`
  before and after it so a memory-pressure kill is diagnosable on the small host;
  `docker compose up -d --remove-orphans`; wait up to a bounded time for every container *started by
  the selected profiles* to pass its healthcheck; on timeout, re-deploy
  `.previous_tag` once and exit non-zero; on success prune images older than the last two tags and
  print a summary.
- Final smoke test from the workflow: `curl -fsS https://$SITE_ADDRESS/` and
  `curl -fsS https://$SITE_ADDRESS/api/health` must both succeed (skipped, with a notice, while the
  staging CA is active).

**Acceptance criteria:**
- [ ] A merge to `main` deploys the new SHA with no manual step
- [ ] `workflow_dispatch` with an older tag redeploys that tag
- [ ] A deliberately broken image (failing healthcheck) triggers an automatic rollback to the previous tag and a failed workflow run
- [ ] The Tailscale device used by the runner is ephemeral and absent from the admin console after the run
- [ ] `.env` on the VM is mode 600 and never printed to workflow logs
- [ ] Re-running `deploy.sh` with the same tag is a no-op that still passes the health gate
- [ ] With `COMPOSE_PROFILES` empty only the slice is deployed and health-gated; with `COMPOSE_PROFILES=full` the whole stack is — same workflow and script, no edit
- [ ] Host and user come only from `DEPLOY_HOST`/`DEPLOY_USER`; no address or username is hardcoded in the workflow or `deploy.sh`
- [ ] Two overlapping deploys are serialized by the concurrency group
- [ ] After a deploy the entire `src/infra/prod/` directory is on the VM, so every bind-mounted file the compose file references exists

---

### T124 — [MANUAL] First Deploy, Go Public & End-to-End Verification

**Service:** `infra`
**Language:** N/A
**Depends on:** T115, T116, T120, T121, T123, T126

**Spec:**
The moment the app becomes reachable on its public URL. Scope (Plan B): this verifies the *slice* that fits
the 1 GB Micro host — Caddy, `web`, `api-gateway`, `user-service` and the migration job against Azure
SQL. Kafka-dependent flows (chat, notifications/FCM push, discovery, ratings) are explicitly out of scope
until the `full` profile runs on a bigger host; do not mark them failed, mark them "not deployed".
- Pre-flight checklist: DNS resolves; VM Docker running; ports 80/443 open at both firewall layers;
  all T121 secrets present; `ACME_CA` set to the Let's Encrypt *staging* URL.
- Push to `main`; watch CI then CD to completion. First run: the Azure database may need up to a
  minute to wake; the migration job and health gate must ride through it.
- Staging phase: confirm Caddy obtained a staging certificate (browser shows an untrusted-issuer
  warning — expected) and `curl -k https://karwan.duckdns.org/api/health` returns 200.
- Production phase: change `ACME_CA` to the production URL in `PROD_ENV_FILE`, redeploy, confirm a
  browser-trusted certificate; then enable HSTS in the Caddyfile via a follow-up commit.
- Verify from a phone on mobile data (outside every private network): the app loads; Google
  sign-in works; OTP stub code appears in `docker compose logs user-service`; a user-service request
  through the gateway reads and writes Azure SQL (the database may wake slowly on the first call); the
  PWA install prompt appears. Not verified on the slice (needs `COMPOSE_PROFILES=full`): chat WebSocket
  (`101 Switching Protocols` to `/api/chat/hubs/chat`) and FCM push.
- Memory headroom check on the host: record `free -m`, `docker stats --no-stream` and swap use while
  idle and again right after a login; confirm no container was OOM-killed (`docker inspect` shows
  `OOMKilled=false`; `dmesg` has no out-of-memory lines).
- Rollback drill: dispatch `deploy.yml` with the previous tag and confirm the previous version is
  live, then dispatch the latest tag again.
- Write a troubleshooting table in the runbook for: certificate not issuing, 502 from Caddy, DNS not
  resolving, Azure database paused/timeouts, container unhealthy.

**Acceptance criteria:**
- [ ] `https://karwan.duckdns.org` loads with a browser-trusted certificate from mobile data
- [ ] `https://karwan.duckdns.org/api/health` returns 200
- [ ] Google sign-in, an OTP flow (stub code in the user-service log), a user-service read/write through the gateway against Azure SQL, and the PWA install prompt were each observed working; chat WebSocket and FCM push are recorded as "not deployed on the slice", not as failures
- [ ] Idle and post-login memory/swap figures are recorded and no container was OOM-killed
- [ ] A rollback to the previous tag and back succeeded
- [ ] HSTS enabled only after the production certificate was confirmed
- [ ] A port scan from outside shows only 80 and 443 open on the reserved IP
- [ ] Troubleshooting table and the final URL are recorded in `docs/deploy/RUNBOOK.md`

---

### T125 — [MANUAL + CODE] Backups, Monitoring & Cost Guardrails

**Service:** `infra`
**Language:** Bash, YAML
**Depends on:** T124

**Spec:**
Keep it alive, recoverable and free.
- `src/infra/prod/backup.sh` run nightly by cron on the VM: `mongodump --archive --gzip` through the
  mongodb container (only when that container is running — on the Micro slice there is no MongoDB, so the
  script skips it with a visible notice instead of failing; it applies once `full` runs), a tarball of
  the `user-photos-data` volume (always), uploaded to an OCI Object Storage
  bucket (Always Free allowance — re-verify) with a lifecycle rule deleting objects older than 7
  days. Document a restore drill: restore the Mongo archive into a scratch container and confirm
  data is readable.
- Azure SQL: confirm and record the built-in automated backup / point-in-time-restore retention for
  free-offer databases (verify; do not assume).
- External uptime monitor (a free service) checking `https://karwan.duckdns.org/api/health`, alerting
  the Tech Lead's email. The monitor must target the gateway's `/api/health` (answered by the gateway
  itself with no database access) and never a database-backed endpoint: a monitor that pokes a
  serverless database every few minutes defeats auto-pause.
- Memory monitoring (the main failure mode of a 1 GB host is being OOM-killed, not running out of CPU):
  a small cron/script on the VM that records `free -m` and swap use, and flags any container with
  `OOMKilled=true` or any out-of-memory line in `dmesg`, alerting the Tech Lead (email) or at minimum
  writing a clearly named log line the day-two runbook tells you to check.
- Azure free allowance: record each database's "free amount remaining" (vCore-seconds used) after
  one week of running, then check it monthly (calendar reminder). If it is trending to run out before
  month end, find the timer or health check that is keeping the database awake.
- Cost guardrails: an OCI budget alert and an Azure budget alert at a very low threshold; confirm
  Azure free-limit behaviour is "auto-pause" (nothing bills silently).
- Idle-reclaim note: Oracle may reclaim an Always Free instance that stays idle for a week (re-verify
  the current criteria for the Micro shape); record the Pay-As-You-Go decision from T111 (declined, so
  this rule applies) and what the instance's normal utilisation looks like.
- Disk hygiene: a weekly `docker image prune` cron; verify log rotation is capping log size.
- Extend the runbook with day-two commands: view one service's logs, restart one service, redeploy a
  tag, and how to check that Caddy is renewing its certificate (it renews itself).

**Acceptance criteria:**
- [ ] A backup object from the last 24 hours exists in the Object Storage bucket and old ones expire (on the slice: the `user-photos-data` tarball; the Mongo dump is skipped with a notice until `full` runs)
- [ ] The memory/swap/OOM check exists, ran at least once, and was shown to flag a simulated OOM-killed container or log line
- [ ] The restore drill was run once and the result recorded
- [ ] The uptime monitor is live and a test alert reached the Tech Lead
- [ ] Week-one Azure free-allowance figures are recorded, a monthly check is scheduled, and the uptime monitor targets `/api/health` only
- [ ] Budget alerts exist on both clouds and Azure behaviour at the free limit is "auto-pause"
- [ ] Runbook has the day-two command list and the idle-reclaim note

---

### T126 — [CODE] Gateway Real Client IP Behind Caddy

**Service:** `api-gateway`
**Language:** .NET
**Depends on:** none

**Spec:**
Behind Caddy, every request reaches the gateway from the proxy's container address. The IP-partitioned
rate-limit policies (Google sign-in, token refresh) key on `HttpContext.Connection.RemoteIpAddress` via
`RateLimitPolicies.ResolveIpKey`, so in production every visitor would share one bucket.
- Add ASP.NET Core forwarded-headers handling for `X-Forwarded-For` and `X-Forwarded-Proto`, registered
  first in the gateway's pipeline: before CORS, the rate-limit headers middleware, JWT validation, OTP
  body buffering and `UseRateLimiter()`.
- Trust only the proxy: the trusted networks (a CIDR list) and proxies come from configuration or
  environment variables, defaulting to the private range Docker bridge networks use (`172.16.0.0/12`).
  Never clear the trusted lists to accept every sender, and never read `X-Forwarded-For` anywhere else in
  the code.
- Requests that arrive without forwarded headers (local `docker-compose.yml`, direct calls) behave exactly
  as before: the partition key is the socket's remote address.
- Update the comment on `RateLimitPolicies.ResolveIpKey` that says the gateway has no forwarded-headers
  middleware, so it explains the new rule: the middleware, not the policy, decides which header to believe.
- No change to YARP routes, transforms, or the downstream services.

**Acceptance criteria:**
- [ ] Two requests with different `X-Forwarded-For` values from the trusted proxy address are rate-limited in separate buckets (one client cannot exhaust another's allowance)
- [ ] An `X-Forwarded-For` header sent from an address outside the trusted networks is ignored
- [ ] `Request.Scheme` is `https` for proxied requests that carry `X-Forwarded-Proto: https`
- [ ] Requests with no forwarded headers keep the socket remote address as the partition key
- [ ] Trusted networks come from configuration; no address is hard-coded in code
- [ ] The existing rate-limit behaviour for the local compose setup is unchanged
