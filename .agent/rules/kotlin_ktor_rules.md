# Invoice Reconciliation Engine — Kotlin / Ktor / Exposed Rules

> Domain rules file. Referenced from `CODING_STANDARDS.md` Domain-Specific Rules table.
> Read this when working on ANY Kotlin source code, Ktor routes, or Exposed DB queries.

## Architecture

**Module dependency hierarchy** (import DOWN only, never UP):
```
shared/ → nothing (leaf — no dependencies)
config/ → nothing (leaf)
auth/ → config/, shared/
vendor/ → auth/, shared/, config/
purchaseorder/ → auth/, vendor/, shared/, config/
receipt/ → auth/, purchaseorder/, shared/, config/
invoice/ → auth/, vendor/, shared/, config/
ecosystem/ → config/, shared/
matching/ → invoice/, purchaseorder/, receipt/, shared/, ecosystem/
discrepancy/ → matching/, ecosystem/, shared/
approval/ → matching/, discrepancy/, ecosystem/, shared/
reporting/ → invoice/, purchaseorder/, matching/, discrepancy/, shared/
scheduler/ → matching/, discrepancy/, approval/, ecosystem/, reporting/
stats/ → invoice/, matching/, discrepancy/, approval/
```
**No circular dependencies.** If module A imports B, B cannot import A.

## Naming Conventions

- **Files:** `PascalCase.kt` (Kotlin convention)
- **Classes:** `PascalCase`
- **Functions/Methods:** `camelCase`
- **Constants:** `UPPER_SNAKE_CASE`
- **Packages:** `com.klevar.invoicerecon.<module>`
- **Database tables:** `snake_case` (PostgreSQL convention)
- **Exposed table objects:** `PascalCase` + `Table` suffix (e.g., `VendorTable`, `InvoiceTable`)

## Ktor Patterns

- Routes defined as extension functions on `Route` (e.g., `fun Route.vendorRoutes()`)
- Use `call.receive<T>()` for request deserialization
- Use `call.respond(HttpStatusCode.Created, response)` for responses
- Install plugins in `Application.kt` module function
- Feature-flagged integrations: check `AppConfig` at startup, skip installation if disabled

## Exposed DSL Patterns

- Use DSL mode (not DAO). Direct SQL control for performance-critical matching queries.
- Wrap all DB operations in `transaction { }` blocks
- Use `newSuspendedTransaction` for coroutine-compatible DB access
- All monetary amounts as `long` columns (integer cents) — never `decimal` for money
- All timestamps as `timestamptz` (`timestamp with time zone`)
- Every query MUST include `WHERE tenant_id = :tid` — no exceptions

## Financial Domain Rules

- **Integer cents everywhere** — `$199.99` = `19999L`. No `Double`/`Float` for money.
- Currency stored alongside every amount — no implicit defaults.
- All money arithmetic via `AmountUtils.kt` shared utility.
- Audit trail is append-only — no UPDATE or DELETE on `audit_log` table.
- Confidence scores are `BigDecimal(4,3)` — range 0.000 to 1.000.

## Import Order

1. `java.*` / `javax.*` standard library
2. `kotlin.*` / `kotlinx.*`
3. Third-party (`io.ktor.*`, `org.jetbrains.exposed.*`, `io.mockk.*`, etc.)
4. Project imports (`com.klevar.invoicerecon.*`)
5. Blank line between each group
