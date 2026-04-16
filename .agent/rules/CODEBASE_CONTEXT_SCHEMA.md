# Invoice Reconciliation Engine — Schema & Data Context

> Split from `CODEBASE_CONTEXT.md` (size gate). Also read: `CODEBASE_CONTEXT.md` (core), `CODEBASE_CONTEXT_MODULES.md` (modules + deep refs).

## Database Schema

| Table | Purpose | Key Fields |
|-------|---------|-----------|
| tenants | Multi-tenant system table | `id`, `api_key_hash`, `api_key_prefix`, `settings` (JSONB) |
| vendors | Vendor records per tenant | `tenant_id`, `name`, `code`, `tax_id`, trigram index on name |
| purchase_orders | PO headers with status tracking | `tenant_id`, `vendor_id`, `po_number`, `status`, `total_amount` (cents) |
| purchase_order_lines | PO line items | `tenant_id`, `purchase_order_id`, `item_code`, `quantity`, `unit_price` (cents), `received_qty`, `invoiced_qty` |
| goods_receipts | Receipt headers linked to POs | `tenant_id`, `purchase_order_id`, `receipt_number`, `received_date` |
| goods_receipt_lines | Receipt line items linked to PO lines | `tenant_id`, `goods_receipt_id`, `po_line_id`, `quantity` |
| invoices | Invoice headers with match status | `tenant_id`, `vendor_id`, `invoice_number`, `status`, `match_confidence`, `source`, `raw_payload` (JSONB) |
| invoice_lines | Invoice line items | `tenant_id`, `invoice_id`, `item_code`, `quantity`, `unit_price` (cents) |
| match_runs | Match execution tracking | `tenant_id`, `status`, `trigger_source`, stats counters, `duration_ms` |
| match_results | Line-level match outcomes | `tenant_id`, `match_run_id`, `invoice_line_id`, `po_line_id`, `receipt_line_id`, `confidence`, `score_breakdown` (JSONB) |
| discrepancies | Typed/severity-scored discrepancies | `tenant_id`, `invoice_id`, `type`, `severity`, `status`, `amount_cents` |
| approval_requests | Invoice approval workflow records | `tenant_id`, `invoice_id`, `status`, `approval_type`, `workflow_execution_id` |
| audit_log | Append-only audit trail | `tenant_id`, `entity_type`, `entity_id`, `action`, `actor`, `old_values`/`new_values` (JSONB) |

## External Integrations

| Service | Purpose | Auth Method |
|---------|---------|------------|
| Notification Hub | Email alerts for approvals, discrepancies, overdue invoices | `X-API-Key` → `NOTIFICATION_HUB_API_KEY` |
| Workflow Engine | Approval + escalation workflow execution | `X-API-Key` → `WORKFLOW_ENGINE_API_KEY` |
| Transaction Recon Engine | Feed matched invoice/PO pairs for cross-system verification | `X-API-Key` → `RECON_ENGINE_API_KEY` |
| RAG Platform | Feed invoice documents for NL search | `X-API-Key` → `RAG_PLATFORM_API_KEY` |
| NATS JetStream | Publish `invoice.discrepancy.detected` events for Compliance Ledger | Broker auth (direct TCP) |
| Webhook Engine | Receive QuickBooks/Xero webhooks (inbound) | HMAC-SHA256 → `WEBHOOK_HANDLER_SECRET` |
| QuickBooks Online | Invoice source via webhooks | OAuth 2.0 |
| Xero | Invoice source via webhooks | OAuth 2.0 |

## Ecosystem Connections

| Direction | Connected System | Method | Endpoint / Topic | Env Var |
|-----------|-----------------|--------|-------------------|---------|
| this → | Notification Hub | REST | `POST /api/events` | `NOTIFICATION_HUB_URL`, `NOTIFICATION_HUB_API_KEY` |
| this → | Workflow Engine | REST | `POST /api/workflows/:id/execute` | `WORKFLOW_ENGINE_URL`, `WORKFLOW_ENGINE_API_KEY` |
| this → | Transaction Recon Engine | REST | `POST /api/v1/transactions/ingest/batch` | `RECON_ENGINE_URL`, `RECON_ENGINE_API_KEY` |
| this → | RAG Platform | REST | `POST /api/documents` | `RAG_PLATFORM_URL`, `RAG_PLATFORM_API_KEY` |
| this → | Compliance Ledger | NATS | Subject: `invoice.discrepancy.detected` | `NATS_URL` |
| ← this | Webhook Engine | REST | `POST /api/webhook-handler` | `WEBHOOK_HANDLER_SECRET` |

## Tenant Model

- **Isolation strategy:** API key per tenant. `X-API-Key` header → SHA-256 hash → lookup `tenants.api_key_hash` → scope all queries via `WHERE tenant_id = :tid`.
- **Tenant table:** `tenants` (no `tenant_id` column — self-referencing).
- **Tenant middleware:** `auth/TenantAuth.kt` — Ktor plugin installed globally, extracts tenant from every authenticated request.
- **Self-registration:** `POST /api/tenants/register` (guarded by `SELF_REGISTRATION_ENABLED`).

## Environment Variables

| Variable | Purpose | Source |
|----------|---------|--------|
| `PORT` / `HOST` | Server bind | `.env` |
| `DATABASE_URL` / `DATABASE_USER` / `DATABASE_PASSWORD` | PostgreSQL connection | `.env` |
| `REDIS_URL` | Redis connection | `.env` |
| `NATS_URL` / `NATS_ENABLED` | NATS JetStream | `.env` |
| `SELF_REGISTRATION_ENABLED` | Allow tenant self-registration | `.env` |
| `MATCH_CONFIDENCE_AUTO_APPROVE` / `MATCH_CONFIDENCE_REVIEW` | Matching thresholds | `.env` |
| `AMOUNT_TOLERANCE_PERCENT` / `QUANTITY_TOLERANCE_PERCENT` | Tolerance config | `.env` |
| `NOTIFICATION_HUB_ENABLED` / `NOTIFICATION_HUB_URL` / `NOTIFICATION_HUB_API_KEY` | Notification Hub integration | `.env` |
| `WORKFLOW_ENGINE_ENABLED` / `WORKFLOW_ENGINE_URL` / `WORKFLOW_ENGINE_API_KEY` | Workflow Engine integration | `.env` |
| `RECON_ENGINE_ENABLED` / `RECON_ENGINE_URL` / `RECON_ENGINE_API_KEY` | Recon Engine integration | `.env` |
| `RAG_PLATFORM_ENABLED` / `RAG_PLATFORM_URL` / `RAG_PLATFORM_API_KEY` | RAG Platform integration | `.env` |
| `WEBHOOK_HANDLER_SECRET` | HMAC verification for inbound webhooks | `.env` |
