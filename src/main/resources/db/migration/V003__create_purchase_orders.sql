-- V003: Create purchase_orders + purchase_order_lines tables
-- PRD Sections 4.3, 4.4

CREATE TABLE purchase_orders (
    id              UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id       UUID NOT NULL REFERENCES tenants(id),
    vendor_id       UUID NOT NULL REFERENCES vendors(id),
    po_number       VARCHAR(100) NOT NULL,
    status          VARCHAR(20) NOT NULL DEFAULT 'open'
                    CHECK (status IN ('open', 'partially_received', 'fully_received', 'closed', 'cancelled')),
    issued_date     DATE NOT NULL,
    expected_date   DATE,
    currency        VARCHAR(3) NOT NULL DEFAULT 'EUR',
    total_amount    BIGINT NOT NULL,
    notes           TEXT,
    metadata        JSONB DEFAULT '{}',
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),

    UNIQUE (tenant_id, po_number)
);

CREATE INDEX idx_purchase_orders_tenant ON purchase_orders (tenant_id);
CREATE INDEX idx_purchase_orders_tenant_vendor ON purchase_orders (tenant_id, vendor_id);
CREATE INDEX idx_purchase_orders_tenant_status ON purchase_orders (tenant_id, status);

CREATE TABLE purchase_order_lines (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id           UUID NOT NULL REFERENCES tenants(id),
    purchase_order_id   UUID NOT NULL REFERENCES purchase_orders(id) ON DELETE CASCADE,
    line_number         INTEGER NOT NULL,
    item_code           VARCHAR(100),
    description         VARCHAR(500) NOT NULL,
    quantity            NUMERIC(12,4) NOT NULL,
    unit_price          BIGINT NOT NULL,
    line_total          BIGINT NOT NULL,
    received_qty        NUMERIC(12,4) NOT NULL DEFAULT 0,
    invoiced_qty        NUMERIC(12,4) NOT NULL DEFAULT 0,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now(),

    UNIQUE (tenant_id, purchase_order_id, line_number)
);

CREATE INDEX idx_purchase_order_lines_tenant ON purchase_order_lines (tenant_id);
CREATE INDEX idx_purchase_order_lines_po ON purchase_order_lines (purchase_order_id);
