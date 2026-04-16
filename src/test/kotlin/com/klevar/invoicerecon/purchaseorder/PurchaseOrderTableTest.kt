package com.klevar.invoicerecon.purchaseorder

import java.math.BigDecimal
import java.util.UUID

import kotlinx.datetime.LocalDate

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
 * Tests for PurchaseOrderTable + PurchaseOrderLineTable --
 * Exposed table objects mapping to purchase_orders and purchase_order_lines DB tables.
 * Verifies field storage, defaults, constraints, and FK relationships.
 */
class PurchaseOrderTableTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable, VendorTable, PurchaseOrderTable, PurchaseOrderLineTable)
            PurchaseOrderLineTable.deleteAll()
            PurchaseOrderTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()
            TenantTable.insert {
                it[id] = testTenantId
                it[name] = "PO Test Tenant"
                it[apiKeyHash] = "hash_po_table_test_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "PO Test Vendor"
            }
        }
    }

    @Nested
    inner class PurchaseOrderInsertAndRead {

        @Test
        fun `inserts purchase order with all fields and reads back correctly`() {
            val poId = UUID.randomUUID()

            transaction {
                PurchaseOrderTable.insert {
                    it[id] = poId
                    it[tenantId] = testTenantId
                    it[vendorId] = testVendorId
                    it[poNumber] = "PO-2026-001"
                    it[status] = "open"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[expectedDate] = LocalDate(2026, 5, 1)
                    it[currency] = "USD"
                    it[totalAmount] = 150000L
                    it[notes] = "Test PO notes"
                    it[metadata] = """{"project": "alpha"}"""
                }
            }

            val rows = transaction {
                PurchaseOrderTable.selectAll()
                    .where { PurchaseOrderTable.id eq poId }
                    .toList()
            }
            assertEquals(1, rows.size)
            val row = rows.first()
            assertEquals(testTenantId, row[PurchaseOrderTable.tenantId])
            assertEquals(testVendorId, row[PurchaseOrderTable.vendorId])
            assertEquals("PO-2026-001", row[PurchaseOrderTable.poNumber])
            assertEquals("open", row[PurchaseOrderTable.status])
            assertEquals(LocalDate(2026, 4, 1), row[PurchaseOrderTable.issuedDate])
            assertEquals(LocalDate(2026, 5, 1), row[PurchaseOrderTable.expectedDate])
            assertEquals("USD", row[PurchaseOrderTable.currency])
            assertEquals(150000L, row[PurchaseOrderTable.totalAmount])
            assertEquals("Test PO notes", row[PurchaseOrderTable.notes])
            assertEquals("""{"project": "alpha"}""", row[PurchaseOrderTable.metadata])
        }

        @Test
        fun `inserts purchase order with nullable fields as null`() {
            val poId = UUID.randomUUID()

            transaction {
                PurchaseOrderTable.insert {
                    it[id] = poId
                    it[tenantId] = testTenantId
                    it[vendorId] = testVendorId
                    it[poNumber] = "PO-MIN-001"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[totalAmount] = 50000L
                }
            }

            val row = transaction {
                PurchaseOrderTable.selectAll()
                    .where { PurchaseOrderTable.id eq poId }
                    .single()
            }
            assertEquals(null, row[PurchaseOrderTable.expectedDate])
            assertEquals(null, row[PurchaseOrderTable.notes])
        }
    }

    @Nested
    inner class PurchaseOrderDefaults {

        @Test
        fun `defaults status to open`() {
            val poId = UUID.randomUUID()

            transaction {
                PurchaseOrderTable.insert {
                    it[id] = poId
                    it[tenantId] = testTenantId
                    it[vendorId] = testVendorId
                    it[poNumber] = "PO-DEF-STATUS"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[totalAmount] = 10000L
                }
            }

            val row = transaction {
                PurchaseOrderTable.selectAll()
                    .where { PurchaseOrderTable.id eq poId }
                    .single()
            }
            assertEquals("open", row[PurchaseOrderTable.status])
        }

        @Test
        fun `defaults currency to EUR`() {
            val poId = UUID.randomUUID()

            transaction {
                PurchaseOrderTable.insert {
                    it[id] = poId
                    it[tenantId] = testTenantId
                    it[vendorId] = testVendorId
                    it[poNumber] = "PO-DEF-CURR"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[totalAmount] = 10000L
                }
            }

            val row = transaction {
                PurchaseOrderTable.selectAll()
                    .where { PurchaseOrderTable.id eq poId }
                    .single()
            }
            assertEquals("EUR", row[PurchaseOrderTable.currency])
        }

        @Test
        fun `defaults metadata to empty JSON object`() {
            val poId = UUID.randomUUID()

            transaction {
                PurchaseOrderTable.insert {
                    it[id] = poId
                    it[tenantId] = testTenantId
                    it[vendorId] = testVendorId
                    it[poNumber] = "PO-DEF-META"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[totalAmount] = 10000L
                }
            }

            val row = transaction {
                PurchaseOrderTable.selectAll()
                    .where { PurchaseOrderTable.id eq poId }
                    .single()
            }
            assertEquals("{}", row[PurchaseOrderTable.metadata])
        }

        @Test
        fun `created_at is auto-populated`() {
            val poId = UUID.randomUUID()

            transaction {
                PurchaseOrderTable.insert {
                    it[id] = poId
                    it[tenantId] = testTenantId
                    it[vendorId] = testVendorId
                    it[poNumber] = "PO-TS-001"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[totalAmount] = 10000L
                }
            }

            val row = transaction {
                PurchaseOrderTable.selectAll()
                    .where { PurchaseOrderTable.id eq poId }
                    .single()
            }
            assertNotNull(row[PurchaseOrderTable.createdAt])
        }
    }

    @Nested
    inner class PurchaseOrderLineInsertAndRead {

        @Test
        fun `inserts PO line with all fields and reads back correctly`() {
            val poId = UUID.randomUUID()
            val lineId = UUID.randomUUID()

            transaction {
                PurchaseOrderTable.insert {
                    it[id] = poId
                    it[tenantId] = testTenantId
                    it[vendorId] = testVendorId
                    it[poNumber] = "PO-LINE-001"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[totalAmount] = 50000L
                }
                PurchaseOrderLineTable.insert {
                    it[id] = lineId
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = poId
                    it[lineNumber] = 1
                    it[itemCode] = "ITEM-A"
                    it[description] = "Widget A"
                    it[quantity] = BigDecimal("10.0000")
                    it[unitPrice] = 5000L
                    it[lineTotal] = 50000L
                    it[receivedQty] = BigDecimal("0.0000")
                    it[invoicedQty] = BigDecimal("0.0000")
                }
            }

            val row = transaction {
                PurchaseOrderLineTable.selectAll()
                    .where { PurchaseOrderLineTable.id eq lineId }
                    .single()
            }
            assertEquals(testTenantId, row[PurchaseOrderLineTable.tenantId])
            assertEquals(poId, row[PurchaseOrderLineTable.purchaseOrderId])
            assertEquals(1, row[PurchaseOrderLineTable.lineNumber])
            assertEquals("ITEM-A", row[PurchaseOrderLineTable.itemCode])
            assertEquals("Widget A", row[PurchaseOrderLineTable.description])
            assertEquals(0, BigDecimal("10.0000").compareTo(row[PurchaseOrderLineTable.quantity]))
            assertEquals(5000L, row[PurchaseOrderLineTable.unitPrice])
            assertEquals(50000L, row[PurchaseOrderLineTable.lineTotal])
            assertEquals(0, BigDecimal("0.0000").compareTo(row[PurchaseOrderLineTable.receivedQty]))
            assertEquals(0, BigDecimal("0.0000").compareTo(row[PurchaseOrderLineTable.invoicedQty]))
        }

        @Test
        fun `PO line defaults received_qty and invoiced_qty to zero`() {
            val poId = UUID.randomUUID()
            val lineId = UUID.randomUUID()

            transaction {
                PurchaseOrderTable.insert {
                    it[id] = poId
                    it[tenantId] = testTenantId
                    it[vendorId] = testVendorId
                    it[poNumber] = "PO-LINE-DEF"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[totalAmount] = 10000L
                }
                PurchaseOrderLineTable.insert {
                    it[id] = lineId
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = poId
                    it[lineNumber] = 1
                    it[description] = "Default qty line"
                    it[quantity] = BigDecimal("5.0000")
                    it[unitPrice] = 2000L
                    it[lineTotal] = 10000L
                }
            }

            val row = transaction {
                PurchaseOrderLineTable.selectAll()
                    .where { PurchaseOrderLineTable.id eq lineId }
                    .single()
            }
            assertEquals(0, BigDecimal("0.0000").compareTo(row[PurchaseOrderLineTable.receivedQty]))
            assertEquals(0, BigDecimal("0.0000").compareTo(row[PurchaseOrderLineTable.invoicedQty]))
        }

        @Test
        fun `PO line allows null item_code`() {
            val poId = UUID.randomUUID()
            val lineId = UUID.randomUUID()

            transaction {
                PurchaseOrderTable.insert {
                    it[id] = poId
                    it[tenantId] = testTenantId
                    it[vendorId] = testVendorId
                    it[poNumber] = "PO-LINE-NULLCODE"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[totalAmount] = 10000L
                }
                PurchaseOrderLineTable.insert {
                    it[id] = lineId
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = poId
                    it[lineNumber] = 1
                    it[description] = "No item code"
                    it[quantity] = BigDecimal("1.0000")
                    it[unitPrice] = 10000L
                    it[lineTotal] = 10000L
                }
            }

            val row = transaction {
                PurchaseOrderLineTable.selectAll()
                    .where { PurchaseOrderLineTable.id eq lineId }
                    .single()
            }
            assertEquals(null, row[PurchaseOrderLineTable.itemCode])
        }
    }

    @Nested
    inner class MultiTenantIsolation {

        @Test
        fun `same po_number in different tenants is allowed`() {
            val tenantId2 = UUID.randomUUID()
            val vendorId2 = UUID.randomUUID()
            transaction {
                TenantTable.insert {
                    it[id] = tenantId2
                    it[name] = "Tenant 2"
                    it[apiKeyHash] = "hash_po_tenant2_${UUID.randomUUID()}"
                    it[apiKeyPrefix] = "ire_live"
                }
                VendorTable.insert {
                    it[id] = vendorId2
                    it[tenantId] = tenantId2
                    it[name] = "Tenant 2 Vendor"
                }
            }

            transaction {
                PurchaseOrderTable.insert {
                    it[tenantId] = testTenantId
                    it[vendorId] = testVendorId
                    it[poNumber] = "PO-SHARED"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[totalAmount] = 10000L
                }
                PurchaseOrderTable.insert {
                    it[tenantId] = tenantId2
                    it[vendorId] = vendorId2
                    it[poNumber] = "PO-SHARED"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[totalAmount] = 20000L
                }
            }

            val count = transaction {
                PurchaseOrderTable.selectAll()
                    .where { PurchaseOrderTable.poNumber eq "PO-SHARED" }
                    .count()
            }
            assertEquals(2, count)
        }
    }

    @Nested
    inner class MultipleLines {

        @Test
        fun `multiple lines can be inserted for one PO`() {
            val poId = UUID.randomUUID()

            transaction {
                PurchaseOrderTable.insert {
                    it[id] = poId
                    it[tenantId] = testTenantId
                    it[vendorId] = testVendorId
                    it[poNumber] = "PO-MULTI-LINE"
                    it[issuedDate] = LocalDate(2026, 4, 1)
                    it[totalAmount] = 35000L
                }
                PurchaseOrderLineTable.insert {
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = poId
                    it[lineNumber] = 1
                    it[description] = "Line 1"
                    it[quantity] = BigDecimal("10.0000")
                    it[unitPrice] = 1500L
                    it[lineTotal] = 15000L
                }
                PurchaseOrderLineTable.insert {
                    it[tenantId] = testTenantId
                    it[purchaseOrderId] = poId
                    it[lineNumber] = 2
                    it[description] = "Line 2"
                    it[quantity] = BigDecimal("5.0000")
                    it[unitPrice] = 4000L
                    it[lineTotal] = 20000L
                }
            }

            val lineCount = transaction {
                PurchaseOrderLineTable.selectAll()
                    .where { PurchaseOrderLineTable.purchaseOrderId eq poId }
                    .count()
            }
            assertEquals(2, lineCount)
        }
    }
}
