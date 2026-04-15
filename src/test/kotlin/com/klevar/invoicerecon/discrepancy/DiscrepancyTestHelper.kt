package com.klevar.invoicerecon.discrepancy

import org.jetbrains.exposed.sql.Transaction

/**
 * Creates discrepancies table using raw DDL.
 *
 * FK constraints are omitted to avoid Exposed 0.56 auto-detecting them
 * from database metadata and generating incorrect INSERT SQL.
 * In production, Flyway V007 creates the real table with FK constraints.
 */
fun Transaction.createDiscrepancyTable() {
    exec("DROP TABLE IF EXISTS discrepancies CASCADE")
    exec(
        """
        CREATE TABLE IF NOT EXISTS discrepancies (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            tenant_id UUID NOT NULL,
            match_result_id UUID,
            invoice_id UUID NOT NULL,
            type VARCHAR(30) NOT NULL
                CHECK (type IN ('quantity_mismatch', 'price_mismatch', 'amount_mismatch',
                                'no_receipt', 'no_po', 'duplicate_invoice', 'overcharge', 'tax_mismatch')),
            severity VARCHAR(10) NOT NULL
                CHECK (severity IN ('low', 'medium', 'high', 'critical')),
            status VARCHAR(20) NOT NULL DEFAULT 'open'
                CHECK (status IN ('open', 'under_review', 'escalated', 'resolved', 'waived')),
            amount_cents BIGINT NOT NULL,
            currency VARCHAR(3) NOT NULL,
            description TEXT NOT NULL,
            resolution_notes TEXT,
            resolved_by VARCHAR(255),
            resolved_at TIMESTAMPTZ,
            created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
        )
        """.trimIndent()
    )
}
