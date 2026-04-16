# Invoice Reconciliation Engine — Codebase Context

> Last updated: 2026-04-14
> Template synced: 2026-04-14
>
> **Split into 3 files (size gate):**
> - `CODEBASE_CONTEXT.md` — this file (tech stack, structure, commands, patterns, gotchas)
> - `CODEBASE_CONTEXT_SCHEMA.md` — database schema, integrations, ecosystem connections, env vars, tenant model
> - `CODEBASE_CONTEXT_MODULES.md` — key modules detail, shared foundation, deep references

## Tech Stack

| Layer | Technology |
|-------|-----------|
| Language | Kotlin 2.0 |
| Framework | Ktor 2.x |
| ORM / SQL | Exposed 0.55+ (DSL mode) |
| Database | PostgreSQL 16 |
| Cache | Redis 7 |
| Message Broker | NATS JetStream |
| Build Tool | Gradle (Kotlin DSL) |
| Test Runner | JUnit 5 + MockK + Testcontainers |
| Containerization | Docker + Docker Compose |
| Hosting | Docker on DigitalOcean VPS (`invoices.kingsleyonoh.com`) |

## Project Structure

```
invoice-reconciliation-engine/
├── src/
│   ├── main/
│   │   ├── kotlin/com/klevar/invoicerecon/
│   │   │   ├── Application.kt              # Ktor server bootstrap
│   │   │   ├── config/                      # Environment + DB + Redis + NATS config
│   │   │   ├── auth/                        # API key middleware + tenant routes
│   │   │   ├── vendor/                      # Vendor CRUD + fuzzy search
│   │   │   ├── purchaseorder/               # PO CRUD + CSV import
│   │   │   ├── receipt/                     # Goods receipt CRUD
│   │   │   ├── invoice/                     # Invoice CRUD + ingestion + normalization
│   │   │   ├── matching/                    # Three-way matching engine
│   │   │   ├── discrepancy/                 # Discrepancy management
│   │   │   ├── approval/                    # Approval routing
│   │   │   ├── reporting/                   # Reports (aging, vendor perf, match summary)
│   │   │   ├── ecosystem/                   # External service clients
│   │   │   ├── scheduler/                   # Background jobs
│   │   │   ├── shared/                      # Utilities (AmountUtils, FuzzyText, etc.)
│   │   │   └── stats/                       # GET /api/stats
│   │   └── resources/
│   │       ├── application.conf
│   │       ├── logback.xml
│   │       └── db/migration/                # Flyway V001-V010
│   ├── test/kotlin/com/klevar/invoicerecon/ # Unit + integration tests
│   │   └── helpers/                         # TestDatabase, TestApp helpers
│   └── e2eTest/kotlin/com/klevar/invoicerecon/e2e/ # E2E tests (real HTTP)
│       └── helpers/                         # E2EServer start/stop
├── build.gradle.kts
├── settings.gradle.kts
├── Dockerfile
├── docker-compose.yml
├── docker-compose.prod.yml
└── .env.example
```

## Commands

| Action | Command |
|--------|---------|
| Dev server | `./gradlew run` |
| Run tests | `./gradlew test` |
| Lint/check | `./gradlew detekt` |
| Build | `./gradlew build` |
| Build JAR | `./gradlew shadowJar` |
| Migrate DB | Flyway auto-runs on startup |
| E2E tests | `./gradlew e2eTest` |
| Docker dev | `docker compose up -d` |

## Key Patterns & Conventions

- File naming: `PascalCase.kt` (Kotlin convention)
- Module structure: `<Module>Table.kt` + `<Module>Service.kt` + `<Module>Routes.kt`
- Import order: stdlib → kotlin/kotlinx → third-party → project (`com.klevar.invoicerecon.*`)
- Error handling: Structured JSON via `ErrorHandling.kt` — `{ error: { code, message, details } }`
- All monetary amounts: integer cents (`Long`) — never floating point
- All queries: `WHERE tenant_id = :tid` — no exceptions
- Feature flags: ecosystem integrations disabled by default (`*_ENABLED=false`)
- Audit trail: append-only `audit_log` table — no UPDATE/DELETE
- Routes: extension functions on `Route` (e.g., `fun Route.vendorRoutes()`)
- DB access: `newSuspendedTransaction { }` for coroutine-compatible Exposed DSL
- Dependency injection: Ktor `Application` scope for shared services
- Error responses: use `call.respondBadRequest()`, `call.respondNotFound()`, etc. from `shared/ErrorHandling.kt`
- Input validation: validate request bodies in route handlers, respond with 422 + field errors via `call.respondValidationError()`
- Caching: use `CacheHelper` from `shared/CacheHelper.kt` for Redis-backed lookups with TTL + graceful fallback
- Auth guard: `X-API-Key` header → SHA-256 hash → `tenants.api_key_hash` lookup → `tenantId` in call attributes (skeleton in `auth/TenantAuth.kt`)
- Tenant scoping: every DB query includes `WHERE tenant_id = :tid`; tenant ID comes from auth middleware, never from request body

## Architecture Patterns

### Error Response Format
All errors: `{ "error": { "code": "ERROR_CODE", "message": "Human readable", "details": { ... } } }`
- 400 Bad Request: `call.respondBadRequest("CODE", "message")`
- 404 Not Found: `call.respondNotFound("CODE", "message")`
- 409 Conflict: `call.respondConflict("CODE", "message")`
- 422 Validation: `call.respondValidationError("message", mapOf("field" to "error"))`
- Exception-based: thrown exceptions caught by StatusPages (see `config/StatusPages.kt`)

### Data Fetching Strategy (Exposed DSL)
```kotlin
// All DB operations use newSuspendedTransaction for coroutine compat
suspend fun findById(tenantId: UUID, id: UUID): Entity? = newSuspendedTransaction {
    EntityTable.selectAll()
        .where { (EntityTable.tenantId eq tenantId) and (EntityTable.id eq id) }
        .singleOrNull()
        ?.toEntity()
}
```

### Auth Guard (X-API-Key → Tenant Resolution)
```kotlin
// Middleware extracts tenant from every authenticated request
// 1. Read X-API-Key header
// 2. SHA-256 hash the key
// 3. Lookup tenants.api_key_hash
// 4. Store tenant in call.attributes[TenantKey]
// 5. All downstream code: val tenantId = call.attributes[TenantKey].id
```

### Input Validation
```kotlin
// In route handler:
val request = call.receive<CreateEntityRequest>()
val errors = mutableMapOf<String, String>()
if (request.name.isBlank()) errors["name"] = "Name is required"
if (request.amount < 0) errors["amount"] = "Amount must be non-negative"
if (errors.isNotEmpty()) return@post call.respondValidationError("Validation failed", errors)
```

### Testing Patterns
- **Unit/Integration tests:** `src/test/` — Testcontainers PostgreSQL + Ktor `testApplication`
- **E2E tests:** `src/e2eTest/` — Real Netty server on random port + Java HttpClient
- **Test DB isolation:** `DatabaseTest.withTestTransaction { }` — auto-rollback per test
- **Test config:** `testAppConfig()` from `helpers/TestApp.kt` — no env vars needed

## Gotchas & Lessons Learned

> Discovered during implementation. Added automatically by `/implement-next` Step 9.3.

| Date | Area | Gotcha | Discovered In |
|------|------|--------|---------------|
| 2026-04-05 | PostgreSQL | Local port 5432 may conflict with system PostgreSQL. Map Docker to alternate port (e.g., 5440:5432) via `docker-compose.override.yml`. | Swarm Intelligence Gateway |
| 2026-04-14 | Docker Ports | Local ports 5432, 6379, 4222, 8222 conflict with other ecosystem projects. docker-compose.yml uses env-configurable ports defaulting to 5444, 6384, 4224, 8224. Override via `PG_PORT`, `REDIS_PORT`, `NATS_PORT`, `NATS_MONITOR_PORT` env vars. | Batch 001 |
| 2026-04-14 | Ktor | Ktor `CallLogging` plugin package has a typo: `io.ktor.server.plugins.callloging` (one 'g'). Import as `callloging`, NOT `calllogging`. | Batch 001 |
| 2026-04-14 | Ktor Testing | `testApplication { }` reads `application.conf` and tries to auto-load modules. Our `module(config)` requires a parameter, so auto-load fails with `ReloadingException`. Fix: `environment { config = MapApplicationConfig() }`. | Batch 002 |
| 2026-04-14 | Ktor 2.x | `ApplicationEngine.stop()` requires 3 params: `stop(gracePeriod, timeout, TimeUnit)`. Named params `gracePeriodMillis`/`timeoutMillis` don't exist on the interface. | Batch 002 |
| 2026-04-14 | Gradle | E2E source set needs `configurations["e2eTestImplementation"].extendsFrom(configurations["implementation"])` and `DuplicatesStrategy.EXCLUDE` for resource processing. | Batch 002 |
| 2026-04-14 | JDK | No JDK pre-installed. MSI installers via winget may hang (UAC). Use portable zip: download + unzip to `/c/tools/jdk-21.0.10+7/` and set `JAVA_HOME`. | Batch 002 |
