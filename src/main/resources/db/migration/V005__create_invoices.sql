-- V005: Create invoices + invoice_lines tables
-- PRD Sections 4.7, 4.8

CREATE TABLE invoices (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id           UUID NOT NULL REFERENCES tenants(id),
    vendor_id           UUID NOT NULL REFERENCES vendors(id),
    invoice_number      VARCHAR(100) NOT NULL,
    status              VARCHAR(20) NOT NULL DEFAULT 'pending'
                        CHECK (status IN ('pending', 'processing', 'matched', 'partial_match', 'unmatched', 'approved', 'rejected', 'paid')),
    invoice_date        DATE NOT NULL,
    due_date            DATE,
    currency            VARCHAR(3) NOT NULL DEFAULT 'EUR',
    subtotal            BIGINT NOT NULL,
    tax_amount          BIGINT NOT NULL DEFAULT 0,
    total_amount        BIGINT NOT NULL,
    po_reference        VARCHAR(100),
    source              VARCHAR(20) NOT NULL DEFAULT 'api'
                        CHECK (source IN ('api', 'csv', 'quickbooks', 'xero', 'webhook')),
    match_confidence    NUMERIC(4,3),
    raw_payload         JSONB,
    metadata            JSONB DEFAULT '{}',
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),

    UNIQUE (tenant_id, vendor_id, invoice_number)
);

CREATE INDEX idx_invoices_tenant ON invoices (tenant_id);
CREATE INDEX idx_invoices_tenant_vendor ON invoices (tenant_id, vendor_id);
CREATE INDEX idx_invoices_tenant_status ON invoices (tenant_id, status);
CREATE INDEX idx_invoices_tenant_date ON invoices (tenant_id, invoice_date);

CREATE TABLE invoice_lines (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id           UUID NOT NULL REFERENCES tenants(id),
    invoice_id          UUID NOT NULL REFERENCES invoices(id) ON DELETE CASCADE,
    line_number         INTEGER NOT NULL,
    item_code           VARCHAR(100),
    description         VARCHAR(500) NOT NULL,
    quantity            NUMERIC(12,4) NOT NULL,
    unit_price          BIGINT NOT NULL,
    line_total          BIGINT NOT NULL,
    po_line_reference   VARCHAR(100),
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),

    UNIQUE (tenant_id, invoice_id, line_number)
);

CREATE INDEX idx_invoice_lines_tenant ON invoice_lines (tenant_id);
CREATE INDEX idx_invoice_lines_invoice ON invoice_lines (invoice_id);
