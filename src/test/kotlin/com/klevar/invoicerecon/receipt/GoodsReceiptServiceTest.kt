package com.klevar.invoicerecon.receipt

import java.math.BigDecimal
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
import kotlinx.datetime.LocalDate

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderService
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderStatus
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for GoodsReceiptService -- CRUD operations, PO line received_qty
 * updates, PO status auto-transitions, pagination, and tenant isolation.
 */
class GoodsReceiptServiceTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val tenantId2 = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val poId = UUID.randomUUID()
    private val poLineId1 = UUID.randomUUID()
    private val poLineId2 = UUID.randomUUID()
    private lateinit var service: GoodsReceiptService
    private lateinit var poService: PurchaseOrderService

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable,
                PurchaseOrderTable, PurchaseOrderLineTable,
                GoodsReceiptTable, GoodsReceiptLineTable,
                AuditLogTable,
            )
            AuditLogTable.deleteAll()
            GoodsReceiptLineTable.deleteAll()
            GoodsReceiptTable.deleteAll()
            PurchaseOrderLineTable.deleteAll()
            PurchaseOrderTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()

            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "Receipt Svc Tenant"
                it[TenantTable.apiKeyHash] = "hash_receipt_svc_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            TenantTable.insert {
                it[TenantTable.id] = tenantId2
                it[TenantTable.name] = "Other Tenant"
                it[TenantTable.apiKeyHash] = "hash_receipt_svc2_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = vendorId
                it[tenantId] = this@GoodsReceiptServiceTest.tenantId
                it[name] = "Receipt Svc Vendor"
            }

            // Create PO with 2 lines: line1 qty=10, line2 qty=5
            PurchaseOrderTable.insert {
                it[id] = poId
                it[tenantId] = this@GoodsReceiptServiceTest.tenantId
                it[vendorId] = this@GoodsReceiptServiceTest.vendorId
                it[poNumber] = "PO-RCV-001"
                it[issuedDate] = LocalDate(2026, 4, 1)
                it[totalAmount] = 90000L
                it[status] = PurchaseOrderStatus.OPEN
            }
            PurchaseOrderLineTable.insert {
                it[id] = poLineId1
                it[tenantId] = this@GoodsReceiptServiceTest.tenantId
                it[purchaseOrderId] = poId
                it[lineNumber] = 1
                it[description] = "Widget A"
                it[quantity] = BigDecimal("10.0000")
                it[unitPrice] = 5000L
                it[lineTotal] = 50000L
                it[receivedQty] = BigDecimal("0.0000")
            }
            PurchaseOrderLineTable.insert {
                it[id] = poLineId2
                it[tenantId] = this@GoodsReceiptServiceTest.tenantId
                it[purchaseOrderId] = poId
                it[lineNumber] = 2
                it[description] = "Widget B"
                it[quantity] = BigDecimal("5.0000")
                it[unitPrice] = 8000L
                it[lineTotal] = 40000L
                it[receivedQty] = BigDecimal("0.0000")
            }
        }
        service = GoodsReceiptService()
        poService = PurchaseOrderService()
    }

    private fun makeRequest(
        poId: UUID = this.poId,
        receiptNumber: String = "GR-${UUID.randomUUID().toString().take(8)}",
        receivedDate: String = "2026-04-10",
        receivedBy: String? = "John Doe",
        notes: String? = null,
        lines: List<GoodsReceiptLineRequest> = listOf(
            GoodsReceiptLineRequest(
                poLineId = poLineId1.toString(),
                quantity = "5.0000",
            ),
        ),
    ): CreateGoodsReceiptRequest = CreateGoodsReceiptRequest(
        purchaseOrderId = poId.toString(),
        receiptNumber = receiptNumber,
        receivedDate = receivedDate,
        receivedBy = receivedBy,
        notes = notes,
        lines = lines,
    )

    @Nested
    inner class Create {

        @Test
        fun `creates receipt with lines`() = runTest {
            val request = makeRequest(receiptNumber = "GR-CREATE-001")
            val receipt = service.create(tenantId, request)

            assertNotNull(receipt.id)
            assertEquals("GR-CREATE-001", receipt.receiptNumber)
            assertEquals(poId.toString(), receipt.purchaseOrderId)
            assertEquals("2026-04-10", receipt.receivedDate)
            assertEquals("John Doe", receipt.receivedBy)
            assertEquals(1, receipt.lines.size)
        }

        @Test
        fun `updates PO line received_qty after creation`() = runTest {
            service.create(tenantId, makeRequest(
                receiptNumber = "GR-QTY-001",
                lines = listOf(
                    GoodsReceiptLineRequest(
                        poLineId = poLineId1.toString(),
                        quantity = "5.0000",
                    ),
                ),
            ))

            val po = poService.getById(tenantId, poId)!!
            val line = po.lines.first { it.id == poLineId1.toString() }
            assertEquals("5.0000", line.receivedQty)
        }

        @Test
        fun `sets PO status to partially_received when some lines received`() = runTest {
            service.create(tenantId, makeRequest(
                receiptNumber = "GR-PARTIAL-001",
                lines = listOf(
                    GoodsReceiptLineRequest(
                        poLineId = poLineId1.toString(),
                        quantity = "5.0000",
                    ),
                ),
            ))

            val po = poService.getById(tenantId, poId)!!
            assertEquals(PurchaseOrderStatus.PARTIALLY_RECEIVED, po.status)
        }

        @Test
        fun `sets PO status to fully_received when all lines fully received`() = runTest {
            service.create(tenantId, makeRequest(
                receiptNumber = "GR-FULL-001",
                lines = listOf(
                    GoodsReceiptLineRequest(
                        poLineId = poLineId1.toString(),
                        quantity = "10.0000",
                    ),
                    GoodsReceiptLineRequest(
                        poLineId = poLineId2.toString(),
                        quantity = "5.0000",
                    ),
                ),
            ))

            val po = poService.getById(tenantId, poId)!!
            assertEquals(PurchaseOrderStatus.FULLY_RECEIVED, po.status)
        }

        @Test
        fun `accumulates received_qty across multiple receipts`() = runTest {
            service.create(tenantId, makeRequest(
                receiptNumber = "GR-ACC-001",
                lines = listOf(
                    GoodsReceiptLineRequest(
                        poLineId = poLineId1.toString(),
                        quantity = "3.0000",
                    ),
                ),
            ))

            service.create(tenantId, makeRequest(
                receiptNumber = "GR-ACC-002",
                lines = listOf(
                    GoodsReceiptLineRequest(
                        poLineId = poLineId1.toString(),
                        quantity = "7.0000",
                    ),
                    GoodsReceiptLineRequest(
                        poLineId = poLineId2.toString(),
                        quantity = "5.0000",
                    ),
                ),
            ))

            val po = poService.getById(tenantId, poId)!!
            val line1 = po.lines.first { it.id == poLineId1.toString() }
            val line2 = po.lines.first { it.id == poLineId2.toString() }
            assertEquals("10.0000", line1.receivedQty)
            assertEquals("5.0000", line2.receivedQty)
            assertEquals(PurchaseOrderStatus.FULLY_RECEIVED, po.status)
        }

        @Test
        fun `rejects receipt with blank receipt_number`() = runTest {
            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, makeRequest(receiptNumber = "  "))
            }
            assertTrue(exception.message!!.contains("receipt number", ignoreCase = true))
        }

        @Test
        fun `rejects receipt with empty lines`() = runTest {
            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, makeRequest(
                    receiptNumber = "GR-NO-LINES",
                    lines = emptyList(),
                ))
            }
            assertTrue(exception.message!!.contains("line", ignoreCase = true))
        }

        @Test
        fun `rejects receipt for non-existent PO`() = runTest {
            val exception = assertFailsWith<IllegalArgumentException> {
                service.create(tenantId, makeRequest(
                    poId = UUID.randomUUID(),
                    receiptNumber = "GR-NO-PO",
                ))
            }
            assertTrue(exception.message!!.contains("purchase order", ignoreCase = true))
        }

        @Test
        fun `writes audit log entry on creation`() = runTest {
            val receipt = service.create(tenantId, makeRequest(receiptNumber = "GR-AUDIT-001"))

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq UUID.fromString(receipt.id) }
                    .count()
            }
            assertEquals(1, auditCount)
        }
    }

    @Nested
    inner class GetById {

        @Test
        fun `returns receipt with lines when found`() = runTest {
            val created = service.create(tenantId, makeRequest(receiptNumber = "GR-FIND-001"))

            val found = service.getById(tenantId, UUID.fromString(created.id))

            assertNotNull(found)
            assertEquals(created.id, found.id)
            assertEquals("GR-FIND-001", found.receiptNumber)
            assertEquals(1, found.lines.size)
        }

        @Test
        fun `returns null when receipt does not exist`() = runTest {
            val found = service.getById(tenantId, UUID.randomUUID())
            assertNull(found)
        }

        @Test
        fun `returns null for receipt belonging to different tenant`() = runTest {
            val created = service.create(tenantId, makeRequest(receiptNumber = "GR-ISO-001"))
            val found = service.getById(tenantId2, UUID.fromString(created.id))
            assertNull(found, "Tenant isolation: receipt should not be visible to other tenant")
        }
    }

    @Nested
    inner class ListReceipts {

        @Test
        fun `lists receipts for tenant`() = runTest {
            service.create(tenantId, makeRequest(receiptNumber = "GR-LIST-A"))
            service.create(tenantId, makeRequest(receiptNumber = "GR-LIST-B"))

            val result = service.list(tenantId)

            assertEquals(2, result.items.size)
        }

        @Test
        fun `filters by PO id`() = runTest {
            // Create a second PO for the same tenant
            val poId2 = UUID.randomUUID()
            val poLineId3 = UUID.randomUUID()
            transaction {
                PurchaseOrderTable.insert {
                    it[id] = poId2
                    it[tenantId] = this@GoodsReceiptServiceTest.tenantId
                    it[vendorId] = this@GoodsReceiptServiceTest.vendorId
                    it[poNumber] = "PO-RCV-002"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[totalAmount] = 10000L
                }
                PurchaseOrderLineTable.insert {
                    it[id] = poLineId3
                    it[tenantId] = this@GoodsReceiptServiceTest.tenantId
                    it[purchaseOrderId] = poId2
                    it[lineNumber] = 1
                    it[description] = "Widget C"
                    it[quantity] = BigDecimal("10.0000")
                    it[unitPrice] = 1000L
                    it[lineTotal] = 10000L
                }
            }

            service.create(tenantId, makeRequest(
                poId = poId,
                receiptNumber = "GR-FILT-PO1",
            ))
            service.create(tenantId, makeRequest(
                poId = poId2,
                receiptNumber = "GR-FILT-PO2",
                lines = listOf(
                    GoodsReceiptLineRequest(
                        poLineId = poLineId3.toString(),
                        quantity = "5.0000",
                    ),
                ),
            ))

            val result = service.list(tenantId, poId = poId)
            assertEquals(1, result.items.size)
            assertEquals("GR-FILT-PO1", result.items.first().receiptNumber)
        }

        @Test
        fun `respects page size`() = runTest {
            repeat(5) { i ->
                service.create(tenantId, makeRequest(receiptNumber = "GR-PAGE-$i"))
            }

            val result = service.list(tenantId, pageSize = 3)

            assertEquals(3, result.items.size)
            assertTrue(result.hasMore)
            assertNotNull(result.nextCursor)
        }

        @Test
        fun `cursor-based pagination returns next page`() = runTest {
            repeat(5) { i ->
                service.create(tenantId, makeRequest(receiptNumber = "GR-CURSOR-$i"))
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
        fun `does not include other tenant receipts`() = runTest {
            service.create(tenantId, makeRequest(receiptNumber = "GR-MINE"))

            val result = service.list(tenantId2)
            assertEquals(0, result.items.size)
        }
    }
}
