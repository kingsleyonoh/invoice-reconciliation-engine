-- V010: Enable pg_trgm extension and create trigram index on vendors.name
-- PRD Section 4.2 (fuzzy vendor search)

CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE INDEX idx_vendors_tenant_name_trgm ON vendors USING gin (name gin_trgm_ops);
