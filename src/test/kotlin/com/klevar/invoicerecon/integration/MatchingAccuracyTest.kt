package com.klevar.invoicerecon.integration

import java.math.BigDecimal
import java.util.UUID

import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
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
import com.klevar.invoicerecon.matching.MatchResultTable
import com.klevar.invoicerecon.matching.MatchRunTable
import com.klevar.invoicerecon.matching.MatchingEngine
import com.klevar.invoicerecon.matching.TriggerSource
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.receipt.GoodsReceiptLineTable
import com.klevar.invoicerecon.receipt.GoodsReceiptTable
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Three-way matching accuracy test (PRD Section 15).
 * Creates 100 synthetic invoices with known PO + receipt matches
 * and verifies >= 90% match correctly with confidence >= 0.80.
 */
class MatchingAccuracyTest : DatabaseTest() {

    private val logger = LoggerFactory.getLogger(MatchingAccuracyTest::class.java)
    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()

    @BeforeEach
    fun setup() {
        ensureDatabase()
        val tid = testTenantId
        val vid = testVendorId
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
                it[name] = "Accuracy Test Tenant"
                it[apiKeyHash] = "hash_acc_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = vid
                it[tenantId] = tid
                it[name] = "Accuracy Test Vendor"
            }
        }
    }

    @Test
    fun `90 percent of 100 invoices match with confidence at least 0-80`() = runTest {
        seed100Invoices()
        val engine = MatchingEngine()

        engine.runMatching(testTenantId, null, TriggerSource.MANUAL)

        val highConfidenceCount = transaction {
            InvoiceTable.selectAll()
                .where { InvoiceTable.tenantId eq testTenantId }
                .toList()
                .count { row ->
                    val conf = row[InvoiceTable.matchConfidence]?.toDouble() ?: 0.0
                    val status = row[InvoiceTable.status]
                    conf >= 0.80 && status in setOf(
                        InvoiceStatus.MATCHED, InvoiceStatus.PARTIAL_MATCH,
                    )
                }
        }

        val accuracy = highConfidenceCount.toDouble() / 100.0
        logger.info(
            "ACCURACY: {}/100 invoices matched with confidence >= 0.80 ({:.1f}%)",
            highConfidenceCount, accuracy * 100,
        )

        assertTrue(
            highConfidenceCount >= 90,
            "Expected >= 90/100 with confidence >= 0.80, got $highConfidenceCount",
        )
    }

    /**
     * Creates 100 invoices in three categories:
     *   - 70 exact matches (same item codes, same prices, same quantities)
     *   - 20 slight variations (item code with case diff)
     *   - 10 fuzzy matches (PO reference variations like PO#, PO-)
     */
    private fun seed100Invoices() {
        val tid = testTenantId
        val vid = testVendorId

        transaction {
            for (idx in 1..100) {
                val poId = UUID.randomUUID()
                val plId = UUID.randomUUID()
                val poNum = "PO-ACC-%04d".format(idx)
                val price = (5000L + idx * 100)
                val qty = BigDecimal("10.0000")
                val lt = price * 10

                PurchaseOrderTable.insert {
                    it[id] = poId
                    it[tenantId] = tid
                    it[vendorId] = vid
                    it[poNumber] = poNum
                    it[totalAmount] = lt
                    it[issuedDate] = LocalDate(2026, 1, 1)
                }
                PurchaseOrderLineTable.insert {
                    it[id] = plId
                    it[tenantId] = tid
                    it[purchaseOrderId] = poId
                    it[lineNumber] = 1
                    it[itemCode] = "ITEM-$idx"
                    it[description] = "Accuracy Item $idx"
                    it[quantity] = qty
                    it[unitPrice] = price
                    it[lineTotal] = lt
                }

                val recId = UUID.randomUUID()
                GoodsReceiptTable.insert {
                    it[id] = recId
                    it[tenantId] = tid
                    it[purchaseOrderId] = poId
                    it[receiptNumber] = "REC-ACC-%04d".format(idx)
                    it[receivedDate] = LocalDate(2026, 1, 15)
                }
                GoodsReceiptLineTable.insert {
                    it[tenantId] = tid
                    it[goodsReceiptId] = recId
                    it[poLineId] = plId
                    it[quantity] = qty
                }

                val invId = UUID.randomUUID()

                val poRef = when {
                    idx <= 70 -> poNum
                    idx <= 90 -> poNum.lowercase()
                    else -> "PO#ACC-%04d".format(idx)
                }

                val invItemCode = when {
                    idx <= 70 -> "ITEM-$idx"
                    idx <= 90 -> "item-$idx"
                    else -> "ITEM-$idx"
                }

                InvoiceTable.insert {
                    it[id] = invId
                    it[tenantId] = tid
                    it[vendorId] = vid
                    it[invoiceNumber] = "INV-ACC-%04d".format(idx)
                    it[status] = InvoiceStatus.PENDING
                    it[invoiceDate] = LocalDate(2026, 2, 1)
                    it[currency] = "EUR"
                    it[subtotal] = lt
                    it[taxAmount] = 0L
                    it[totalAmount] = lt
                    it[poReference] = poRef
                }
                InvoiceLineTable.insert {
                    it[tenantId] = tid
                    it[invoiceId] = invId
                    it[lineNumber] = 1
                    it[itemCode] = invItemCode
                    it[description] = "Accuracy Item $idx"
                    it[quantity] = qty
                    it[unitPrice] = price
                    it[lineTotal] = lt
                }
            }
        }
    }
}
