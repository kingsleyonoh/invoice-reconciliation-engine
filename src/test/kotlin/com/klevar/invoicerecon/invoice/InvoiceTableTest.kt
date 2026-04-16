package com.klevar.invoicerecon.invoice

import java.math.BigDecimal
import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for InvoiceTable + InvoiceLineTable Exposed table definitions.
 * Validates column mapping, defaults, constraints, and ResultRow mapping.
 *
 * Uses raw SQL for inserts to work around Exposed 0.56 FK auto-detection
 * that generates self-referencing column defaults in INSERT SQL.
 * The Exposed DSL insert path is tested via InvoiceServiceTest.
 */
class InvoiceTableTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable, VendorTable)
            createInvoiceTables()
            exec("DELETE FROM invoice_lines")
            exec("DELETE FROM invoices")
            VendorTable.deleteAll()
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "Invoice Table Test Tenant"
                it[TenantTable.apiKeyHash] = "hash_inv_tbl_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            exec(
                "INSERT INTO vendors (id, tenant_id, name, created_at, updated_at) VALUES " +
                    "('$vendorId', '$tenantId', 'Invoice Table Test Vendor', now(), now())"
            )
        }
    }

    /** Helper to insert an invoice via raw SQL and return its id. */
    private fun insertInvoiceRaw(
        invoiceId: UUID,
        invoiceNumber: String = "INV-001",
        status: String = "pending",
        invoiceDate: String = "2026-04-01",
        dueDate: String? = "2026-05-01",
        currency: String = "EUR",
        subtotal: Long = 10000L,
        taxAmount: Long = 1000L,
        totalAmount: Long = 11000L,
        poReference: String? = null,
        source: String = "api",
        matchConfidence: String? = null,
    ) {
        val dueDateSql = dueDate?.let { "'$it'" } ?: "NULL"
        val poRefSql = poReference?.let { "'$it'" } ?: "NULL"
        val mcSql = matchConfidence ?: "NULL"
        transaction {
            exec(
                """
                INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, status,
                    invoice_date, due_date, currency, subtotal, tax_amount, total_amount,
                    po_reference, source, match_confidence, created_at, updated_at)
                VALUES ('$invoiceId', '$tenantId', '$vendorId', '$invoiceNumber', '$status',
                    '$invoiceDate', $dueDateSql, '$currency', $subtotal, $taxAmount, $totalAmount,
                    $poRefSql, '$source', $mcSql, now(), now())
                """.trimIndent()
            )
        }
    }

    @Nested
    inner class InvoiceTableColumns {

        @Test
        fun `inserts invoice with all fields and reads back correctly`() {
            val invoiceId = UUID.randomUUID()
            insertInvoiceRaw(
                invoiceId = invoiceId,
                invoiceNumber = "INV-001",
                status = "pending",
                invoiceDate = "2026-04-01",
                dueDate = "2026-05-01",
                currency = "USD",
                subtotal = 10000L,
                taxAmount = 1000L,
                totalAmount = 11000L,
                poReference = "PO-001",
                source = "api",
            )

            transaction {
                val row = InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq invoiceId }
                    .single()

                assertEquals(invoiceId, row[InvoiceTable.id])
                assertEquals(tenantId, row[InvoiceTable.tenantId])
                assertEquals(vendorId, row[InvoiceTable.vendorId])
                assertEquals("INV-001", row[InvoiceTable.invoiceNumber])
                assertEquals("pending", row[InvoiceTable.status])
                assertEquals("USD", row[InvoiceTable.currency])
                assertEquals(10000L, row[InvoiceTable.subtotal])
                assertEquals(1000L, row[InvoiceTable.taxAmount])
                assertEquals(11000L, row[InvoiceTable.totalAmount])
                assertEquals("PO-001", row[InvoiceTable.poReference])
                assertEquals("api", row[InvoiceTable.sourceType])
                assertNotNull(row[InvoiceTable.createdAt])
                assertNotNull(row[InvoiceTable.updatedAt])
            }
        }

        @Test
        fun `inserts invoice with defaults for optional fields`() {
            val invoiceId = UUID.randomUUID()
            transaction {
                exec(
                    """
                    INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number,
                        invoice_date, subtotal, tax_amount, total_amount, created_at, updated_at)
                    VALUES ('$invoiceId', '$tenantId', '$vendorId', 'INV-DEFAULTS',
                        '2026-04-01', 5000, 0, 5000, now(), now())
                    """.trimIndent()
                )

                val row = InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq invoiceId }
                    .single()

                assertEquals("pending", row[InvoiceTable.status])
                assertEquals("EUR", row[InvoiceTable.currency])
                assertEquals("api", row[InvoiceTable.sourceType])
                assertEquals(null, row[InvoiceTable.dueDate])
                assertEquals(null, row[InvoiceTable.poReference])
                assertEquals(null, row[InvoiceTable.matchConfidence])
                assertEquals(null, row[InvoiceTable.rawPayload])
            }
        }

        @Test
        fun `toInvoice maps ResultRow to Invoice data class`() {
            val invoiceId = UUID.randomUUID()
            insertInvoiceRaw(
                invoiceId = invoiceId,
                invoiceNumber = "INV-MAP",
                status = "matched",
                currency = "GBP",
                subtotal = 20000L,
                taxAmount = 4000L,
                totalAmount = 24000L,
                matchConfidence = "0.950",
            )

            transaction {
                val row = InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq invoiceId }
                    .single()

                val invoice = row.toInvoice()

                assertEquals(invoiceId.toString(), invoice.id)
                assertEquals(tenantId.toString(), invoice.tenantId)
                assertEquals(vendorId.toString(), invoice.vendorId)
                assertEquals("INV-MAP", invoice.invoiceNumber)
                assertEquals("matched", invoice.status)
                assertEquals("2026-04-01", invoice.invoiceDate)
                assertEquals("GBP", invoice.currency)
                assertEquals(20000L, invoice.subtotal)
                assertEquals(4000L, invoice.taxAmount)
                assertEquals(24000L, invoice.totalAmount)
                assertEquals("0.950", invoice.matchConfidence)
            }
        }
    }

    @Nested
    inner class InvoiceLineTableColumns {

        @Test
        fun `inserts invoice line and reads back correctly`() {
            val invoiceId = UUID.randomUUID()
            val lineId = UUID.randomUUID()
            insertInvoiceRaw(invoiceId = invoiceId, invoiceNumber = "INV-LINE-001")

            transaction {
                exec(
                    """
                    INSERT INTO invoice_lines (id, tenant_id, invoice_id, line_number,
                        item_code, description, quantity, unit_price, line_total,
                        po_line_reference, created_at, updated_at)
                    VALUES ('$lineId', '$tenantId', '$invoiceId', 1,
                        'ITEM-X', 'Widget X', 10.0000, 500, 5000,
                        'PO-001-L1', now(), now())
                    """.trimIndent()
                )

                val row = InvoiceLineTable.selectAll()
                    .where { InvoiceLineTable.id eq lineId }
                    .single()

                assertEquals(lineId, row[InvoiceLineTable.id])
                assertEquals(tenantId, row[InvoiceLineTable.tenantId])
                assertEquals(invoiceId, row[InvoiceLineTable.invoiceId])
                assertEquals(1, row[InvoiceLineTable.lineNumber])
                assertEquals("ITEM-X", row[InvoiceLineTable.itemCode])
                assertEquals("Widget X", row[InvoiceLineTable.description])
                assertEquals(BigDecimal("10.0000"), row[InvoiceLineTable.quantity])
                assertEquals(500L, row[InvoiceLineTable.unitPrice])
                assertEquals(5000L, row[InvoiceLineTable.lineTotal])
                assertEquals("PO-001-L1", row[InvoiceLineTable.poLineReference])
            }
        }

        @Test
        fun `toInvoiceLine maps ResultRow to InvoiceLine data class`() {
            val invoiceId = UUID.randomUUID()
            val lineId = UUID.randomUUID()
            insertInvoiceRaw(invoiceId = invoiceId, invoiceNumber = "INV-LINE-MAP")

            transaction {
                exec(
                    """
                    INSERT INTO invoice_lines (id, tenant_id, invoice_id, line_number,
                        item_code, description, quantity, unit_price, line_total,
                        created_at, updated_at)
                    VALUES ('$lineId', '$tenantId', '$invoiceId', 2,
                        'ITEM-Y', 'Widget Y', 5.5000, 1000, 5500,
                        now(), now())
                    """.trimIndent()
                )

                val row = InvoiceLineTable.selectAll()
                    .where { InvoiceLineTable.id eq lineId }
                    .single()

                val line = row.toInvoiceLine()

                assertEquals(lineId.toString(), line.id)
                assertEquals(tenantId.toString(), line.tenantId)
                assertEquals(invoiceId.toString(), line.invoiceId)
                assertEquals(2, line.lineNumber)
                assertEquals("ITEM-Y", line.itemCode)
                assertEquals("Widget Y", line.description)
                assertEquals("5.5000", line.quantity)
                assertEquals(1000L, line.unitPrice)
                assertEquals(5500L, line.lineTotal)
            }
        }
    }

    @Nested
    inner class StatusAndSourceConstants {

        @Test
        fun `InvoiceStatus contains all valid statuses`() {
            val expected = setOf(
                "pending", "processing", "matched", "partial_match",
                "unmatched", "approved", "rejected", "paid"
            )
            assertEquals(expected, InvoiceStatus.ALL)
        }

        @Test
        fun `InvoiceSource contains all valid sources`() {
            val expected = setOf("api", "csv", "quickbooks", "xero", "webhook")
            assertEquals(expected, InvoiceSource.ALL)
        }

        @Test
        fun `InvoiceStatus valid transitions are defined`() {
            assertTrue(InvoiceStatus.isValidTransition("pending", "processing"))
            assertTrue(InvoiceStatus.isValidTransition("matched", "approved"))
            assertTrue(InvoiceStatus.isValidTransition("approved", "paid"))
            assertTrue(!InvoiceStatus.isValidTransition("paid", "pending"))
            assertTrue(!InvoiceStatus.isValidTransition("rejected", "paid"))
        }
    }
}
