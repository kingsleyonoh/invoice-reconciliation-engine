# Invoice Reconciliation Engine — Automated three-way matching for accounts payable

Built by [Kingsley Onoh](https://kingsleyonoh.com) · Systems Architect

## The Problem

Mid-market finance teams spend 5+ days a month manually matching vendor invoices against purchase orders and goods receipts in spreadsheets. Duplicate payments average 0.5–1% of total AP spend. Overcharges get caught weeks after the money has left the building — or never.

This engine does the matching automatically. It ingests invoices via API, CSV, or accounting-platform webhooks, traces each line back to its purchase order and goods receipt, scores the match with a confidence value, classifies discrepancies by type and severity, and routes the result through auto-approve / standard / escalated approval tiers. What took 5 days happens in under 500ms per invoice.

## Architecture

```mermaid
%%{init: {'theme':'base','themeVariables':{'primaryColor':'#3B82F6','primaryTextColor':'#F0F0F5','primaryBorderColor':'#3B82F6','lineColor':'#3B82F6','secondaryColor':'#141418','tertiaryColor':'#0D0D0F','background':'#0D0D0F','mainBkg':'#141418','nodeBorder':'#3B82F6','clusterBkg':'#0D0D0F','clusterBorder':'#33333F','titleColor':'#F0F0F5','edgeLabelBackground':'#141418'}}}%%
graph TB
    subgraph Ingestion
        API[REST API]
        CSV[CSV Import]
        WH[Webhook Handler<br/>QuickBooks / Xero]
    end

    subgraph Core
        TA[Tenant Auth<br/>X-API-Key → SHA-256]
        ME[Matching Engine<br/>6-phase pipeline]
        DD[Discrepancy Detector<br/>8 types, 4 severities]
        AR[Approval Router<br/>auto / standard / escalated]
    end

    subgraph Storage
        PG[(PostgreSQL 16<br/>13 tables + audit log)]
        RD[(Redis 7<br/>cache + locks)]
    end

    subgraph Outbound
        NH[Notification Hub]
        WE[Workflow Engine]
        RE[Recon Engine]
        NATS[NATS JetStream<br/>Compliance Ledger]
    end

    API --> TA
    CSV --> TA
    WH --> TA
    TA --> ME
    ME --> DD
    DD --> AR
    ME --> PG
    ME --> RD
    AR --> NH
    AR --> WE
    ME --> RE
    DD --> NATS
```

## Key Decisions

- **I chose integer cents (`Long`) over `BigDecimal` for money because** financial systems live or die on rounding behaviour. `$199.99` is `19999L` — addition, multiplication, and percentage calculations never drift. `BigDecimal` works but invites the question "which rounding mode?" at every operation. Cents remove the question entirely.
- **I chose confidence-scored matching over binary matches because** real-world AP data is messy. `PO-1234` vs `PO1234` vs `PO 1234` all refer to the same purchase order. A 0.95 auto-approves, a 0.72 routes to review, a 0.40 escalates. Operators tune the thresholds per vendor. The score comes with a breakdown showing which phase contributed what.
- **I chose Exposed DSL over Hibernate / JPA because** matching queries need direct SQL control — joins across invoice lines, PO lines, and receipt lines with tenant scoping on every query. ORMs obscure that layer. Exposed stays close to SQL while keeping Kotlin's type safety.
- **I chose Kotlin + Ktor over Spring Boot because** Ktor's plugin system maps cleanly to feature-flagged integrations. Each ecosystem client (Notification Hub, Workflow Engine, Recon Engine, RAG Platform, NATS) enables or disables at runtime via env flags. Spring's opinions cost more than they save for a focused service.
- **I chose per-tenant webhook URLs over a single shared endpoint because** one global HMAC secret is a blast radius. `POST /api/webhook-handler/{tenantId}` reads the tenant's own secret from `tenants.settings.webhook_secret`, verifies with constant-time comparison, and persists to that tenant's scope. No cross-tenant leak path.

## Setup

### Prerequisites

- JDK 21+ (Eclipse Temurin recommended)
- Docker + Docker Compose (for PostgreSQL, Redis, NATS)
- Gradle 8.10+ (wrapper included — use `./gradlew`)

### Installation

```bash
git clone https://github.com/kingsleyonoh/invoice-reconciliation-engine.git
cd invoice-reconciliation-engine
./gradlew build
```

### Environment

```bash
cp .env.example .env
```

Fill in the values. The required variables:

| Variable | Purpose |
|----------|---------|
| `DATABASE_URL` | PostgreSQL connection (format: `jdbc:postgresql://host:port/db`) |
| `DATABASE_USER` / `DATABASE_PASSWORD` | PostgreSQL credentials (no default — fail-fast if blank) |
| `REDIS_URL` | Redis connection (format: `redis://host:port`) |
| `NATS_URL` / `NATS_ENABLED` | NATS JetStream for discrepancy events (feature-flagged) |
| `MATCH_CONFIDENCE_AUTO_APPROVE` | Confidence ≥ this auto-approves invoices (default 0.95) |
| `MATCH_CONFIDENCE_REVIEW` | Below this triggers escalation (default 0.70) |
| `AMOUNT_TOLERANCE_PERCENT` / `QUANTITY_TOLERANCE_PERCENT` | Matching tolerances (default 0.5% / 2%) |
| `AUTO_APPROVE_BELOW_CENTS` | Invoices under this amount auto-approve regardless of match (default €100) |
| `APPROVAL_EXPIRY_HOURS` | Pending approvals expire and re-issue (default 168 / 7 days) |
| `SELF_REGISTRATION_ENABLED` | Allow `POST /api/tenants/register` (default **false** — opt in explicitly) |
| `ALLOWED_ORIGINS` | Comma-separated CORS whitelist (empty = any origin, dev only) |
| `KTOR_DEVELOPMENT` | Enable dev-mode stack traces / hot reload (default **false**) |
| `NOTIFICATION_HUB_*` / `WORKFLOW_ENGINE_*` / `RECON_ENGINE_*` / `RAG_PLATFORM_*` | Ecosystem integration URLs + API keys (each has an `_ENABLED` flag) |
| `WEBHOOK_HANDLER_SECRET` | Global HMAC fallback (per-tenant secrets stored in `tenants.settings`) |

See `.env.example` for the full list including scheduler crons and severity thresholds.

### Run

```bash
docker compose up -d        # start PostgreSQL, Redis, NATS
./gradlew run               # start the server (binds PORT, default 8080)
```

On first boot, the app creates a default tenant and prints the API key to stdout:

```
====================================
  First-run setup complete!
  Your API Key: ire_live_a1b2c3d4...
  Use this in the X-API-Key header for all requests.
====================================
```

## How It Works

```
  Invoice arrives                   →  1. PO resolution (exact → normalized → fuzzy → fallback)
    (API / CSV / webhook)              2. Line matching (item code → description → amount)
                                       3. Receipt verification (qty delta, date validity)
                                       4. Weighted confidence score (PO·30 + line·30 + rec·20 + price·20)
                                       5. Discrepancy detection (8 types, severity by % + cents)
                                       6. Status update + approval routing

  Outcome per invoice:
    confidence ≥ 0.95, no discrepancies  → auto-approved, ready to pay
    confidence ≥ 0.70, only low severity → standard approval (human review)
    confidence < 0.70 OR high/critical   → escalated approval (senior review)

  Every decision: audit log entry (tenant, entity, action, old/new values, actor).
  Every high-severity discrepancy: NATS event → Compliance Ledger.
  Every approval request: Notification Hub email + Workflow Engine execution.
```

A batch of 100 invoices × 10 lines each completes matching in under 15 seconds on a 2-vCPU VPS.

## Usage

**Register a tenant (first-run self-registration only — disable in production):**

```bash
curl -X POST http://localhost:8080/api/tenants/register \
  -H "Content-Type: application/json" \
  -d '{"name":"Acme Finance"}'
# → { "id": "...", "name": "Acme Finance", "apiKey": "ire_live_..." }
```

From here every request uses `-H "X-API-Key: ire_live_..."`. I'll omit the header in the snippets below for brevity.

**Create a vendor, a PO, and a goods receipt:**

```bash
curl -X POST http://localhost:8080/api/vendors \
  -d '{"name":"Acme Supplies","code":"ACME","default_currency":"EUR"}'

curl -X POST http://localhost:8080/api/purchase-orders \
  -d '{
    "vendor_id":"<vendor-uuid>",
    "po_number":"PO-2026-001",
    "issued_date":"2026-04-01",
    "currency":"EUR",
    "total_amount":99900,
    "lines":[{"line_number":1,"item_code":"WIDGET-A","description":"Widget A","quantity":"10","unit_price":9990}]
  }'

curl -X POST http://localhost:8080/api/goods-receipts \
  -d '{
    "purchase_order_id":"<po-uuid>",
    "receipt_number":"GR-001",
    "received_date":"2026-04-05",
    "lines":[{"po_line_id":"<po-line-uuid>","quantity":"10"}]
  }'
```

**Create an invoice, run matching, read the outcome:**

```bash
curl -X POST http://localhost:8080/api/invoices \
  -d '{
    "vendor_id":"<vendor-uuid>",
    "invoice_number":"INV-001",
    "invoice_date":"2026-04-10",
    "po_reference":"PO-2026-001",
    "currency":"EUR",
    "subtotal":99900,
    "tax_amount":0,
    "total_amount":99900,
    "lines":[{"line_number":1,"item_code":"WIDGET-A","description":"Widget A","quantity":"10","unit_price":9990}]
  }'
# Duplicate invoice_number for the same vendor → 409 Conflict with existing invoice ID

curl -X POST http://localhost:8080/api/match/run \
  -d '{"invoice_ids":["<invoice-uuid>"]}'
# → { "match_run_id": "..." }

curl http://localhost:8080/api/invoices/<invoice-uuid>
# → status: "approved", match_confidence: 1.000  (auto-approved on perfect match)

curl http://localhost:8080/api/discrepancies
curl http://localhost:8080/api/approvals
curl http://localhost:8080/api/stats
# → { "pending_invoices": 0, "match_rate_percent": 100.0, "open_discrepancies": 0, ... }
```

**Webhook ingestion (QuickBooks / Xero via the Webhook Engine):**

Each tenant sets its own webhook secret (`PUT /api/tenants/me/webhook-secret`), then the Webhook Engine delivers signed payloads to `POST /api/webhook-handler/{tenantId}`. The handler verifies the HMAC with the tenant's own secret (constant-time comparison), normalizes the QuickBooks or Xero payload into the canonical invoice shape, and persists through the same pipeline as the API path.

**Endpoint reference:** see `openapi.yaml` for the full surface, or the `*Routes.kt` files per module.

## Tests

```bash
./gradlew test        # 1,028 unit + integration tests
./gradlew e2eTest     # HTTP tests against a running server

# Live smoke test (requires `./gradlew run` + populated .env)
bash scripts/smoke-test.sh
```

The smoke script exercises all 48 endpoint paths against a live server and asserts business outcomes (match statuses, discrepancy counts, approval creation, rate-limit triggers).

## AI Integration

This project includes machine-readable context for AI tools:

| File | What it does |
|------|-------------|
| [`llms.txt`](llms.txt) | Project summary for LLMs ([llmstxt.org](https://llmstxt.org)) |
| [`AGENTS.md`](AGENTS.md) | Full codebase instructions for AI coding agents |
| [`openapi.yaml`](openapi.yaml) | OpenAPI 3.1 API specification |
| [`mcp.json`](mcp.json) | MCP server definition for AI IDEs |

### Cursor / Other AI IDEs
Point your AI agent at `AGENTS.md` for full codebase context.

## Deployment

This project runs on a DigitalOcean VPS behind Traefik with automatic image pulls via Watchtower.

### Production Stack

| Component | Role |
|-----------|------|
| `app` | Invoice Reconciliation Engine (Ktor, port 8080) — Traefik-routed to `invoices.kingsleyonoh.com` with automatic TLS |
| `postgres` | PostgreSQL 16 — durable store for tenants, vendors, POs, receipts, invoices, match results, discrepancies, approvals, audit log |
| `redis` | Redis 7 — distributed locks for matching runs, vendor cache, rate-limit buckets |
| `nats` | NATS JetStream — `invoice.discrepancy.detected` subject for Compliance Ledger consumers |

### Self-Host

```bash
# Pull the image
docker pull ghcr.io/kingsleyonoh/invoice-reconciliation-engine:latest

# Or use the compose file
docker compose -f docker-compose.prod.yml up -d
```

Set the environment variables listed in **Setup → Environment** on the server (as a `.env` file next to `docker-compose.prod.yml`) before starting. `docker-compose.prod.yml` uses `${VAR}` references for every secret — no values are baked into the file.

---

Full case study, architectural breakdown, and engineering deep-dive at [kingsleyonoh.com/projects/invoice-reconciliation-engine](https://www.kingsleyonoh.com/projects/invoice-reconciliation-engine)
