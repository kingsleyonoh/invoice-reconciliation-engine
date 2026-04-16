package com.klevar.invoicerecon.invoice

import org.jetbrains.exposed.sql.Transaction

/**
 * Creates invoice and invoice_lines tables using raw DDL.
 *
 * FK constraints are omitted to avoid Exposed 0.56 auto-detecting them
 * from database metadata and generating incorrect INSERT SQL
 * (self-referencing column defaults like `invoices.tenant_id`).
 * In production, Flyway V005 creates the real tables with FK constraints.
 */
fun Transaction.createInvoiceTables() {
    exec("DROP TABLE IF EXISTS invoice_lines CASCADE")
    exec("DROP TABLE IF EXISTS invoices CASCADE")
    exec(
        """
        CREATE TABLE IF NOT EXISTS invoices (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            tenant_id UUID NOT NULL,
            vendor_id UUID NOT NULL,
            invoice_number VARCHAR(100) NOT NULL,
            status VARCHAR(20) NOT NULL DEFAULT 'pending',
            invoice_date DATE NOT NULL,
            due_date DATE,
            currency VARCHAR(3) NOT NULL DEFAULT 'EUR',
            subtotal BIGINT NOT NULL,
            tax_amount BIGINT NOT NULL DEFAULT 0,
            total_amount BIGINT NOT NULL,
            po_reference VARCHAR(100),
            source VARCHAR(20) NOT NULL DEFAULT 'api',
            match_confidence NUMERIC(4,3),
            raw_payload TEXT,
            metadata TEXT DEFAULT '{}',
            created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            UNIQUE (tenant_id, vendor_id, invoice_number)
        )
        """.trimIndent()
    )
    exec(
        """
        CREATE TABLE IF NOT EXISTS invoice_lines (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            tenant_id UUID NOT NULL,
            invoice_id UUID NOT NULL,
            line_number INTEGER NOT NULL,
            item_code VARCHAR(100),
            description VARCHAR(500) NOT NULL,
            quantity NUMERIC(12,4) NOT NULL,
            unit_price BIGINT NOT NULL,
            line_total BIGINT NOT NULL,
            po_line_reference VARCHAR(100),
            created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            UNIQUE (tenant_id, invoice_id, line_number)
        )
        """.trimIndent()
    )
}
