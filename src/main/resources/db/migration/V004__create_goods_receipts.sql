-- V004: Create goods_receipts + goods_receipt_lines tables
-- PRD Sections 4.5, 4.6

CREATE TABLE goods_receipts (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id           UUID NOT NULL REFERENCES tenants(id),
    purchase_order_id   UUID NOT NULL REFERENCES purchase_orders(id),
    receipt_number      VARCHAR(100) NOT NULL,
    received_date       DATE NOT NULL,
    received_by         VARCHAR(255),
    notes               TEXT,
    metadata            JSONB DEFAULT '{}',
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),

    UNIQUE (tenant_id, receipt_number)
);

CREATE INDEX idx_goods_receipts_tenant ON goods_receipts (tenant_id);
CREATE INDEX idx_goods_receipts_tenant_po ON goods_receipts (tenant_id, purchase_order_id);

CREATE TABLE goods_receipt_lines (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id           UUID NOT NULL REFERENCES tenants(id),
    goods_receipt_id    UUID NOT NULL REFERENCES goods_receipts(id) ON DELETE CASCADE,
    po_line_id          UUID NOT NULL REFERENCES purchase_order_lines(id),
    quantity            NUMERIC(12,4) NOT NULL,
    notes               TEXT,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_goods_receipt_lines_tenant ON goods_receipt_lines (tenant_id);
CREATE INDEX idx_goods_receipt_lines_receipt ON goods_receipt_lines (goods_receipt_id);
CREATE INDEX idx_goods_receipt_lines_po_line ON goods_receipt_lines (po_line_id);
