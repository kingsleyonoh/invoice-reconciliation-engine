-- V008: Create approval_requests table
-- PRD Section 4.12

CREATE TABLE approval_requests (
    id                      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id               UUID NOT NULL REFERENCES tenants(id),
    invoice_id              UUID NOT NULL REFERENCES invoices(id),
    discrepancy_id          UUID REFERENCES discrepancies(id),
    status                  VARCHAR(20) NOT NULL DEFAULT 'pending'
                            CHECK (status IN ('pending', 'approved', 'rejected', 'expired')),
    approval_type           VARCHAR(20) NOT NULL
                            CHECK (approval_type IN ('auto_approved', 'standard', 'escalated')),
    amount_cents            BIGINT NOT NULL,
    currency                VARCHAR(3) NOT NULL,
    requested_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    decided_at              TIMESTAMPTZ,
    decided_by              VARCHAR(255),
    reason                  TEXT,
    workflow_execution_id   VARCHAR(255),
    expires_at              TIMESTAMPTZ,
    created_at              TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at              TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_appr_tenant ON approval_requests (tenant_id);
CREATE INDEX idx_appr_tenant_status ON approval_requests (tenant_id, status);
CREATE INDEX idx_appr_tenant_invoice ON approval_requests (tenant_id, invoice_id);
