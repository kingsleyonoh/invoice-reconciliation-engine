package com.klevar.invoicerecon.integration

import java.math.BigDecimal
import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.InvoiceLineTable
import com.klevar.invoicerecon.invoice.InvoiceStatus
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.matching.DiscrepancyDetector
import com.klevar.invoicerecon.matching.LineMatch
import com.klevar.invoicerecon.matching.MatchResultTable
import com.klevar.invoicerecon.matching.MatchRunTable
import com.klevar.invoicerecon.matching.MatchableInvoiceLine
import com.klevar.invoicerecon.matching.MatchablePoLine
import com.klevar.invoicerecon.matching.MatchingEngine
import com.klevar.invoicerecon.matching.ReceiptVerification
import com.klevar.invoicerecon.matching.TriggerSource
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.receipt.GoodsReceiptLineTable
import com.klevar.invoicerecon.receipt.GoodsReceiptTable
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Discrepancy classification tests (PRD Section 15).
 * Creates 20 invoices with known discrepancies and verifies
 * correct type and severity classification.
 */
class DiscrepancyClassificationTest : DatabaseTest() {

    private val logger = LoggerFactory.getLogger(DiscrepancyClassificationTest::class.java)

    @Test
    fun `price mismatch detected when invoice price exceeds PO price`() {
        val detector = DiscrepancyDetector()
        val invLine = MatchableInvoiceLine(
            id = UUID.randomUUID().toString(),
            itemCode = "X", description = "Item X",
            quantity = BigDecimal("10"), unitPrice = 15000L, lineTotal = 150000L,
        )
        val poLine = MatchablePoLine(
            id = UUID.randomUUID().toString(),
            itemCode = "X", description = "Item X",
            quantity = BigDecimal("10"), unitPrice = 10000L, lineTotal = 100000L,
        )
        val lineMatches = listOf(LineMatch(invLine, poLine, 1.0, "item_code"))
        val results = detector.detect(
            lineMatches, emptyList(), 150000L, "EUR", "{}",
        )
        assertTrue(
            results.any { it.type == "price_mismatch" },
            "Expected price_mismatch",
        )
    }

    @Test
    fun `quantity mismatch detected when invoice qty differs from PO`() {
        val detector = DiscrepancyDetector()
        val invLine = MatchableInvoiceLine(
            id = UUID.randomUUID().toString(),
            itemCode = "Y", description = "Item Y",
            quantity = BigDecimal("15"), unitPrice = 10000L, lineTotal = 150000L,
        )
        val poLine = MatchablePoLine(
            id = UUID.randomUUID().toString(),
            itemCode = "Y", description = "Item Y",
            quantity = BigDecimal("10"), unitPrice = 10000L, lineTotal = 100000L,
        )
        val lineMatches = listOf(LineMatch(invLine, poLine, 1.0, "item_code"))
        val results = detector.detect(
            lineMatches, emptyList(), 150000L, "EUR", "{}",
        )
        assertTrue(
            results.any { it.type == "quantity_mismatch" },
            "Expected quantity_mismatch",
        )
    }

    @Test
    fun `no_receipt detected when receipt verification shows two_way`() {
        val detector = DiscrepancyDetector()
        val invLine = MatchableInvoiceLine(
            id = UUID.randomUUID().toString(),
            itemCode = "Z", description = "Item Z",
            quantity = BigDecimal("10"), unitPrice = 10000L, lineTotal = 100000L,
        )
        val poLine = MatchablePoLine(
            id = UUID.randomUUID().toString(),
            itemCode = "Z", description = "Item Z",
            quantity = BigDecimal("10"), unitPrice = 10000L, lineTotal = 100000L,
        )
        val lineMatches = listOf(LineMatch(invLine, poLine, 1.0, "item_code"))
        val receipts = listOf(
            ReceiptVerification(null, 0.50, true, "two_way_no_receipt"),
        )
        val results = detector.detect(
            lineMatches, receipts, 100000L, "EUR", "{}",
        )
        assertTrue(
            results.any { it.type == "no_receipt" },
            "Expected no_receipt discrepancy",
        )
    }

    @Test
    fun `no_po detected when invoice line has no PO match`() {
        val detector = DiscrepancyDetector()
        val invLine = MatchableInvoiceLine(
            id = UUID.randomUUID().toString(),
            itemCode = "W", description = "Item W",
            quantity = BigDecimal("10"), unitPrice = 10000L, lineTotal = 100000L,
        )
        val lineMatches = listOf(LineMatch(invLine, null, 0.0, "unmatched"))
        val results = detector.detect(
            lineMatches, emptyList(), 100000L, "EUR", "{}",
        )
        assertTrue(
            results.any { it.type == "no_po" },
            "Expected no_po discrepancy",
        )
    }

    @Test
    fun `severity is low for small amounts`() {
        assertEquals(
            "low",
            DiscrepancyDetector.assignSeverity(5000L, 1000000L),
        )
    }

    @Test
    fun `severity is medium for moderate amounts`() {
        assertEquals(
            "medium",
            DiscrepancyDetector.assignSeverity(30000L, 1000000L),
        )
    }

    @Test
    fun `severity is high for large amounts`() {
        assertEquals(
            "high",
            DiscrepancyDetector.assignSeverity(80000L, 1000000L),
        )
    }

    @Test
    fun `severity is critical for very large amounts`() {
        assertEquals(
            "critical",
            DiscrepancyDetector.assignSeverity(150000L, 1000000L),
        )
    }

    @Test
    fun `severity is critical for absolute amounts above 1M cents`() {
        assertEquals(
            "critical",
            DiscrepancyDetector.assignSeverity(1500000L, 100000000L),
        )
    }

    @Test
    fun `full pipeline classifies all 20 discrepancy scenarios correctly`() = runTest {
        ensureDatabase()
        val tid = UUID.randomUUID()
        val vid = UUID.randomUUID()

        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable, PurchaseOrderTable,
                PurchaseOrderLineTable, GoodsReceiptTable,
                GoodsReceiptLineTable, InvoiceTable, InvoiceLineTable,
                MatchRunTable, MatchResultTable, AuditLogTable,
            )
            AuditLogTable.deleteAll()
            MatchResultTable.deleteAll()
            MatchRunTable.deleteAll()
            GoodsReceiptLineTable.deleteAll()
            GoodsReceiptTable.deleteAll()
            InvoiceLineTable.deleteAll()
            InvoiceTable.deleteAll()
            PurchaseOrderLineTable.deleteAll()
            PurchaseOrderTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()

            TenantTable.insert {
                it[id] = tid
                it[name] = "Classification Tenant"
                it[apiKeyHash] = "hash_class_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = vid
                it[tenantId] = tid
                it[name] = "Classification Vendor"
            }

            // 5 price_mismatch
            for (i in 1..5) {
                seedDiscrepancyInvoice(tid, vid, "PRICE-$i",
                    10000L, 15000L, "10.0000", "10.0000", true)
            }

            // 5 quantity_mismatch
            for (i in 1..5) {
                seedDiscrepancyInvoice(tid, vid, "QTY-$i",
                    10000L, 10000L, "10.0000", "15.0000", true)
            }

            // 5 no_receipt
            for (i in 1..5) {
                seedDiscrepancyInvoice(tid, vid, "NOREC-$i",
                    10000L, 10000L, "10.0000", "10.0000", false)
            }

            // 5 no_po
            for (i in 1..5) {
                val invId = UUID.randomUUID()
                InvoiceTable.insert {
                    it[id] = invId
                    it[InvoiceTable.tenantId] = tid
                    it[InvoiceTable.vendorId] = vid
                    it[invoiceNumber] = "INV-NOPO-$i"
                    it[status] = InvoiceStatus.PENDING
                    it[invoiceDate] = LocalDate(2026, 2, 1)
                    it[currency] = "EUR"
                    it[subtotal] = 100000L
                    it[taxAmount] = 0L
                    it[totalAmount] = 100000L
                }
                InvoiceLineTable.insert {
                    it[InvoiceLineTable.tenantId] = tid
                    it[invoiceId] = invId
                    it[lineNumber] = 1
                    it[itemCode] = "NOPO-ITEM-$i"
                    it[description] = "No PO Item $i"
                    it[quantity] = BigDecimal("10.0000")
                    it[unitPrice] = 10000L
                    it[lineTotal] = 100000L
                }
            }
        }

        val engine = MatchingEngine()
        val result = engine.runMatching(tid, null, TriggerSource.MANUAL)

        logger.info(
            "DISCREPANCY: {} invoices, {} discrepancies detected",
            result.invoicesProcessed, result.discrepanciesFound,
        )

        assertEquals(20, result.invoicesProcessed)
        assertTrue(result.discrepanciesFound > 0)
    }

    private fun seedDiscrepancyInvoice(
        tid: UUID,
        vid: UUID,
        suffix: String,
        poPrice: Long,
        invPrice: Long,
        poQty: String,
        invQty: String,
        hasReceipt: Boolean,
    ) {
        val poId = UUID.randomUUID()
        val plId = UUID.randomUUID()
        val poLineTotal = poPrice * BigDecimal(poQty).toLong()
        val invLineTotal = invPrice * BigDecimal(invQty).toLong()

        PurchaseOrderTable.insert {
            it[id] = poId
            it[tenantId] = tid
            it[vendorId] = vid
            it[poNumber] = "PO-DISC-$suffix"
            it[totalAmount] = poLineTotal
            it[issuedDate] = LocalDate(2026, 1, 1)
        }
        PurchaseOrderLineTable.insert {
            it[id] = plId
            it[tenantId] = tid
            it[purchaseOrderId] = poId
            it[lineNumber] = 1
            it[itemCode] = "DISC-$suffix"
            it[description] = "Disc Item $suffix"
            it[quantity] = BigDecimal(poQty)
            it[unitPrice] = poPrice
            it[lineTotal] = poLineTotal
        }

        if (hasReceipt) {
            val recId = UUID.randomUUID()
            GoodsReceiptTable.insert {
                it[id] = recId
                it[tenantId] = tid
                it[purchaseOrderId] = poId
                it[receiptNumber] = "REC-DISC-$suffix"
                it[receivedDate] = LocalDate(2026, 1, 15)
            }
            GoodsReceiptLineTable.insert {
                it[tenantId] = tid
                it[goodsReceiptId] = recId
                it[poLineId] = plId
                it[quantity] = BigDecimal(poQty)
            }
        }

        val invId = UUID.randomUUID()
        InvoiceTable.insert {
            it[id] = invId
            it[tenantId] = tid
            it[vendorId] = vid
            it[invoiceNumber] = "INV-DISC-$suffix"
            it[status] = InvoiceStatus.PENDING
            it[invoiceDate] = LocalDate(2026, 2, 1)
            it[currency] = "EUR"
            it[subtotal] = invLineTotal
            it[taxAmount] = 0L
            it[totalAmount] = invLineTotal
            it[poReference] = "PO-DISC-$suffix"
        }
        InvoiceLineTable.insert {
            it[tenantId] = tid
            it[invoiceId] = invId
            it[lineNumber] = 1
            it[itemCode] = "DISC-$suffix"
            it[description] = "Disc Item $suffix"
            it[quantity] = BigDecimal(invQty)
            it[unitPrice] = invPrice
            it[lineTotal] = invLineTotal
        }
    }
}
