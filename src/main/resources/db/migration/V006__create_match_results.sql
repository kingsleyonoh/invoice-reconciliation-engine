-- V006: Create match_runs + match_results tables
-- PRD Sections 4.9, 4.10

CREATE TABLE match_runs (
    id                    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id             UUID NOT NULL REFERENCES tenants(id),
    status                VARCHAR(20) NOT NULL DEFAULT 'running'
                          CHECK (status IN ('running', 'completed', 'failed')),
    trigger_source        VARCHAR(20) NOT NULL DEFAULT 'manual'
                          CHECK (trigger_source IN ('manual', 'scheduled', 'webhook', 'api')),
    invoices_processed    INTEGER NOT NULL DEFAULT 0,
    lines_matched         INTEGER NOT NULL DEFAULT 0,
    lines_unmatched       INTEGER NOT NULL DEFAULT 0,
    discrepancies_found   INTEGER NOT NULL DEFAULT 0,
    avg_confidence        NUMERIC(4,3),
    duration_ms           INTEGER,
    error_message         TEXT,
    started_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at          TIMESTAMPTZ,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_runs_tenant ON match_runs (tenant_id);
CREATE INDEX idx_runs_tenant_status ON match_runs (tenant_id, status);

CREATE TABLE match_results (
    id                    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id             UUID NOT NULL REFERENCES tenants(id),
    match_run_id          UUID NOT NULL REFERENCES match_runs(id),
    invoice_line_id       UUID NOT NULL REFERENCES invoice_lines(id),
    po_line_id            UUID REFERENCES purchase_order_lines(id),
    receipt_line_id       UUID REFERENCES goods_receipt_lines(id),
    match_type            VARCHAR(20) NOT NULL
                          CHECK (match_type IN ('three_way', 'two_way_no_receipt', 'po_only', 'unmatched')),
    confidence            NUMERIC(4,3) NOT NULL,
    score_breakdown       JSONB NOT NULL,
    quantity_delta        NUMERIC(12,4) DEFAULT 0,
    price_delta           BIGINT DEFAULT 0,
    amount_delta          BIGINT DEFAULT 0,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_mr_tenant ON match_results (tenant_id);
CREATE INDEX idx_mr_run ON match_results (match_run_id);
CREATE INDEX idx_mr_invoice_line ON match_results (invoice_line_id);
CREATE INDEX idx_mr_confidence ON match_results (confidence);
