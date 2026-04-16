-- V002: Create vendors table
-- PRD Section 4.2
-- NOTE: Trigram index (gin_trgm_ops) is NOT included here because pg_trgm
-- extension is enabled in V010. The trigram index will be added in V010.

CREATE TABLE vendors (
    id                  UUID PRIMARY KEY DEFAULT gen_random_uuid(),
    tenant_id           UUID NOT NULL REFERENCES tenants(id),
    name                VARCHAR(255) NOT NULL,
    code                VARCHAR(50),
    tax_id              VARCHAR(50),
    default_currency    VARCHAR(3) DEFAULT 'EUR',
    payment_terms_days  INTEGER DEFAULT 30,
    metadata            JSONB DEFAULT '{}',
    is_active           BOOLEAN NOT NULL DEFAULT true,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),
    updated_at          TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_vendors_tenant ON vendors (tenant_id);
CREATE INDEX idx_vendors_tenant_code ON vendors (tenant_id, code) WHERE code IS NOT NULL;
