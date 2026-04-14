-- V007: Create discrepancies table
-- PRD Section 4.11

CREATE TABLE discrepancies (
    id                    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id             UUID NOT NULL REFERENCES tenants(id),
    match_result_id       UUID REFERENCES match_results(id),
    invoice_id            UUID NOT NULL REFERENCES invoices(id),
    type                  VARCHAR(30) NOT NULL
                          CHECK (type IN ('quantity_mismatch', 'price_mismatch', 'amount_mismatch',
                                          'no_receipt', 'no_po', 'duplicate_invoice', 'overcharge', 'tax_mismatch')),
    severity              VARCHAR(10) NOT NULL
                          CHECK (severity IN ('low', 'medium', 'high', 'critical')),
    status                VARCHAR(20) NOT NULL DEFAULT 'open'
                          CHECK (status IN ('open', 'under_review', 'escalated', 'resolved', 'waived')),
    amount_cents          BIGINT NOT NULL,
    currency              VARCHAR(3) NOT NULL,
    description           TEXT NOT NULL,
    resolution_notes      TEXT,
    resolved_by           VARCHAR(255),
    resolved_at           TIMESTAMPTZ,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at            TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_disc_tenant ON discrepancies (tenant_id);
CREATE INDEX idx_disc_tenant_status ON discrepancies (tenant_id, status);
CREATE INDEX idx_disc_tenant_severity ON discrepancies (tenant_id, severity);
CREATE INDEX idx_disc_tenant_invoice ON discrepancies (tenant_id, invoice_id);
CREATE INDEX idx_disc_tenant_type ON discrepancies (tenant_id, type);
