package com.klevar.invoicerecon.integration

import java.math.BigDecimal
import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.InvoiceLineTable
import com.klevar.invoicerecon.invoice.InvoiceStatus
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.matching.MatchResultTable
import com.klevar.invoicerecon.matching.MatchRunTable
import com.klevar.invoicerecon.matching.MatchingEngine
import com.klevar.invoicerecon.matching.RunStatus
import com.klevar.invoicerecon.matching.TriggerSource
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.receipt.GoodsReceiptLineTable
import com.klevar.invoicerecon.receipt.GoodsReceiptTable
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Integration tests for the matching engine full pipeline.
 * Creates tenant, vendor, PO with lines, receipt, invoice with lines,
 * runs matching engine, and verifies all DB state.
 */
class MatchingIntegrationTest : DatabaseTest() {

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
                it[name] = "Integration Test Tenant"
                it[apiKeyHash] = "hash_integ_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "ACME Integration Vendor"
            }
        }
        engine = MatchingEngine()
    }

    private fun seedFullDataChain(): Triple<UUID, UUID, UUID> {
        val testPoId = UUID.randomUUID()
        val testPoLineId = UUID.randomUUID()
        val testInvId = UUID.randomUUID()
        val testInvLineId = UUID.randomUUID()
        val testRecId = UUID.randomUUID()

        transaction {
            PurchaseOrderTable.insert {
                it[id] = testPoId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[poNumber] = "PO-INTEG-001"
                it[totalAmount] = 500000L
                it[issuedDate] = LocalDate(2026, 1, 10)
            }
            PurchaseOrderLineTable.insert {
                it[id] = testPoLineId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = testPoId
                it[lineNumber] = 1
                it[itemCode] = "WIDGET-X"
                it[description] = "Premium Widget X"
                it[quantity] = BigDecimal("50.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 500000L
            }
            GoodsReceiptTable.insert {
                it[id] = testRecId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = testPoId
                it[receiptNumber] = "REC-INTEG-001"
                it[receivedDate] = LocalDate(2026, 1, 15)
            }
            GoodsReceiptLineTable.insert {
                it[tenantId] = testTenantId
                it[goodsReceiptId] = testRecId
                it[GoodsReceiptLineTable.poLineId] = testPoLineId
                it[quantity] = BigDecimal("50.0000")
            }
            InvoiceTable.insert {
                it[id] = testInvId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[invoiceNumber] = "INV-INTEG-001"
                it[status] = InvoiceStatus.PENDING
                it[invoiceDate] = LocalDate(2026, 2, 1)
                it[currency] = "EUR"
                it[subtotal] = 500000L
                it[taxAmount] = 0L
                it[totalAmount] = 500000L
                it[poReference] = "PO-INTEG-001"
            }
            InvoiceLineTable.insert {
                it[id] = testInvLineId
                it[tenantId] = testTenantId
                it[invoiceId] = testInvId
                it[lineNumber] = 1
                it[itemCode] = "WIDGET-X"
                it[description] = "Premium Widget X"
                it[quantity] = BigDecimal("50.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 500000L
            }
        }
        return Triple(testPoId, testInvId, testPoLineId)
    }

    @Test
    fun `match run is created and completed with correct stats`() = runTest {
        val (_, invId, _) = seedFullDataChain()
        val result = engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)
        val run = transaction {
            MatchRunTable.selectAll()
                .where { MatchRunTable.id eq result.matchRunId }
                .single()
        }
        assertEquals(RunStatus.COMPLETED, run[MatchRunTable.status])
        assertEquals(1, run[MatchRunTable.invoicesProcessed])
        assertTrue(run[MatchRunTable.linesMatched] >= 1)
        assertNotNull(run[MatchRunTable.durationMs])
        assertNotNull(run[MatchRunTable.avgConfidence])
    }

    @Test
    fun `match results are stored for each invoice line`() = runTest {
        val (_, invId, _) = seedFullDataChain()
        val result = engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)
        val matchResults = transaction {
            MatchResultTable.selectAll()
                .where { MatchResultTable.matchRunId eq result.matchRunId }
                .toList()
        }
        assertEquals(1, matchResults.size)
        assertNotNull(matchResults[0][MatchResultTable.poLineId])
        assertTrue(matchResults[0][MatchResultTable.confidence] > BigDecimal.ZERO)
        assertTrue(matchResults[0][MatchResultTable.scoreBreakdown].contains("po_match"))
    }

    @Test
    fun `confidence score is calculated and stored on invoice`() = runTest {
        val (_, invId, _) = seedFullDataChain()
        engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)
        val confidence = transaction {
            InvoiceTable.selectAll()
                .where { InvoiceTable.id eq invId }
                .single()[InvoiceTable.matchConfidence]
        }
        assertNotNull(confidence)
        assertTrue(confidence > BigDecimal.ZERO)
        assertTrue(confidence <= BigDecimal.ONE)
    }

    @Test
    fun `invoice status transitions to matched when all lines match`() = runTest {
        val (_, invId, _) = seedFullDataChain()
        engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)
        val status = transaction {
            InvoiceTable.selectAll()
                .where { InvoiceTable.id eq invId }
                .single()[InvoiceTable.status]
        }
        assertEquals(InvoiceStatus.MATCHED, status)
    }

    @Test
    fun `PO line invoiced_qty is updated after matching`() = runTest {
        val (_, invId, poLineId) = seedFullDataChain()
        engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)
        val invoicedQty = transaction {
            PurchaseOrderLineTable.selectAll()
                .where { PurchaseOrderLineTable.id eq poLineId }
                .single()[PurchaseOrderLineTable.invoicedQty]
        }
        assertEquals(0, BigDecimal("50.0000").compareTo(invoicedQty))
    }

    @Test
    fun `audit log entries are created for match decisions`() = runTest {
        val (_, invId, _) = seedFullDataChain()
        engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)
        val auditEntries = transaction {
            AuditLogTable.selectAll()
                .where {
                    (AuditLogTable.tenantId eq testTenantId) and
                        (AuditLogTable.action eq "match_completed")
                }
                .toList()
        }
        assertTrue(auditEntries.isNotEmpty())
    }

    @Test
    fun `multiple invoices can be processed in a single run`() = runTest {
        seedFullDataChain()
        val invId2 = UUID.randomUUID()
        transaction {
            InvoiceTable.insert {
                it[id] = invId2
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[invoiceNumber] = "INV-INTEG-002"
                it[status] = InvoiceStatus.PENDING
                it[invoiceDate] = LocalDate(2026, 2, 5)
                it[currency] = "EUR"
                it[subtotal] = 500000L
                it[taxAmount] = 0L
                it[totalAmount] = 500000L
                it[poReference] = "PO-INTEG-001"
            }
            InvoiceLineTable.insert {
                it[tenantId] = testTenantId
                it[invoiceId] = invId2
                it[lineNumber] = 1
                it[itemCode] = "WIDGET-X"
                it[description] = "Premium Widget X"
                it[quantity] = BigDecimal("50.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 500000L
            }
        }
        val result = engine.runMatching(testTenantId, null, TriggerSource.SCHEDULED)
        assertEquals(2, result.invoicesProcessed)
    }
}
