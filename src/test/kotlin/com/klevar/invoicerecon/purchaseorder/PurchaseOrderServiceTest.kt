package com.klevar.invoicerecon.purchaseorder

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
 * Tests for PurchaseOrderService -- CRUD operations, line management,
 * cursor-based pagination, and tenant isolation.
 */
class PurchaseOrderServiceTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val tenantId2 = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val vendorId2 = UUID.randomUUID()
    private lateinit var service: PurchaseOrderService

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable,
                PurchaseOrderTable, PurchaseOrderLineTable,
                AuditLogTable,
            )
            AuditLogTable.deleteAll()
            PurchaseOrderLineTable.deleteAll()
            PurchaseOrderTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "Test Tenant"
                it[TenantTable.apiKeyHash] = "hash_po_svc_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            TenantTable.insert {
                it[TenantTable.id] = tenantId2
                it[TenantTable.name] = "Other Tenant"
                it[TenantTable.apiKeyHash] = "hash_po_svc_other_${UUID.randomUUID()}"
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
        service = PurchaseOrderService()
    }

    private fun makeRequest(
        vendorId: UUID = this.vendorId,
        poNumber: String = "PO-${UUID.randomUUID().toString().take(8)}",
        issuedDate: String = "2026-04-01",
        expectedDate: String? = "2026-05-01",
        currency: String? = null,
        totalAmount: Long? = null,
        notes: String? = null,
        metadata: String? = null,
        lines: List<PurchaseOrderLineRequest> = listOf(
            PurchaseOrderLineRequest(
                lineNumber = 1,
                description = "Widget A",
                quantity = "10.0000",
                unitPrice = 5000L,
                itemCode = "ITEM-A",
            ),
        ),
    ): CreatePurchaseOrderRequest = CreatePurchaseOrderRequest(
        vendorId = vendorId.toString(),
        poNumber = poNumber,
        issuedDate = issuedDate,
        expectedDate = expectedDate,
        currency = currency,
        totalAmount = totalAmount,
        notes = notes,
        metadata = metadata,
        lines = lines,
    )

    @Nested
    inner class Create {

        @Test
        fun `creates PO with lines and auto-calculates totals`() = runTest {
            val request = makeRequest(
                poNumber = "PO-CREATE-001",
                lines = listOf(
                    PurchaseOrderLineRequest(
                        lineNumber = 1,
                        description = "Widget A",
                        quantity = "10.0000",
                        unitPrice = 5000L,
                        itemCode = "ITEM-A",
                    ),
                    PurchaseOrderLineRequest(
                        lineNumber = 2,
                        description = "Widget B",
                        quantity = "5.0000",
                        unitPrice = 8000L,
                        itemCode = "ITEM-B",
                    ),
                ),
            )

            val po = service.create(tenantId, request)

            assertNotNull(po.id)
            assertEquals("PO-CREATE-001", po.poNumber)
            assertEquals("open", po.status)
            assertEquals(vendorId.toString(), po.vendorId)
            assertEquals("2026-04-01", po.issuedDate)
            assertEquals("2026-05-01", po.expectedDate)
            // total = 10*5000 + 5*8000 = 50000 + 40000 = 90000
            assertEquals(90000L, po.totalAmount)
            assertEquals(2, po.lines.size)

            val line1 = po.lines.first { it.lineNumber == 1 }
            assertEquals("ITEM-A", line1.itemCode)
            assertEquals("Widget A", line1.description)
            assertEquals("10.0000", line1.quantity)
            assertEquals(5000L, line1.unitPrice)
            assertEquals(50000L, line1.lineTotal)

            val line2 = po.lines.first { it.lineNumber == 2 }
            assertEquals("ITEM-B", line2.itemCode)
            assertEquals("Widget B", line2.description)
            assertEquals("5.0000", line2.quantity)
            assertEquals(8000L, line2.unitPrice)
            assertEquals(40000L, line2.lineTotal)
        }

        @Test
        fun `creates PO with explicit totalAmount matching line totals`() = runTest {
            val request = makeRequest(
                poNumber = "PO-EXPLICIT-TOTAL",
                totalAmount = 50000L,
                lines = listOf(
                    PurchaseOrderLineRequest(
                        lineNumber = 1,
                        description = "Widget",
                        quantity = "10.0000",
                        unitPrice = 5000L,
                    ),
                ),
            )

            val po = service.create(tenantId, request)
            assertEquals(50000L, po.totalAmount)
        }

        @Test
        fun `rejects PO with mismatched totalAmount vs line totals`() = runTest {
            val request = makeRequest(
                poNumber = "PO-MISMATCH",
                totalAmount = 99999L,
                lines = listOf(
                    PurchaseOrderLineRequest(
                        lineNumber = 1,
                        description = "Widget",
                        quantity = "10.0000",
                        unitPrice = 5000L,
                    ),
                ),
            )

            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, request)
            }
            assertTrue(exception.message!!.contains("total"))
        }

        @Test
        fun `rejects PO with non-existent vendor`() = runTest {
            val request = makeRequest(
                vendorId = UUID.randomUUID(),
                poNumber = "PO-NO-VENDOR",
            )

            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, request)
            }
            assertTrue(exception.message!!.contains("vendor", ignoreCase = true))
        }

        @Test
        fun `rejects PO with vendor from different tenant`() = runTest {
            val request = makeRequest(
                vendorId = vendorId2,
                poNumber = "PO-WRONG-TENANT-VENDOR",
            )

            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, request)
            }
            assertTrue(exception.message!!.contains("vendor", ignoreCase = true))
        }

        @Test
        fun `rejects PO with blank po_number`() = runTest {
            val request = makeRequest(poNumber = "  ")

            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, request)
            }
            assertTrue(exception.message!!.contains("PO number", ignoreCase = true))
        }

        @Test
        fun `rejects PO with empty lines`() = runTest {
            val request = makeRequest(
                poNumber = "PO-NO-LINES",
                lines = emptyList(),
            )

            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, request)
            }
            assertTrue(exception.message!!.contains("line", ignoreCase = true))
        }

        @Test
        fun `creates PO with defaults for currency and metadata`() = runTest {
            val request = makeRequest(poNumber = "PO-DEFAULTS")

            val po = service.create(tenantId, request)

            assertEquals("EUR", po.currency)
            assertEquals("{}", po.metadata)
        }

        @Test
        fun `create writes audit log entry`() = runTest {
            val request = makeRequest(poNumber = "PO-AUDIT-001")
            val po = service.create(tenantId, request)

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq UUID.fromString(po.id) }
                    .count()
            }
            assertEquals(1, auditCount)
        }
    }

    @Nested
    inner class GetById {

        @Test
        fun `returns PO with lines when found`() = runTest {
            val created = service.create(tenantId, makeRequest(poNumber = "PO-FIND-001"))

            val found = service.getById(tenantId, UUID.fromString(created.id))

            assertNotNull(found)
            assertEquals(created.id, found.id)
            assertEquals("PO-FIND-001", found.poNumber)
            assertEquals(1, found.lines.size)
        }

        @Test
        fun `returns null when PO does not exist`() = runTest {
            val found = service.getById(tenantId, UUID.randomUUID())
            assertNull(found)
        }

        @Test
        fun `returns null for PO belonging to different tenant`() = runTest {
            val created = service.create(tenantId, makeRequest(poNumber = "PO-ISO-001"))

            val found = service.getById(tenantId2, UUID.fromString(created.id))
            assertNull(found, "Tenant isolation: PO should not be visible to other tenant")
        }
    }

    @Nested
    inner class Update {

        @Test
        fun `updates PO header fields`() = runTest {
            val created = service.create(tenantId, makeRequest(
                poNumber = "PO-UPD-001",
                notes = "Original notes",
            ))

            val updated = service.update(
                tenantId,
                UUID.fromString(created.id),
                UpdatePurchaseOrderRequest(
                    status = "closed",
                    notes = "Updated notes",
                    expectedDate = "2026-06-01",
                ),
            )

            assertNotNull(updated)
            assertEquals("closed", updated.status)
            assertEquals("Updated notes", updated.notes)
            assertEquals("2026-06-01", updated.expectedDate)
            // PO number should not change
            assertEquals("PO-UPD-001", updated.poNumber)
        }

        @Test
        fun `returns null when updating non-existent PO`() = runTest {
            val updated = service.update(
                tenantId,
                UUID.randomUUID(),
                UpdatePurchaseOrderRequest(status = "closed"),
            )
            assertNull(updated)
        }

        @Test
        fun `returns null when updating PO from different tenant`() = runTest {
            val created = service.create(tenantId, makeRequest(poNumber = "PO-ISO-UPD"))

            val updated = service.update(
                tenantId2,
                UUID.fromString(created.id),
                UpdatePurchaseOrderRequest(status = "closed"),
            )
            assertNull(updated, "Tenant isolation: cannot update another tenant's PO")
        }

        @Test
        fun `partial update only modifies specified fields`() = runTest {
            val created = service.create(tenantId, makeRequest(
                poNumber = "PO-PARTIAL",
                notes = "Keep this",
            ))

            val updated = service.update(
                tenantId,
                UUID.fromString(created.id),
                UpdatePurchaseOrderRequest(status = "partially_received"),
            )

            assertNotNull(updated)
            assertEquals("partially_received", updated.status)
            assertEquals("Keep this", updated.notes)
        }

        @Test
        fun `update writes audit log entry`() = runTest {
            val created = service.create(tenantId, makeRequest(poNumber = "PO-AUDIT-UPD"))

            service.update(
                tenantId,
                UUID.fromString(created.id),
                UpdatePurchaseOrderRequest(status = "closed"),
            )

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq UUID.fromString(created.id) }
                    .count()
            }
            // 1 for create + 1 for update
            assertEquals(2, auditCount)
        }
    }

    @Nested
    inner class ListPurchaseOrders {

        @Test
        fun `lists POs for tenant`() = runTest {
            service.create(tenantId, makeRequest(poNumber = "PO-LIST-A"))
            service.create(tenantId, makeRequest(poNumber = "PO-LIST-B"))

            val result = service.list(tenantId)

            assertEquals(2, result.items.size)
        }

        @Test
        fun `does not include other tenant POs`() = runTest {
            service.create(tenantId, makeRequest(poNumber = "PO-MINE"))

            // Create a vendor for tenantId2 and a PO
            transaction {
                exec(
                    "INSERT INTO vendors (id, tenant_id, name, code, created_at, updated_at) VALUES " +
                        "('${UUID.randomUUID()}', '$tenantId2', 'Tenant2 Vendor 2', 'T2V2', now(), now())"
                )
            }
            // We already have vendorId2 for tenantId2
            service.create(tenantId2, makeRequest(
                vendorId = vendorId2,
                poNumber = "PO-THEIRS",
            ))

            val result = service.list(tenantId)
            assertEquals(1, result.items.size)
            assertEquals("PO-MINE", result.items.first().poNumber)
        }

        @Test
        fun `filters by vendor_id`() = runTest {
            val vendorId3 = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO vendors (id, tenant_id, name, created_at, updated_at) VALUES " +
                        "('$vendorId3', '$tenantId', 'Second Vendor', now(), now())"
                )
            }

            service.create(tenantId, makeRequest(vendorId = vendorId, poNumber = "PO-V1"))
            service.create(tenantId, makeRequest(vendorId = vendorId3, poNumber = "PO-V2"))

            val result = service.list(tenantId, vendorId = vendorId)
            assertEquals(1, result.items.size)
            assertEquals("PO-V1", result.items.first().poNumber)
        }

        @Test
        fun `filters by status`() = runTest {
            val po1 = service.create(tenantId, makeRequest(poNumber = "PO-OPEN"))
            service.create(tenantId, makeRequest(poNumber = "PO-CLOSED-FILTER"))
            service.update(
                tenantId,
                UUID.fromString(service.list(tenantId).items
                    .first { it.poNumber == "PO-CLOSED-FILTER" }.id),
                UpdatePurchaseOrderRequest(status = "closed"),
            )

            val result = service.list(tenantId, status = "open")
            assertEquals(1, result.items.size)
            assertEquals("PO-OPEN", result.items.first().poNumber)
        }

        @Test
        fun `respects page size parameter`() = runTest {
            repeat(5) { i ->
                service.create(tenantId, makeRequest(poNumber = "PO-PAGE-$i"))
            }

            val result = service.list(tenantId, pageSize = 3)

            assertEquals(3, result.items.size)
            assertTrue(result.hasMore)
            assertNotNull(result.nextCursor)
        }

        @Test
        fun `cursor-based pagination returns next page`() = runTest {
            repeat(5) { i ->
                service.create(tenantId, makeRequest(poNumber = "PO-CURSOR-$i"))
            }

            val page1 = service.list(tenantId, pageSize = 3)
            assertEquals(3, page1.items.size)
            assertTrue(page1.hasMore)

            val page2 = service.list(tenantId, cursor = page1.nextCursor, pageSize = 3)
            assertEquals(2, page2.items.size)
            assertTrue(!page2.hasMore)
            assertNull(page2.nextCursor)
        }
    }
}
