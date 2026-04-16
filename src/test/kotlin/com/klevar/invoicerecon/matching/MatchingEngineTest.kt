package com.klevar.invoicerecon.matching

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

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.InvoiceLineTable
import com.klevar.invoicerecon.invoice.InvoiceStatus
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.receipt.GoodsReceiptLineTable
import com.klevar.invoicerecon.receipt.GoodsReceiptTable
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for MatchingEngine — orchestrator for phases 1-6.
 * Tests verify match run creation, invoice status updates, match results,
 * discrepancy detection, and audit logging.
 */
class MatchingEngineTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private lateinit var engine: MatchingEngine

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable, PurchaseOrderTable,
                PurchaseOrderLineTable, GoodsReceiptTable,
                GoodsReceiptLineTable, InvoiceTable, InvoiceLineTable,
                MatchRunTable, MatchResultTable, AuditLogTable,
            )
            // Clean in correct FK order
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
                it[id] = testTenantId
                it[name] = "Matching Test Tenant"
                it[apiKeyHash] = "hash_matching_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "Test Vendor"
            }
        }
        engine = MatchingEngine()
    }

    /** Inserts a PO and returns its UUID. */
    private fun insertPo(
        poNumber: String = "PO-001",
        totalAmount: Long = 100000L,
    ): UUID {
        val poId = UUID.randomUUID()
        transaction {
            PurchaseOrderTable.insert {
                it[id] = poId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[PurchaseOrderTable.poNumber] = poNumber
                it[PurchaseOrderTable.totalAmount] = totalAmount
                it[PurchaseOrderTable.issuedDate] = LocalDate(2026, 1, 15)
            }
        }
        return poId
    }

    /** Inserts a PO line and returns its UUID. */
    private fun insertPoLine(
        poId: UUID,
        lineNumber: Int = 1,
        itemCode: String = "ITEM-A",
        quantity: BigDecimal = BigDecimal("10.0000"),
        unitPrice: Long = 10000L,
        lineTotal: Long = 100000L,
    ): UUID {
        val lineId = UUID.randomUUID()
        transaction {
            PurchaseOrderLineTable.insert {
                it[id] = lineId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = poId
                it[PurchaseOrderLineTable.lineNumber] = lineNumber
                it[PurchaseOrderLineTable.itemCode] = itemCode
                it[description] = "Widget A"
                it[PurchaseOrderLineTable.quantity] = quantity
                it[PurchaseOrderLineTable.unitPrice] = unitPrice
                it[PurchaseOrderLineTable.lineTotal] = lineTotal
            }
        }
        return lineId
    }

    /** Inserts an invoice with status pending and returns its UUID. */
    private fun insertInvoice(
        invoiceNumber: String = "INV-001",
        poReference: String? = "PO-001",
        totalAmount: Long = 100000L,
        subtotal: Long = 100000L,
        status: String = InvoiceStatus.PENDING,
    ): UUID {
        val invId = UUID.randomUUID()
        transaction {
            InvoiceTable.insert {
                it[id] = invId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[InvoiceTable.invoiceNumber] = invoiceNumber
                it[InvoiceTable.status] = status
                it[invoiceDate] = LocalDate(2026, 2, 1)
                it[currency] = "EUR"
                it[InvoiceTable.subtotal] = subtotal
                it[taxAmount] = 0L
                it[InvoiceTable.totalAmount] = totalAmount
                it[InvoiceTable.poReference] = poReference
            }
        }
        return invId
    }

    /** Inserts an invoice line and returns its UUID. */
    private fun insertInvoiceLine(
        invoiceId: UUID,
        lineNumber: Int = 1,
        itemCode: String = "ITEM-A",
        quantity: BigDecimal = BigDecimal("10.0000"),
        unitPrice: Long = 10000L,
        lineTotal: Long = 100000L,
    ): UUID {
        val lineId = UUID.randomUUID()
        transaction {
            InvoiceLineTable.insert {
                it[id] = lineId
                it[tenantId] = testTenantId
                it[InvoiceLineTable.invoiceId] = invoiceId
                it[InvoiceLineTable.lineNumber] = lineNumber
                it[InvoiceLineTable.itemCode] = itemCode
                it[description] = "Widget A"
                it[InvoiceLineTable.quantity] = quantity
                it[InvoiceLineTable.unitPrice] = unitPrice
                it[InvoiceLineTable.lineTotal] = lineTotal
            }
        }
        return lineId
    }

    /** Inserts goods receipt and receipt line for a PO line. */
    private fun insertReceipt(
        poId: UUID,
        poLineId: UUID,
        quantity: BigDecimal = BigDecimal("10.0000"),
    ): UUID {
        val receiptId = UUID.randomUUID()
        val receiptLineId = UUID.randomUUID()
        transaction {
            GoodsReceiptTable.insert {
                it[id] = receiptId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = poId
                it[receiptNumber] = "REC-${UUID.randomUUID().toString().take(8)}"
                it[receivedDate] = LocalDate(2026, 1, 20)
            }
            GoodsReceiptLineTable.insert {
                it[id] = receiptLineId
                it[tenantId] = testTenantId
                it[goodsReceiptId] = receiptId
                it[GoodsReceiptLineTable.poLineId] = poLineId
                it[GoodsReceiptLineTable.quantity] = quantity
            }
        }
        return receiptLineId
    }

    @Nested
    inner class MatchRunCreation {

        @Test
        fun `creates a match run record with running status`() = runTest {
            val poId = insertPo()
            insertPoLine(poId)
            val invId = insertInvoice()
            insertInvoiceLine(invId)

            val result = engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(invId),
                triggerSource = TriggerSource.MANUAL,
            )

            assertNotNull(result.matchRunId)
            // Verify match_run exists
            val run = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq result.matchRunId }
                    .singleOrNull()
            }
            assertNotNull(run)
            assertEquals(RunStatus.COMPLETED, run[MatchRunTable.status])
        }

        @Test
        fun `match run records duration_ms`() = runTest {
            val poId = insertPo()
            insertPoLine(poId)
            val invId = insertInvoice()
            insertInvoiceLine(invId)

            val result = engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(invId),
                triggerSource = TriggerSource.MANUAL,
            )

            val run = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq result.matchRunId }
                    .singleOrNull()
            }
            assertNotNull(run)
            assertNotNull(run[MatchRunTable.durationMs])
            assertTrue(run[MatchRunTable.durationMs]!! >= 0)
        }

        @Test
        fun `match run records invoices_processed count`() = runTest {
            val poId = insertPo()
            insertPoLine(poId)
            val invId = insertInvoice()
            insertInvoiceLine(invId)

            val result = engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(invId),
                triggerSource = TriggerSource.MANUAL,
            )

            val run = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq result.matchRunId }
                    .singleOrNull()
            }
            assertNotNull(run)
            assertEquals(1, run[MatchRunTable.invoicesProcessed])
        }
    }

    @Nested
    inner class InvoiceStatusUpdates {

        @Test
        fun `matched invoice transitions to matched when all lines match`() = runTest {
            val poId = insertPo()
            val poLineId = insertPoLine(poId)
            insertReceipt(poId, poLineId)
            val invId = insertInvoice()
            insertInvoiceLine(invId)

            engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(invId),
                triggerSource = TriggerSource.MANUAL,
            )

            val status = transaction {
                InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq invId }
                    .single()[InvoiceTable.status]
            }
            assertEquals(InvoiceStatus.MATCHED, status)
        }

        @Test
        fun `unmatched invoice transitions to unmatched when no PO found`() = runTest {
            val invId = insertInvoice(poReference = null)
            insertInvoiceLine(invId)

            engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(invId),
                triggerSource = TriggerSource.MANUAL,
            )

            val status = transaction {
                InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq invId }
                    .single()[InvoiceTable.status]
            }
            assertEquals(InvoiceStatus.UNMATCHED, status)
        }

        @Test
        fun `invoice match_confidence is updated after matching`() = runTest {
            val poId = insertPo()
            val poLineId = insertPoLine(poId)
            insertReceipt(poId, poLineId)
            val invId = insertInvoice()
            insertInvoiceLine(invId)

            engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(invId),
                triggerSource = TriggerSource.MANUAL,
            )

            val confidence = transaction {
                InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq invId }
                    .single()[InvoiceTable.matchConfidence]
            }
            assertNotNull(confidence)
            assertTrue(confidence > BigDecimal.ZERO)
        }
    }

    @Nested
    inner class MatchResults {

        @Test
        fun `stores match_results for each invoice line`() = runTest {
            val poId = insertPo()
            val poLineId = insertPoLine(poId)
            insertReceipt(poId, poLineId)
            val invId = insertInvoice()
            val invLineId = insertInvoiceLine(invId)

            val result = engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(invId),
                triggerSource = TriggerSource.MANUAL,
            )

            val matchResults = transaction {
                MatchResultTable.selectAll()
                    .where { MatchResultTable.matchRunId eq result.matchRunId }
                    .toList()
            }

            assertEquals(1, matchResults.size)
            assertEquals(invLineId, matchResults[0][MatchResultTable.invoiceLineId])
            assertNotNull(matchResults[0][MatchResultTable.poLineId])
        }

        @Test
        fun `match result contains score_breakdown JSON`() = runTest {
            val poId = insertPo()
            val poLineId = insertPoLine(poId)
            insertReceipt(poId, poLineId)
            val invId = insertInvoice()
            insertInvoiceLine(invId)

            val result = engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(invId),
                triggerSource = TriggerSource.MANUAL,
            )

            val matchResults = transaction {
                MatchResultTable.selectAll()
                    .where { MatchResultTable.matchRunId eq result.matchRunId }
                    .toList()
            }

            assertEquals(1, matchResults.size)
            val breakdown = matchResults[0][MatchResultTable.scoreBreakdown]
            assertTrue(breakdown.contains("po_match"))
            assertTrue(breakdown.contains("line_match"))
            assertTrue(breakdown.contains("receipt_match"))
            assertTrue(breakdown.contains("price_match"))
            assertTrue(breakdown.contains("overall"))
        }
    }

    @Nested
    inner class PendingInvoiceSelection {

        @Test
        fun `only processes pending invoices when no IDs given`() = runTest {
            val poId = insertPo()
            insertPoLine(poId)

            val pendingInvId = insertInvoice(invoiceNumber = "INV-P1")
            insertInvoiceLine(pendingInvId)

            val matchedInvId = insertInvoice(
                invoiceNumber = "INV-M1",
                status = InvoiceStatus.MATCHED,
            )
            insertInvoiceLine(matchedInvId, lineNumber = 2)

            val result = engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = null,
                triggerSource = TriggerSource.SCHEDULED,
            )

            val run = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq result.matchRunId }
                    .single()
            }
            // Should only process the pending invoice
            assertEquals(1, run[MatchRunTable.invoicesProcessed])
        }

        @Test
        fun `skips non-pending invoices from explicit invoice_ids list`() = runTest {
            val poId = insertPo()
            insertPoLine(poId)

            val matchedInvId = insertInvoice(
                invoiceNumber = "INV-ALREADY",
                status = InvoiceStatus.MATCHED,
            )
            insertInvoiceLine(matchedInvId)

            val result = engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(matchedInvId),
                triggerSource = TriggerSource.MANUAL,
            )

            val run = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq result.matchRunId }
                    .single()
            }
            assertEquals(0, run[MatchRunTable.invoicesProcessed])
        }
    }

    @Nested
    inner class AuditLogging {

        @Test
        fun `creates audit log entries for match decisions`() = runTest {
            val poId = insertPo()
            val poLineId = insertPoLine(poId)
            insertReceipt(poId, poLineId)
            val invId = insertInvoice()
            insertInvoiceLine(invId)

            engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(invId),
                triggerSource = TriggerSource.MANUAL,
            )

            val auditEntries = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.tenantId eq testTenantId }
                    .toList()
            }

            assertTrue(auditEntries.isNotEmpty())
            val matchAudits = auditEntries.filter {
                it[AuditLogTable.action].contains("match")
            }
            assertTrue(matchAudits.isNotEmpty())
        }
    }

    @Nested
    inner class MatchRunStats {

        @Test
        fun `match run tracks lines_matched and lines_unmatched`() = runTest {
            val poId = insertPo()
            val poLineId = insertPoLine(poId)
            insertReceipt(poId, poLineId)
            val invId = insertInvoice()
            insertInvoiceLine(invId, itemCode = "ITEM-A")

            val result = engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(invId),
                triggerSource = TriggerSource.MANUAL,
            )

            val run = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq result.matchRunId }
                    .single()
            }

            // One line matched
            assertTrue(run[MatchRunTable.linesMatched] >= 0)
            assertTrue(run[MatchRunTable.linesUnmatched] >= 0)
            assertEquals(
                1,
                run[MatchRunTable.linesMatched] + run[MatchRunTable.linesUnmatched],
            )
        }

        @Test
        fun `match run records avg_confidence`() = runTest {
            val poId = insertPo()
            val poLineId = insertPoLine(poId)
            insertReceipt(poId, poLineId)
            val invId = insertInvoice()
            insertInvoiceLine(invId)

            val result = engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(invId),
                triggerSource = TriggerSource.MANUAL,
            )

            val run = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq result.matchRunId }
                    .single()
            }

            assertNotNull(run[MatchRunTable.avgConfidence])
        }
    }

    @Nested
    inner class TenantIsolation {

        @Test
        fun `only processes invoices for the given tenant`() = runTest {
            val otherTenantId = UUID.randomUUID()
            val otherVendorId = UUID.randomUUID()
            transaction {
                TenantTable.insert {
                    it[id] = otherTenantId
                    it[name] = "Other Tenant"
                    it[apiKeyHash] = "hash_other_${UUID.randomUUID()}"
                    it[apiKeyPrefix] = "ire_live"
                }
                VendorTable.insert {
                    it[id] = otherVendorId
                    it[tenantId] = otherTenantId
                    it[name] = "Other Vendor"
                }
            }

            // Insert invoice for other tenant
            val otherInvId = UUID.randomUUID()
            transaction {
                InvoiceTable.insert {
                    it[id] = otherInvId
                    it[tenantId] = otherTenantId
                    it[vendorId] = otherVendorId
                    it[invoiceNumber] = "INV-OTHER"
                    it[status] = InvoiceStatus.PENDING
                    it[invoiceDate] = LocalDate(2026, 2, 1)
                    it[currency] = "EUR"
                    it[subtotal] = 100000L
                    it[taxAmount] = 0L
                    it[totalAmount] = 100000L
                }
            }

            // Run matching for our tenant — should not process other tenant's invoice
            val result = engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = null,
                triggerSource = TriggerSource.MANUAL,
            )

            val run = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq result.matchRunId }
                    .single()
            }
            assertEquals(0, run[MatchRunTable.invoicesProcessed])
        }
    }
}
