package com.klevar.invoicerecon.matching

import java.math.BigDecimal
import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.receipt.GoodsReceiptLineTable
import com.klevar.invoicerecon.receipt.GoodsReceiptTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for ReceiptVerifier — Phase 3 receipt verification.
 * Checks receipt existence, quantity comparison, and date validation.
 */
class ReceiptVerifierTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private val testPoId = UUID.randomUUID()
    private val testPoLineId = UUID.randomUUID()
    private lateinit var verifier: ReceiptVerifier

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable, PurchaseOrderTable, PurchaseOrderLineTable,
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
                it[name] = "Test Tenant"
                it[apiKeyHash] = "hash_rcpt_ver_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "Test Vendor"
            }
            PurchaseOrderTable.insert {
                it[id] = testPoId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[poNumber] = "PO-RCPT-001"
                it[issuedDate] = LocalDate(2026, 1, 1)
                it[totalAmount] = 100000L
            }
            PurchaseOrderLineTable.insert {
                it[id] = testPoLineId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = testPoId
                it[lineNumber] = 1
                it[itemCode] = "ITEM-001"
                it[description] = "Widget A"
                it[quantity] = BigDecimal("10.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 100000L
            }
        }
        verifier = ReceiptVerifier()
    }

    /** Insert a receipt + receipt line for the PO line. Returns receipt line id. */
    private fun insertReceipt(
        qty: BigDecimal = BigDecimal("10.0000"),
        receivedDate: LocalDate = LocalDate(2026, 1, 5),
    ): UUID {
        val rId = UUID.randomUUID()
        val rlId = UUID.randomUUID()
        transaction {
            GoodsReceiptTable.insert {
                it[id] = rId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = testPoId
                it[receiptNumber] = "REC-${UUID.randomUUID().toString().take(8)}"
                it[GoodsReceiptTable.receivedDate] = receivedDate
            }
            GoodsReceiptLineTable.insert {
                it[id] = rlId
                it[tenantId] = testTenantId
                it[goodsReceiptId] = rId
                it[poLineId] = testPoLineId
                it[quantity] = qty
            }
        }
        return rlId
    }

    @Nested
    inner class ExactQuantityMatch {

        @Test
        fun `receipt found with exact quantity returns confidence 1_0`() = runTest {
            insertReceipt(qty = BigDecimal("10.0000"))

            val result = verifier.verify(
                tenantId = testTenantId,
                poLineId = testPoLineId,
                invoicedQuantity = BigDecimal("10.0000"),
                invoiceDate = LocalDate(2026, 1, 10),
            )

            assertNotNull(result.receiptLineId)
            assertEquals(1.0, result.quantityConfidence)
            assertTrue(result.dateValid)
            assertEquals(MatchType.THREE_WAY, result.matchType)
        }
    }

    @Nested
    inner class QuantityWithinTolerance {

        @Test
        fun `receipt qty within 5 pct returns confidence 0_90`() = runTest {
            insertReceipt(qty = BigDecimal("10.0000"))

            val result = verifier.verify(
                tenantId = testTenantId,
                poLineId = testPoLineId,
                invoicedQuantity = BigDecimal("10.4000"),
                invoiceDate = LocalDate(2026, 1, 10),
            )

            assertNotNull(result.receiptLineId)
            assertEquals(0.90, result.quantityConfidence)
        }

        @Test
        fun `receipt qty outside 5 pct still matches but lower confidence`() = runTest {
            insertReceipt(qty = BigDecimal("10.0000"))

            val result = verifier.verify(
                tenantId = testTenantId,
                poLineId = testPoLineId,
                invoicedQuantity = BigDecimal("12.0000"),
                invoiceDate = LocalDate(2026, 1, 10),
            )

            assertNotNull(result.receiptLineId)
            assertTrue(result.quantityConfidence < 0.90)
        }
    }

    @Nested
    inner class NoReceipt {

        @Test
        fun `no receipt found returns confidence 0_50 and two_way_no_receipt`() = runTest {
            val result = verifier.verify(
                tenantId = testTenantId,
                poLineId = testPoLineId,
                invoicedQuantity = BigDecimal("10.0000"),
                invoiceDate = LocalDate(2026, 1, 10),
            )

            assertNull(result.receiptLineId)
            assertEquals(0.50, result.quantityConfidence)
            assertEquals(MatchType.TWO_WAY_NO_RECEIPT, result.matchType)
        }
    }

    @Nested
    inner class DateValidation {

        @Test
        fun `receipt date before invoice date is valid`() = runTest {
            insertReceipt(receivedDate = LocalDate(2026, 1, 5))

            val result = verifier.verify(
                tenantId = testTenantId,
                poLineId = testPoLineId,
                invoicedQuantity = BigDecimal("10.0000"),
                invoiceDate = LocalDate(2026, 1, 10),
            )

            assertTrue(result.dateValid)
        }

        @Test
        fun `receipt date equal to invoice date is valid`() = runTest {
            insertReceipt(receivedDate = LocalDate(2026, 1, 10))

            val result = verifier.verify(
                tenantId = testTenantId,
                poLineId = testPoLineId,
                invoicedQuantity = BigDecimal("10.0000"),
                invoiceDate = LocalDate(2026, 1, 10),
            )

            assertTrue(result.dateValid)
        }

        @Test
        fun `receipt date after invoice date is invalid (warning)`() = runTest {
            insertReceipt(receivedDate = LocalDate(2026, 1, 15))

            val result = verifier.verify(
                tenantId = testTenantId,
                poLineId = testPoLineId,
                invoicedQuantity = BigDecimal("10.0000"),
                invoiceDate = LocalDate(2026, 1, 10),
            )

            assertFalse(result.dateValid)
        }
    }

    @Nested
    inner class MultipleReceiptLines {

        @Test
        fun `sums quantities from multiple receipt lines`() = runTest {
            insertReceipt(qty = BigDecimal("6.0000"), receivedDate = LocalDate(2026, 1, 3))
            insertReceipt(qty = BigDecimal("4.0000"), receivedDate = LocalDate(2026, 1, 5))

            val result = verifier.verify(
                tenantId = testTenantId,
                poLineId = testPoLineId,
                invoicedQuantity = BigDecimal("10.0000"),
                invoiceDate = LocalDate(2026, 1, 10),
            )

            assertNotNull(result.receiptLineId)
            assertEquals(1.0, result.quantityConfidence)
            assertTrue(result.dateValid)
        }

        @Test
        fun `date validation uses latest receipt date`() = runTest {
            insertReceipt(qty = BigDecimal("5.0000"), receivedDate = LocalDate(2026, 1, 3))
            insertReceipt(qty = BigDecimal("5.0000"), receivedDate = LocalDate(2026, 1, 15))

            val result = verifier.verify(
                tenantId = testTenantId,
                poLineId = testPoLineId,
                invoicedQuantity = BigDecimal("10.0000"),
                invoiceDate = LocalDate(2026, 1, 10),
            )

            assertFalse(result.dateValid)
        }
    }
}
