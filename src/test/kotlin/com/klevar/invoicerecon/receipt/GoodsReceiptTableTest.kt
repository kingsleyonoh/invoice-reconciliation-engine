package com.klevar.invoicerecon.receipt

import java.math.BigDecimal
import java.util.UUID

import kotlinx.datetime.LocalDate

import kotlin.test.assertEquals
import kotlin.test.assertNotNull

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
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for GoodsReceiptTable + GoodsReceiptLineTable --
 * Exposed table objects mapping to goods_receipts and goods_receipt_lines DB tables.
 * Verifies field storage, defaults, constraints, and FK relationships.
 */
class GoodsReceiptTableTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private val testPoId = UUID.randomUUID()
    private val testPoLineId = UUID.randomUUID()

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable,
                PurchaseOrderTable, PurchaseOrderLineTable,
                GoodsReceiptTable, GoodsReceiptLineTable,
            )
            GoodsReceiptLineTable.deleteAll()
            GoodsReceiptTable.deleteAll()
            PurchaseOrderLineTable.deleteAll()
            PurchaseOrderTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()

            TenantTable.insert {
                it[id] = testTenantId
                it[name] = "Receipt Test Tenant"
                it[apiKeyHash] = "hash_receipt_table_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "Receipt Test Vendor"
            }
            PurchaseOrderTable.insert {
                it[id] = testPoId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[poNumber] = "PO-RECEIPT-001"
                it[issuedDate] = LocalDate(2026, 4, 1)
                it[totalAmount] = 50000L
            }
            PurchaseOrderLineTable.insert {
                it[id] = testPoLineId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = testPoId
                it[lineNumber] = 1
                it[description] = "Widget A"
                it[quantity] = BigDecimal("10.0000")
                it[unitPrice] = 5000L
                it[lineTotal] = 50000L
            }
        }
    }

    @Nested
    inner class GoodsReceiptInsertAndRead {

        @Test
        fun `inserts goods receipt with all fields and reads back correctly`() {
            val receiptId = UUID.randomUUID()

            transaction {
                GoodsReceiptTable.insert {
                    it[id] = receiptId
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = testPoId
                    it[receiptNumber] = "GR-2026-001"
                    it[receivedDate] = LocalDate(2026, 4, 10)
                    it[receivedBy] = "John Doe"
                    it[notes] = "Received at dock 3"
                    it[metadata] = """{"warehouse": "A"}"""
                }
            }

            val rows = transaction {
                GoodsReceiptTable.selectAll()
                    .where { GoodsReceiptTable.id eq receiptId }
                    .toList()
            }
            assertEquals(1, rows.size)
            val row = rows.first()
            assertEquals(testTenantId, row[GoodsReceiptTable.tenantId])
            assertEquals(testPoId, row[GoodsReceiptTable.purchaseOrderId])
            assertEquals("GR-2026-001", row[GoodsReceiptTable.receiptNumber])
            assertEquals(LocalDate(2026, 4, 10), row[GoodsReceiptTable.receivedDate])
            assertEquals("John Doe", row[GoodsReceiptTable.receivedBy])
            assertEquals("Received at dock 3", row[GoodsReceiptTable.notes])
            assertEquals("""{"warehouse": "A"}""", row[GoodsReceiptTable.metadata])
        }

        @Test
        fun `inserts goods receipt with nullable fields as null`() {
            val receiptId = UUID.randomUUID()

            transaction {
                GoodsReceiptTable.insert {
                    it[id] = receiptId
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = testPoId
                    it[receiptNumber] = "GR-MIN-001"
                    it[receivedDate] = LocalDate(2026, 4, 10)
                }
            }

            val row = transaction {
                GoodsReceiptTable.selectAll()
                    .where { GoodsReceiptTable.id eq receiptId }
                    .single()
            }
            assertEquals(null, row[GoodsReceiptTable.receivedBy])
            assertEquals(null, row[GoodsReceiptTable.notes])
        }

        @Test
        fun `created_at is auto-populated`() {
            val receiptId = UUID.randomUUID()

            transaction {
                GoodsReceiptTable.insert {
                    it[id] = receiptId
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = testPoId
                    it[receiptNumber] = "GR-TS-001"
                    it[receivedDate] = LocalDate(2026, 4, 10)
                }
            }

            val row = transaction {
                GoodsReceiptTable.selectAll()
                    .where { GoodsReceiptTable.id eq receiptId }
                    .single()
            }
            assertNotNull(row[GoodsReceiptTable.createdAt])
        }

        @Test
        fun `defaults metadata to empty JSON object`() {
            val receiptId = UUID.randomUUID()

            transaction {
                GoodsReceiptTable.insert {
                    it[id] = receiptId
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = testPoId
                    it[receiptNumber] = "GR-DEF-META"
                    it[receivedDate] = LocalDate(2026, 4, 10)
                }
            }

            val row = transaction {
                GoodsReceiptTable.selectAll()
                    .where { GoodsReceiptTable.id eq receiptId }
                    .single()
            }
            assertEquals("{}", row[GoodsReceiptTable.metadata])
        }
    }

    @Nested
    inner class GoodsReceiptLineInsertAndRead {

        @Test
        fun `inserts receipt line with all fields and reads back correctly`() {
            val receiptId = UUID.randomUUID()
            val lineId = UUID.randomUUID()

            transaction {
                GoodsReceiptTable.insert {
                    it[id] = receiptId
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = testPoId
                    it[receiptNumber] = "GR-LINE-001"
                    it[receivedDate] = LocalDate(2026, 4, 10)
                }
                GoodsReceiptLineTable.insert {
                    it[id] = lineId
                    it[tenantId] = testTenantId
                    it[goodsReceiptId] = receiptId
                    it[poLineId] = testPoLineId
                    it[quantity] = BigDecimal("8.0000")
                    it[notes] = "Partial delivery"
                }
            }

            val row = transaction {
                GoodsReceiptLineTable.selectAll()
                    .where { GoodsReceiptLineTable.id eq lineId }
                    .single()
            }
            assertEquals(testTenantId, row[GoodsReceiptLineTable.tenantId])
            assertEquals(receiptId, row[GoodsReceiptLineTable.goodsReceiptId])
            assertEquals(testPoLineId, row[GoodsReceiptLineTable.poLineId])
            assertEquals(0, BigDecimal("8.0000").compareTo(row[GoodsReceiptLineTable.quantity]))
            assertEquals("Partial delivery", row[GoodsReceiptLineTable.notes])
        }

        @Test
        fun `receipt line allows null notes`() {
            val receiptId = UUID.randomUUID()
            val lineId = UUID.randomUUID()

            transaction {
                GoodsReceiptTable.insert {
                    it[id] = receiptId
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = testPoId
                    it[receiptNumber] = "GR-LINE-NULL"
                    it[receivedDate] = LocalDate(2026, 4, 10)
                }
                GoodsReceiptLineTable.insert {
                    it[id] = lineId
                    it[tenantId] = testTenantId
                    it[goodsReceiptId] = receiptId
                    it[poLineId] = testPoLineId
                    it[quantity] = BigDecimal("10.0000")
                }
            }

            val row = transaction {
                GoodsReceiptLineTable.selectAll()
                    .where { GoodsReceiptLineTable.id eq lineId }
                    .single()
            }
            assertEquals(null, row[GoodsReceiptLineTable.notes])
        }

        @Test
        fun `multiple lines can be inserted for one receipt`() {
            val receiptId = UUID.randomUUID()
            val poLineId2 = UUID.randomUUID()

            transaction {
                PurchaseOrderLineTable.insert {
                    it[id] = poLineId2
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = testPoId
                    it[lineNumber] = 2
                    it[description] = "Widget B"
                    it[quantity] = BigDecimal("5.0000")
                    it[unitPrice] = 8000L
                    it[lineTotal] = 40000L
                }
                GoodsReceiptTable.insert {
                    it[id] = receiptId
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = testPoId
                    it[receiptNumber] = "GR-MULTI-LINE"
                    it[receivedDate] = LocalDate(2026, 4, 10)
                }
                GoodsReceiptLineTable.insert {
                    it[tenantId] = testTenantId
                    it[goodsReceiptId] = receiptId
                    it[poLineId] = testPoLineId
                    it[quantity] = BigDecimal("10.0000")
                }
                GoodsReceiptLineTable.insert {
                    it[tenantId] = testTenantId
                    it[goodsReceiptId] = receiptId
                    it[poLineId] = poLineId2
                    it[quantity] = BigDecimal("5.0000")
                }
            }

            val lineCount = transaction {
                GoodsReceiptLineTable.selectAll()
                    .where { GoodsReceiptLineTable.goodsReceiptId eq receiptId }
                    .count()
            }
            assertEquals(2, lineCount)
        }
    }

    @Nested
    inner class MultiTenantIsolation {

        @Test
        fun `same receipt_number in different tenants is allowed`() {
            val tenantId2 = UUID.randomUUID()
            val vendorId2 = UUID.randomUUID()
            val poId2 = UUID.randomUUID()

            transaction {
                TenantTable.insert {
                    it[id] = tenantId2
                    it[name] = "Tenant 2"
                    it[apiKeyHash] = "hash_receipt_tenant2_${UUID.randomUUID()}"
                    it[apiKeyPrefix] = "ire_live"
                }
                VendorTable.insert {
                    it[id] = vendorId2
                    it[tenantId] = tenantId2
                    it[name] = "Tenant 2 Vendor"
                }
                PurchaseOrderTable.insert {
                    it[id] = poId2
                    it[tenantId] = tenantId2
                    it[vendorId] = vendorId2
                    it[poNumber] = "PO-T2-001"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[totalAmount] = 10000L
                }
            }

            transaction {
                GoodsReceiptTable.insert {
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = testPoId
                    it[receiptNumber] = "GR-SHARED"
                    it[receivedDate] = LocalDate(2026, 4, 10)
                }
                GoodsReceiptTable.insert {
                    it[tenantId] = tenantId2
                    it[purchaseOrderId] = poId2
                    it[receiptNumber] = "GR-SHARED"
                    it[receivedDate] = LocalDate(2026, 4, 10)
                }
            }

            val count = transaction {
                GoodsReceiptTable.selectAll()
                    .where { GoodsReceiptTable.receiptNumber eq "GR-SHARED" }
                    .count()
            }
            assertEquals(2, count)
        }
    }
}
