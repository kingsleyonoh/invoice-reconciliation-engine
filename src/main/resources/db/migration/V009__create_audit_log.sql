-- V009: Create audit_log table (append-only — NO updated_at column)
-- PRD Section 4.13

CREATE TABLE audit_log (
    id                    UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id             UUID NOT NULL REFERENCES tenants(id),
    entity_type           VARCHAR(50) NOT NULL,
    entity_id             UUID NOT NULL,
    action                VARCHAR(50) NOT NULL,
    actor                 VARCHAR(255),
    old_values            JSONB,
    new_values            JSONB,
    metadata              JSONB DEFAULT '{}',
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now()
);

-- NO updated_at column: audit_log is append-only by design.

CREATE INDEX idx_audit_tenant ON audit_log (tenant_id);
CREATE INDEX idx_audit_tenant_entity ON audit_log (tenant_id, entity_type, entity_id);
CREATE INDEX idx_audit_tenant_action ON audit_log (tenant_id, action);
CREATE INDEX idx_audit_created ON audit_log (created_at);
