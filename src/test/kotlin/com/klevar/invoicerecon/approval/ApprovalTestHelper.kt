package com.klevar.invoicerecon.approval

import org.jetbrains.exposed.sql.Transaction

/**
 * Creates approval_requests table using raw DDL.
 *
 * FK constraints are omitted to avoid Exposed 0.56 auto-detecting them
 * from database metadata and generating incorrect INSERT SQL.
 * In production, Flyway V008 creates the real table with FK constraints.
 */
fun Transaction.createApprovalTable() {
    exec("DROP TABLE IF EXISTS approval_requests CASCADE")
    exec(
        """
        CREATE TABLE IF NOT EXISTS approval_requests (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            tenant_id UUID NOT NULL,
            invoice_id UUID NOT NULL,
            discrepancy_id UUID,
            status VARCHAR(20) NOT NULL DEFAULT 'pending'
                CHECK (status IN ('pending', 'approved', 'rejected', 'expired')),
            approval_type VARCHAR(20) NOT NULL
                CHECK (approval_type IN ('auto_approved', 'standard', 'escalated')),
            amount_cents BIGINT NOT NULL,
            currency VARCHAR(3) NOT NULL,
            requested_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            decided_at TIMESTAMPTZ,
            decided_by VARCHAR(255),
            reason TEXT,
            workflow_execution_id VARCHAR(255),
            expires_at TIMESTAMPTZ,
            created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
        )
        """.trimIndent()
    )
}
