package com.klevar.invoicerecon.reporting

import org.jetbrains.exposed.sql.Transaction

/**
 * Creates match_runs table using raw DDL.
 *
 * FK constraints are omitted to avoid Exposed 0.56 auto-detecting them
 * from database metadata and generating incorrect INSERT SQL.
 * In production, Flyway V006 creates the real table with FK constraints.
 */
fun Transaction.createMatchRunsTable() {
    exec("DROP TABLE IF EXISTS match_results CASCADE")
    exec("DROP TABLE IF EXISTS match_runs CASCADE")
    exec(
        """
        CREATE TABLE IF NOT EXISTS match_runs (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            tenant_id UUID NOT NULL,
            status VARCHAR(20) NOT NULL DEFAULT 'running'
                CHECK (status IN ('running', 'completed', 'failed')),
            trigger_source VARCHAR(20) NOT NULL DEFAULT 'manual'
                CHECK (trigger_source IN ('manual', 'scheduled', 'webhook', 'api')),
            invoices_processed INTEGER NOT NULL DEFAULT 0,
            lines_matched INTEGER NOT NULL DEFAULT 0,
            lines_unmatched INTEGER NOT NULL DEFAULT 0,
            discrepancies_found INTEGER NOT NULL DEFAULT 0,
            avg_confidence NUMERIC(4,3),
            duration_ms INTEGER,
            error_message TEXT,
            started_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            completed_at TIMESTAMPTZ,
            created_at TIMESTAMPTZ NOT NULL DEFAULT now()
        )
        """.trimIndent()
    )
}

/**
 * Creates match_results table using raw DDL.
 */
fun Transaction.createMatchResultsTable() {
    exec(
        """
        CREATE TABLE IF NOT EXISTS match_results (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            tenant_id UUID NOT NULL,
            match_run_id UUID NOT NULL,
            invoice_line_id UUID NOT NULL,
            po_line_id UUID,
            receipt_line_id UUID,
            match_type VARCHAR(20) NOT NULL
                CHECK (match_type IN ('three_way', 'two_way_no_receipt', 'po_only', 'unmatched')),
            confidence NUMERIC(4,3) NOT NULL,
            score_breakdown TEXT NOT NULL,
            quantity_delta NUMERIC(12,4) NOT NULL DEFAULT 0,
            price_delta BIGINT NOT NULL DEFAULT 0,
            amount_delta BIGINT NOT NULL DEFAULT 0,
            created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
        )
        """.trimIndent()
    )
}

/**
 * Creates vendors table using raw DDL for report tests.
 */
fun Transaction.createVendorsTable() {
    exec("DROP TABLE IF EXISTS vendors CASCADE")
    exec(
        """
        CREATE TABLE IF NOT EXISTS vendors (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            tenant_id UUID NOT NULL,
            name VARCHAR(255) NOT NULL,
            code VARCHAR(50),
            tax_id VARCHAR(50),
            default_currency VARCHAR(3) NOT NULL DEFAULT 'EUR',
            payment_terms_days INTEGER NOT NULL DEFAULT 30,
            metadata TEXT DEFAULT '{}',
            is_active BOOLEAN NOT NULL DEFAULT true,
            created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
        )
        """.trimIndent()
    )
}
