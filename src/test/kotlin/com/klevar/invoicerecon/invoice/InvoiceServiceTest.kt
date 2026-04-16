package com.klevar.invoicerecon.invoice

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import kotlinx.coroutines.test.runTest

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for InvoiceService -- CRUD, duplicate detection, amount validation,
 * tenant isolation, cursor pagination, and audit logging.
 */
class InvoiceServiceTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val tenantId2 = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val vendorId2 = UUID.randomUUID()
    private lateinit var service: InvoiceService

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable, VendorTable, AuditLogTable)
            createInvoiceTables()
            exec("DELETE FROM audit_log")
            exec("DELETE FROM invoice_lines")
            exec("DELETE FROM invoices")
            VendorTable.deleteAll()
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "Test Tenant"
                it[TenantTable.apiKeyHash] = "hash_inv_svc_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            TenantTable.insert {
                it[TenantTable.id] = tenantId2
                it[TenantTable.name] = "Other Tenant"
                it[TenantTable.apiKeyHash] = "hash_inv_svc_other_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            exec(
                "INSERT INTO vendors (id, tenant_id, name, created_at, updated_at) VALUES " +
                    "('$vendorId', '$tenantId', 'Test Vendor', now(), now())"
            )
            exec(
                "INSERT INTO vendors (id, tenant_id, name, created_at, updated_at) VALUES " +
                    "('$vendorId2', '$tenantId2', 'Other Vendor', now(), now())"
            )
        }
        service = InvoiceService()
    }

    private fun makeRequest(
        vendorId: UUID = this.vendorId,
        invoiceNumber: String = "INV-${UUID.randomUUID().toString().take(8)}",
        invoiceDate: String = "2026-04-01",
        dueDate: String? = "2026-05-01",
        currency: String? = null,
        subtotal: Long = 10000L,
        taxAmount: Long = 1000L,
        totalAmount: Long = 11000L,
        poReference: String? = null,
        source: String? = null,
        rawPayload: String? = null,
        metadata: String? = null,
        lines: List<InvoiceLineRequest> = listOf(
            InvoiceLineRequest(
                lineNumber = 1,
                itemCode = "ITEM-A",
                description = "Widget A",
                quantity = "10.0000",
                unitPrice = 1100L,
            ),
        ),
    ): CreateInvoiceRequest = CreateInvoiceRequest(
        vendorId = vendorId.toString(),
        invoiceNumber = invoiceNumber,
        invoiceDate = invoiceDate,
        dueDate = dueDate,
        currency = currency,
        subtotal = subtotal,
        taxAmount = taxAmount,
        totalAmount = totalAmount,
        poReference = poReference,
        source = source,
        rawPayload = rawPayload,
        metadata = metadata,
        lines = lines,
    )

    @Nested
    inner class Create {

        @Test
        fun `creates invoice with lines and auto-calculates line totals`() = runTest {
            val request = makeRequest(
                invoiceNumber = "INV-CREATE-001",
                subtotal = 90000L,
                taxAmount = 9000L,
                totalAmount = 99000L,
                lines = listOf(
                    InvoiceLineRequest(
                        lineNumber = 1,
                        itemCode = "ITEM-A",
                        description = "Widget A",
                        quantity = "10.0000",
                        unitPrice = 5000L,
                    ),
                    InvoiceLineRequest(
                        lineNumber = 2,
                        itemCode = "ITEM-B",
                        description = "Widget B",
                        quantity = "5.0000",
                        unitPrice = 8000L,
                    ),
                ),
            )

            val invoice = service.create(tenantId, request)

            assertNotNull(invoice.id)
            assertEquals("INV-CREATE-001", invoice.invoiceNumber)
            assertEquals("pending", invoice.status)
            assertEquals(vendorId.toString(), invoice.vendorId)
            assertEquals("2026-04-01", invoice.invoiceDate)
            assertEquals("2026-05-01", invoice.dueDate)
            assertEquals(90000L, invoice.subtotal)
            assertEquals(9000L, invoice.taxAmount)
            assertEquals(99000L, invoice.totalAmount)
            assertEquals(2, invoice.lines.size)

            val line1 = invoice.lines.first { it.lineNumber == 1 }
            assertEquals("ITEM-A", line1.itemCode)
            assertEquals(5000L, line1.unitPrice)
            // auto-calculated: 10.0000 * 5000 = 50000
            assertEquals(50000L, line1.lineTotal)

            val line2 = invoice.lines.first { it.lineNumber == 2 }
            assertEquals("ITEM-B", line2.itemCode)
            assertEquals(8000L, line2.unitPrice)
            // auto-calculated: 5.0000 * 8000 = 40000
            assertEquals(40000L, line2.lineTotal)
        }

        @Test
        fun `creates invoice with defaults for currency and source`() = runTest {
            val request = makeRequest(invoiceNumber = "INV-DEFAULTS")
            val invoice = service.create(tenantId, request)
            assertEquals("EUR", invoice.currency)
            assertEquals("api", invoice.source)
        }

        @Test
        fun `rejects invoice with non-existent vendor`() = runTest {
            val request = makeRequest(
                vendorId = UUID.randomUUID(),
                invoiceNumber = "INV-NO-VENDOR",
            )
            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, request)
            }
            assertTrue(exception.message!!.contains("vendor", ignoreCase = true))
        }

        @Test
        fun `rejects invoice with vendor from different tenant`() = runTest {
            val request = makeRequest(
                vendorId = vendorId2,
                invoiceNumber = "INV-WRONG-TENANT",
            )
            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, request)
            }
            assertTrue(exception.message!!.contains("vendor", ignoreCase = true))
        }

        @Test
        fun `rejects invoice with blank invoice_number`() = runTest {
            val request = makeRequest(invoiceNumber = "  ")
            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, request)
            }
            assertTrue(exception.message!!.contains("invoice number", ignoreCase = true))
        }

        @Test
        fun `rejects invoice with empty lines`() = runTest {
            val request = makeRequest(invoiceNumber = "INV-NO-LINES", lines = emptyList())
            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, request)
            }
            assertTrue(exception.message!!.contains("line", ignoreCase = true))
        }

        @Test
        fun `writes audit log entry on create`() = runTest {
            val request = makeRequest(invoiceNumber = "INV-AUDIT-001")
            val invoice = service.create(tenantId, request)

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq UUID.fromString(invoice.id) }
                    .count()
            }
            assertEquals(1, auditCount)
        }
    }

    @Nested
    inner class AmountValidation {

        @Test
        fun `rejects when subtotal plus tax differs from total by more than 1 cent`() = runTest {
            val request = makeRequest(
                invoiceNumber = "INV-BAD-TOTAL",
                subtotal = 10000L,
                taxAmount = 1000L,
                totalAmount = 12000L, // expected 11000, off by 1000
            )
            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, request)
            }
            assertTrue(exception.message!!.contains("total", ignoreCase = true))
        }

        @Test
        fun `accepts 1 cent rounding difference and flags in metadata`() = runTest {
            val request = makeRequest(
                invoiceNumber = "INV-ROUND-1CENT",
                subtotal = 10000L,
                taxAmount = 1000L,
                totalAmount = 11001L, // off by 1 cent
                lines = listOf(
                    InvoiceLineRequest(
                        lineNumber = 1,
                        itemCode = "ITEM-A",
                        description = "Widget A",
                        quantity = "1.0000",
                        unitPrice = 11001L,
                    ),
                ),
            )
            val invoice = service.create(tenantId, request)
            assertNotNull(invoice)
            // metadata should contain tax_mismatch flag
            assertTrue(
                invoice.metadata?.contains("tax_mismatch") == true,
                "Expected metadata to contain tax_mismatch flag"
            )
        }

        @Test
        fun `accepts exact total match`() = runTest {
            val request = makeRequest(
                invoiceNumber = "INV-EXACT",
                subtotal = 10000L,
                taxAmount = 1000L,
                totalAmount = 11000L,
            )
            val invoice = service.create(tenantId, request)
            assertNotNull(invoice)
            assertEquals(11000L, invoice.totalAmount)
        }

        @Test
        fun `rejects line where lineTotal differs from qty times price by more than 1 cent`() = runTest {
            val request = makeRequest(
                invoiceNumber = "INV-BAD-LINE",
                subtotal = 10000L,
                taxAmount = 0L,
                totalAmount = 10000L,
                lines = listOf(
                    InvoiceLineRequest(
                        lineNumber = 1,
                        description = "Widget",
                        quantity = "10.0000",
                        unitPrice = 1000L,
                        lineTotal = 15000L, // expected 10000, off by 5000
                    ),
                ),
            )
            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, request)
            }
            assertTrue(exception.message!!.contains("line", ignoreCase = true))
        }

        @Test
        fun `accepts line with 1 cent rounding tolerance`() = runTest {
            // 3.3333 * 3000 = 9999.9 -> 10000 (rounded)
            // but if line_total is 10001, that's 1 cent off from 10000 -> accepted
            val request = makeRequest(
                invoiceNumber = "INV-LINE-ROUND",
                subtotal = 10001L,
                taxAmount = 0L,
                totalAmount = 10001L,
                lines = listOf(
                    InvoiceLineRequest(
                        lineNumber = 1,
                        description = "Widget",
                        quantity = "3.3334",
                        unitPrice = 3000L,
                        lineTotal = 10001L, // 3.3334 * 3000 = 10000.2 -> 10000; diff = 1 cent
                    ),
                ),
            )
            val invoice = service.create(tenantId, request)
            assertNotNull(invoice)
        }
    }

    @Nested
    inner class DuplicateDetection {

        @Test
        fun `rejects duplicate invoice with same tenant+vendor+number`() = runTest {
            val request = makeRequest(invoiceNumber = "INV-DUP-001")
            service.create(tenantId, request)

            val exception = assertFailsWith<DuplicateInvoiceException> {
                service.create(tenantId, request.copy(
                    subtotal = 5000L,
                    taxAmount = 500L,
                    totalAmount = 5500L,
                    lines = listOf(
                        InvoiceLineRequest(
                            lineNumber = 1,
                            description = "Different",
                            quantity = "1.0000",
                            unitPrice = 5500L,
                        ),
                    ),
                ))
            }
            assertNotNull(exception.existingInvoiceId)
        }

        @Test
        fun `allows same invoice number for different vendors`() = runTest {
            val vendor2 = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO vendors (id, tenant_id, name, created_at, updated_at) VALUES " +
                        "('$vendor2', '$tenantId', 'Second Vendor', now(), now())"
                )
            }
            val request1 = makeRequest(vendorId = vendorId, invoiceNumber = "INV-SAME-NUM")
            val request2 = makeRequest(vendorId = vendor2, invoiceNumber = "INV-SAME-NUM")

            service.create(tenantId, request1)
            val invoice2 = service.create(tenantId, request2)
            assertNotNull(invoice2)
        }

        @Test
        fun `allows same invoice number for different tenants`() = runTest {
            val request1 = makeRequest(vendorId = vendorId, invoiceNumber = "INV-CROSS-TENANT")
            service.create(tenantId, request1)

            val request2 = makeRequest(vendorId = vendorId2, invoiceNumber = "INV-CROSS-TENANT")
            val invoice2 = service.create(tenantId2, request2)
            assertNotNull(invoice2)
        }

        @Test
        fun `returns potential duplicate warning for same vendor+amount+date within 7 days`() = runTest {
            val request1 = makeRequest(
                invoiceNumber = "INV-POTDUP-001",
                invoiceDate = "2026-04-01",
                subtotal = 10000L,
                taxAmount = 1000L,
                totalAmount = 11000L,
            )
            service.create(tenantId, request1)

            val request2 = makeRequest(
                invoiceNumber = "INV-POTDUP-002",
                invoiceDate = "2026-04-05", // within 7 days
                subtotal = 10000L,
                taxAmount = 1000L,
                totalAmount = 11000L,
            )
            val invoice2 = service.create(tenantId, request2)
            assertNotNull(invoice2)
            // Should have potential duplicate warning
            assertTrue(
                invoice2.potentialDuplicate != null,
                "Expected potential duplicate warning"
            )
        }
    }

    @Nested
    inner class GetById {

        @Test
        fun `returns invoice with lines when found`() = runTest {
            val created = service.create(tenantId, makeRequest(invoiceNumber = "INV-FIND-001"))
            val found = service.getById(tenantId, UUID.fromString(created.id))

            assertNotNull(found)
            assertEquals(created.id, found.id)
            assertEquals("INV-FIND-001", found.invoiceNumber)
            assertEquals(1, found.lines.size)
        }

        @Test
        fun `returns null when invoice does not exist`() = runTest {
            val found = service.getById(tenantId, UUID.randomUUID())
            assertNull(found)
        }

        @Test
        fun `returns null for invoice belonging to different tenant`() = runTest {
            val created = service.create(tenantId, makeRequest(invoiceNumber = "INV-ISO-001"))
            val found = service.getById(tenantId2, UUID.fromString(created.id))
            assertNull(found, "Tenant isolation: invoice should not be visible to other tenant")
        }
    }

    @Nested
    inner class UpdateStatus {

        @Test
        fun `transitions invoice from pending to processing`() = runTest {
            val created = service.create(tenantId, makeRequest(invoiceNumber = "INV-STATUS-001"))
            val updated = service.updateStatus(
                tenantId, UUID.fromString(created.id), "processing"
            )
            assertEquals("processing", updated.status)
        }

        @Test
        fun `rejects invalid status transition`() = runTest {
            val created = service.create(tenantId, makeRequest(invoiceNumber = "INV-STATUS-BAD"))
            assertFailsWith<IllegalStateException> {
                service.updateStatus(tenantId, UUID.fromString(created.id), "paid")
            }
        }

        @Test
        fun `throws NoSuchElementException for non-existent invoice`() = runTest {
            assertFailsWith<NoSuchElementException> {
                service.updateStatus(tenantId, UUID.randomUUID(), "processing")
            }
        }

        @Test
        fun `writes audit log entry on status change`() = runTest {
            val created = service.create(tenantId, makeRequest(invoiceNumber = "INV-AUDIT-ST"))
            service.updateStatus(tenantId, UUID.fromString(created.id), "processing")

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq UUID.fromString(created.id) }
                    .count()
            }
            // 1 for create + 1 for status change
            assertEquals(2, auditCount)
        }
    }

    @Nested
    inner class ListInvoices {

        @Test
        fun `lists invoices for tenant`() = runTest {
            service.create(tenantId, makeRequest(invoiceNumber = "INV-LIST-A"))
            service.create(tenantId, makeRequest(invoiceNumber = "INV-LIST-B"))

            val result = service.list(tenantId)
            assertEquals(2, result.items.size)
        }

        @Test
        fun `does not include other tenant invoices`() = runTest {
            service.create(tenantId, makeRequest(invoiceNumber = "INV-MINE"))
            service.create(tenantId2, makeRequest(
                vendorId = vendorId2,
                invoiceNumber = "INV-THEIRS",
            ))

            val result = service.list(tenantId)
            assertEquals(1, result.items.size)
            assertEquals("INV-MINE", result.items.first().invoiceNumber)
        }

        @Test
        fun `filters by vendor_id`() = runTest {
            val vendor3 = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO vendors (id, tenant_id, name, created_at, updated_at) VALUES " +
                        "('$vendor3', '$tenantId', 'Third Vendor', now(), now())"
                )
            }

            service.create(tenantId, makeRequest(vendorId = vendorId, invoiceNumber = "INV-V1"))
            service.create(tenantId, makeRequest(vendorId = vendor3, invoiceNumber = "INV-V2"))

            val result = service.list(tenantId, vendorId = vendorId)
            assertEquals(1, result.items.size)
            assertEquals("INV-V1", result.items.first().invoiceNumber)
        }

        @Test
        fun `filters by status`() = runTest {
            val inv1 = service.create(tenantId, makeRequest(invoiceNumber = "INV-OPEN"))
            val inv2 = service.create(tenantId, makeRequest(invoiceNumber = "INV-PROCESSING"))
            service.updateStatus(tenantId, UUID.fromString(inv2.id), "processing")

            val result = service.list(tenantId, status = "pending")
            assertEquals(1, result.items.size)
            assertEquals("INV-OPEN", result.items.first().invoiceNumber)
        }

        @Test
        fun `respects page size parameter`() = runTest {
            repeat(5) { i ->
                service.create(tenantId, makeRequest(invoiceNumber = "INV-PAGE-$i"))
            }

            val result = service.list(tenantId, pageSize = 3)
            assertEquals(3, result.items.size)
            assertTrue(result.hasMore)
            assertNotNull(result.nextCursor)
        }

        @Test
        fun `cursor-based pagination returns next page`() = runTest {
            repeat(5) { i ->
                service.create(tenantId, makeRequest(invoiceNumber = "INV-CURSOR-$i"))
            }

            val page1 = service.list(tenantId, pageSize = 3)
            assertEquals(3, page1.items.size)
            assertTrue(page1.hasMore)

            val page2 = service.list(tenantId, cursor = page1.nextCursor, pageSize = 3)
            assertEquals(2, page2.items.size)
            assertTrue(!page2.hasMore)
            assertNull(page2.nextCursor)
        }

        @Test
        fun `filters by date range`() = runTest {
            service.create(tenantId, makeRequest(
                invoiceNumber = "INV-EARLY",
                invoiceDate = "2026-03-01",
            ))
            service.create(tenantId, makeRequest(
                invoiceNumber = "INV-INRANGE",
                invoiceDate = "2026-04-15",
            ))
            service.create(tenantId, makeRequest(
                invoiceNumber = "INV-LATE",
                invoiceDate = "2026-06-01",
            ))

            val result = service.list(
                tenantId,
                from = "2026-04-01",
                to = "2026-05-01",
            )
            assertEquals(1, result.items.size)
            assertEquals("INV-INRANGE", result.items.first().invoiceNumber)
        }
    }
}
