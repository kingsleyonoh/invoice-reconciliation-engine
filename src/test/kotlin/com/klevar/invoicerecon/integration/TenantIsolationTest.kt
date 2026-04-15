package com.klevar.invoicerecon.integration

import java.math.BigDecimal
import java.util.UUID

import kotlin.test.assertEquals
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

import com.klevar.invoicerecon.approval.ApprovalTable
import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.discrepancy.DiscrepancyTable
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
 * Tenant isolation tests: two tenants with identical vendor names and
 * PO numbers produce zero cross-contamination in match results.
 */
class TenantIsolationTest : DatabaseTest() {

    private val testTenantA = UUID.randomUUID()
    private val testTenantB = UUID.randomUUID()
    private val testVendorA = UUID.randomUUID()
    private val testVendorB = UUID.randomUUID()
    private lateinit var engine: MatchingEngine

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable, PurchaseOrderTable,
                PurchaseOrderLineTable, GoodsReceiptTable,
                GoodsReceiptLineTable, InvoiceTable, InvoiceLineTable,
                MatchRunTable, MatchResultTable, DiscrepancyTable,
                ApprovalTable, AuditLogTable,
            )
            AuditLogTable.deleteAll()
            ApprovalTable.deleteAll()
            DiscrepancyTable.deleteAll()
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
                it[id] = testTenantA
                it[name] = "Tenant Alpha"
                it[apiKeyHash] = "hash_iso_a_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            TenantTable.insert {
                it[id] = testTenantB
                it[name] = "Tenant Beta"
                it[apiKeyHash] = "hash_iso_b_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorA
                it[tenantId] = testTenantA
                it[name] = "Shared Vendor Name"
            }
            VendorTable.insert {
                it[id] = testVendorB
                it[tenantId] = testTenantB
                it[name] = "Shared Vendor Name"
            }
        }
        engine = MatchingEngine()
    }

    /** Seeds identical data chain for a given tenant/vendor pair. */
    private fun seedTenantData(
        tid: UUID,
        vid: UUID,
        poNum: String = "PO-SHARED-001",
    ): Pair<UUID, UUID> {
        val poId = UUID.randomUUID()
        val plId = UUID.randomUUID()
        val invId = UUID.randomUUID()
        val recId = UUID.randomUUID()
        transaction {
            PurchaseOrderTable.insert {
                it[id] = poId
                it[tenantId] = tid
                it[vendorId] = vid
                it[poNumber] = poNum
                it[totalAmount] = 300000L
                it[issuedDate] = LocalDate(2026, 1, 10)
            }
            PurchaseOrderLineTable.insert {
                it[id] = plId
                it[tenantId] = tid
                it[purchaseOrderId] = poId
                it[lineNumber] = 1
                it[itemCode] = "SHARED-ITEM"
                it[description] = "Shared Item"
                it[quantity] = BigDecimal("30.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 300000L
            }
            GoodsReceiptTable.insert {
                it[id] = recId
                it[tenantId] = tid
                it[purchaseOrderId] = poId
                it[receiptNumber] = "REC-SHARED-${tid.toString().take(4)}"
                it[receivedDate] = LocalDate(2026, 1, 15)
            }
            GoodsReceiptLineTable.insert {
                it[tenantId] = tid
                it[goodsReceiptId] = recId
                it[poLineId] = plId
                it[quantity] = BigDecimal("30.0000")
            }
            InvoiceTable.insert {
                it[id] = invId
                it[tenantId] = tid
                it[vendorId] = vid
                it[invoiceNumber] = "INV-SHARED-001"
                it[status] = InvoiceStatus.PENDING
                it[invoiceDate] = LocalDate(2026, 2, 1)
                it[currency] = "EUR"
                it[subtotal] = 300000L
                it[taxAmount] = 0L
                it[totalAmount] = 300000L
                it[poReference] = poNum
            }
            InvoiceLineTable.insert {
                it[tenantId] = tid
                it[invoiceId] = invId
                it[lineNumber] = 1
                it[itemCode] = "SHARED-ITEM"
                it[description] = "Shared Item"
                it[quantity] = BigDecimal("30.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 300000L
            }
        }
        return Pair(invId, poId)
    }

    @Test
    fun `tenant A matching does not affect tenant B invoices`() = runTest {
        val (invA, _) = seedTenantData(testTenantA, testVendorA)
        val (invB, _) = seedTenantData(testTenantB, testVendorB)

        engine.runMatching(testTenantA, listOf(invA), TriggerSource.MANUAL)

        val statusB = transaction {
            InvoiceTable.selectAll()
                .where { InvoiceTable.id eq invB }
                .single()[InvoiceTable.status]
        }
        assertEquals(InvoiceStatus.PENDING, statusB)
    }

    @Test
    fun `match results belong only to the matched tenant`() = runTest {
        val (invA, _) = seedTenantData(testTenantA, testVendorA)
        seedTenantData(testTenantB, testVendorB)

        val resultA = engine.runMatching(testTenantA, listOf(invA), TriggerSource.MANUAL)

        val matchResults = transaction {
            MatchResultTable.selectAll()
                .where { MatchResultTable.matchRunId eq resultA.matchRunId }
                .toList()
        }
        assertTrue(matchResults.all { it[MatchResultTable.tenantId] == testTenantA })
    }

    @Test
    fun `tenant A invoice never matches tenant B PO`() = runTest {
        seedTenantData(testTenantB, testVendorB, "PO-ONLY-B")

        val invA = UUID.randomUUID()
        transaction {
            InvoiceTable.insert {
                it[id] = invA
                it[tenantId] = testTenantA
                it[vendorId] = testVendorA
                it[invoiceNumber] = "INV-CROSS-TEST"
                it[status] = InvoiceStatus.PENDING
                it[invoiceDate] = LocalDate(2026, 2, 1)
                it[currency] = "EUR"
                it[subtotal] = 300000L
                it[taxAmount] = 0L
                it[totalAmount] = 300000L
                it[poReference] = "PO-ONLY-B"
            }
            InvoiceLineTable.insert {
                it[tenantId] = testTenantA
                it[invoiceId] = invA
                it[lineNumber] = 1
                it[itemCode] = "SHARED-ITEM"
                it[description] = "Shared Item"
                it[quantity] = BigDecimal("30.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 300000L
            }
        }

        val resultA = engine.runMatching(testTenantA, listOf(invA), TriggerSource.MANUAL)

        val status = transaction {
            InvoiceTable.selectAll()
                .where { InvoiceTable.id eq invA }
                .single()[InvoiceTable.status]
        }
        assertEquals(InvoiceStatus.UNMATCHED, status)
        assertEquals(1, resultA.invoicesProcessed)
    }

    @Test
    fun `independent matching for both tenants produces correct results`() = runTest {
        val (invA, _) = seedTenantData(testTenantA, testVendorA)
        val (invB, _) = seedTenantData(testTenantB, testVendorB)

        val resultA = engine.runMatching(testTenantA, listOf(invA), TriggerSource.MANUAL)
        val resultB = engine.runMatching(testTenantB, listOf(invB), TriggerSource.MANUAL)

        assertEquals(1, resultA.invoicesProcessed)
        assertEquals(1, resultB.invoicesProcessed)
        assertTrue(resultA.linesMatched >= 1)
        assertTrue(resultB.linesMatched >= 1)
        assertTrue(resultA.matchRunId != resultB.matchRunId)
    }
}
