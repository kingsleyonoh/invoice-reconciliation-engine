# Invoice Reconciliation Engine — Modules & Deep References

> Split from `CODEBASE_CONTEXT.md` (size gate). Also read: `CODEBASE_CONTEXT.md` (core), `CODEBASE_CONTEXT_SCHEMA.md` (schema + integrations).

## Key Modules

| Module | Purpose | Key Files |
|--------|---------|-----------|
| shared | Leaf utility module — cents arithmetic, fuzzy text, pagination, errors, audit | `AmountUtils.kt`, `FuzzyText.kt`, `Pagination.kt`, `ErrorHandling.kt`, `AuditLogger.kt` |
| config | Environment loading, DB/Redis/NATS connection setup | `AppConfig.kt`, `DatabaseConfig.kt`, `RedisConfig.kt`, `NatsConfig.kt` |
| auth | X-API-Key → tenant resolution middleware, rate limiting | `TenantAuth.kt`, `TenantRoutes.kt` |
| vendor | Vendor CRUD + fuzzy name search via pg_trgm | `VendorTable.kt`, `VendorService.kt`, `VendorRoutes.kt` |
| purchaseorder | PO + PO lines CRUD, CSV import, status transitions | `PurchaseOrderTable.kt`, `PurchaseOrderService.kt`, `PurchaseOrderRoutes.kt` |
| receipt | Goods receipts + receipt lines, PO line qty updates | `GoodsReceiptTable.kt`, `GoodsReceiptService.kt`, `GoodsReceiptRoutes.kt` |
| invoice | Invoice ingestion, normalization, duplicate detection, webhook handler | `InvoiceTable.kt`, `InvoiceService.kt`, `InvoiceNormalizer.kt`, `WebhookHandler.kt`, `InvoiceRoutes.kt` |
| matching | Three-way matching engine (PO resolution → line matching → receipt verification → confidence scoring → discrepancy detection) | `PoResolver.kt`, `LineMatcher.kt`, `ReceiptVerifier.kt`, `ConfidenceScorer.kt`, `DiscrepancyDetector.kt`, `MatchingEngine.kt` |
| discrepancy | Discrepancy tracking, classification, resolution, escalation | `DiscrepancyTable.kt`, `DiscrepancyService.kt`, `DiscrepancyRoutes.kt` |
| approval | Approval routing (auto-approve, standard, escalated), approve/reject actions | `ApprovalTable.kt`, `ApprovalService.kt`, `ApprovalRoutes.kt` |
| reporting | Invoice aging, vendor performance, match summary reports | `ReportService.kt`, `ReportRoutes.kt` |
| ecosystem | Feature-flagged HTTP clients for Notification Hub, Workflow Engine, Recon Engine, RAG Platform + NATS publisher | `EcosystemModule.kt`, `NotificationClient.kt`, `WorkflowClient.kt`, `ReconClient.kt`, `RagClient.kt`, `NatsPublisher.kt` |
| scheduler | Coroutine-based background jobs (matching, aging alerts, recon/RAG feeds, expiry, cleanup) | `SchedulerModule.kt`, `MatchingJob.kt`, `AgingAlertJob.kt`, `ReconFeedJob.kt`, `RagFeedJob.kt`, `ApprovalExpiryJob.kt`, `StaleRunCleanupJob.kt` |
| stats | Operational dashboard endpoint | `StatsRoutes.kt` |

## Shared Foundation (MUST READ before any implementation)

> These files define the project's shared patterns, configuration, and utilities.
> The AI MUST read these **in full** before writing ANY new code.

| Category | File(s) | What it establishes |
|----------|---------|-------------------|
| Money arithmetic | `src/main/kotlin/com/klevar/invoicerecon/shared/AmountUtils.kt` | Integer cents arithmetic, formatting, currency validation |
| Text similarity | `src/main/kotlin/com/klevar/invoicerecon/shared/FuzzyText.kt` | Jaro-Winkler + Levenshtein for vendor/PO matching |
| Pagination | `src/main/kotlin/com/klevar/invoicerecon/shared/Pagination.kt` | Cursor-based pagination (composite: created_at + id) |
| Error handling | `src/main/kotlin/com/klevar/invoicerecon/shared/ErrorHandling.kt` | Standard error response format |
| Audit logging | `src/main/kotlin/com/klevar/invoicerecon/shared/AuditLogger.kt` | Append-only audit trail writer |
| Config | `src/main/kotlin/com/klevar/invoicerecon/config/AppConfig.kt` | All environment variable loading |
| DB setup | `src/main/kotlin/com/klevar/invoicerecon/config/DatabaseConfig.kt` | PostgreSQL + Exposed connection |
| Auth middleware | `src/main/kotlin/com/klevar/invoicerecon/auth/TenantAuth.kt` | X-API-Key → tenant resolution |
| Ecosystem clients | `src/main/kotlin/com/klevar/invoicerecon/ecosystem/EcosystemModule.kt` | Lifecycle management for all external clients |

## Deep References

| Topic | Where to look |
|-------|--------------|
| Auth module | `src/main/kotlin/com/klevar/invoicerecon/auth/` |
| Vendor module | `src/main/kotlin/com/klevar/invoicerecon/vendor/` |
| Purchase orders | `src/main/kotlin/com/klevar/invoicerecon/purchaseorder/` |
| Goods receipts | `src/main/kotlin/com/klevar/invoicerecon/receipt/` |
| Invoice ingestion | `src/main/kotlin/com/klevar/invoicerecon/invoice/` |
| Matching engine | `src/main/kotlin/com/klevar/invoicerecon/matching/` |
| Discrepancy mgmt | `src/main/kotlin/com/klevar/invoicerecon/discrepancy/` |
| Approval routing | `src/main/kotlin/com/klevar/invoicerecon/approval/` |
| Reporting | `src/main/kotlin/com/klevar/invoicerecon/reporting/` |
| Ecosystem clients | `src/main/kotlin/com/klevar/invoicerecon/ecosystem/` |
| Scheduler jobs | `src/main/kotlin/com/klevar/invoicerecon/scheduler/` |
| Database migrations | `src/main/resources/db/migration/` |
| Test patterns | `src/test/kotlin/com/klevar/invoicerecon/` |
