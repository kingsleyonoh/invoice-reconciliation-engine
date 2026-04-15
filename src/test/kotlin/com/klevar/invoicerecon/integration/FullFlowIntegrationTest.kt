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
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate

import com.klevar.invoicerecon.approval.ApprovalService
import com.klevar.invoicerecon.approval.ApprovalStatus
import com.klevar.invoicerecon.approval.ApprovalTable
import com.klevar.invoicerecon.approval.ApprovalType
import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.discrepancy.DiscrepancyService
import com.klevar.invoicerecon.discrepancy.DiscrepancyTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.testAppConfig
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
 * E2E matching flow test: PO -> receipt -> invoice -> match -> approve.
 * Validates the full lifecycle through service layers.
 */
class FullFlowIntegrationTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private lateinit var engine: MatchingEngine
    private lateinit var discrepancyService: DiscrepancyService
    private lateinit var approvalService: ApprovalService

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
                it[id] = testTenantId
                it[name] = "Full Flow Tenant"
                it[apiKeyHash] = "hash_flow_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "Flow Test Vendor"
            }
        }
        engine = MatchingEngine()
        discrepancyService = DiscrepancyService()
        val config = testAppConfig().copy(
            matchConfidenceAutoApprove = 0.95,
            autoApproveBelowCents = 10000L,
        )
        approvalService = ApprovalService(config, discrepancyService)
    }

    /** Seed perfect-match data: PO, receipt, invoice with identical lines. */
    private fun seedPerfectMatch(): Pair<UUID, UUID> {
        val poId = UUID.randomUUID()
        val plId = UUID.randomUUID()
        val invId = UUID.randomUUID()
        val recId = UUID.randomUUID()
        transaction {
            PurchaseOrderTable.insert {
                it[id] = poId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[poNumber] = "PO-FLOW-001"
                it[totalAmount] = 200000L
                it[issuedDate] = LocalDate(2026, 1, 5)
            }
            PurchaseOrderLineTable.insert {
                it[id] = plId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = poId
                it[lineNumber] = 1
                it[itemCode] = "GADGET-A"
                it[description] = "Gadget Alpha"
                it[quantity] = BigDecimal("20.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 200000L
            }
            GoodsReceiptTable.insert {
                it[id] = recId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = poId
                it[receiptNumber] = "REC-FLOW-001"
                it[receivedDate] = LocalDate(2026, 1, 12)
            }
            GoodsReceiptLineTable.insert {
                it[tenantId] = testTenantId
                it[goodsReceiptId] = recId
                it[poLineId] = plId
                it[quantity] = BigDecimal("20.0000")
            }
            InvoiceTable.insert {
                it[id] = invId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[invoiceNumber] = "INV-FLOW-001"
                it[status] = InvoiceStatus.PENDING
                it[invoiceDate] = LocalDate(2026, 2, 1)
                it[currency] = "EUR"
                it[subtotal] = 200000L
                it[taxAmount] = 0L
                it[totalAmount] = 200000L
                it[poReference] = "PO-FLOW-001"
            }
            InvoiceLineTable.insert {
                it[tenantId] = testTenantId
                it[invoiceId] = invId
                it[lineNumber] = 1
                it[itemCode] = "GADGET-A"
                it[description] = "Gadget Alpha"
                it[quantity] = BigDecimal("20.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 200000L
            }
        }
        return Pair(invId, plId)
    }

    @Nested
    inner class AutoApproveFlow {

        @Test
        fun `perfect match with high confidence auto-approves invoice`() = runTest {
            val (invId, _) = seedPerfectMatch()

            engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)

            val confidence = transaction {
                InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq invId }
                    .single()[InvoiceTable.matchConfidence]
            }!!.toDouble()

            val discrepancies = discrepancyService.list(
                testTenantId, invoiceId = invId,
            ).items

            val approval = approvalService.routeForApproval(
                testTenantId, invId, confidence, discrepancies,
            )

            assertEquals(ApprovalType.AUTO_APPROVED, approval.approvalType)
            assertEquals(ApprovalStatus.APPROVED, approval.status)

            val invoiceStatus = transaction {
                InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq invId }
                    .single()[InvoiceTable.status]
            }
            assertEquals(InvoiceStatus.APPROVED, invoiceStatus)
        }
    }

    @Nested
    inner class ManualApproveFlow {

        @Test
        fun `standard approval flow with manual approve`() = runTest {
            val (invId, _) = seedPerfectMatch()

            val strictConfig = testAppConfig().copy(
                matchConfidenceAutoApprove = 1.01,
                autoApproveBelowCents = 0L,
            )
            val strictApproval = ApprovalService(strictConfig, discrepancyService)

            engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)

            val confidence = transaction {
                InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq invId }
                    .single()[InvoiceTable.matchConfidence]
            }!!.toDouble()

            val discrepancies = discrepancyService.list(
                testTenantId, invoiceId = invId,
            ).items

            val approval = strictApproval.routeForApproval(
                testTenantId, invId, confidence, discrepancies,
            )
            assertEquals(ApprovalStatus.PENDING, approval.status)

            val approved = strictApproval.approve(
                testTenantId, UUID.fromString(approval.id),
                "Looks good", "approver@test.com",
            )
            assertNotNull(approved)
            assertEquals(ApprovalStatus.APPROVED, approved.status)

            val invoiceStatus = transaction {
                InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq invId }
                    .single()[InvoiceTable.status]
            }
            assertEquals(InvoiceStatus.APPROVED, invoiceStatus)
        }
    }

    @Nested
    inner class AuditTrail {

        @Test
        fun `full flow creates audit entries for all stages`() = runTest {
            val (invId, _) = seedPerfectMatch()

            engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)

            val confidence = transaction {
                InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq invId }
                    .single()[InvoiceTable.matchConfidence]
            }!!.toDouble()

            val discrepancies = discrepancyService.list(
                testTenantId, invoiceId = invId,
            ).items
            approvalService.routeForApproval(
                testTenantId, invId, confidence, discrepancies,
            )

            val auditActions = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.tenantId eq testTenantId }
                    .map { it[AuditLogTable.action] }
            }
            assertTrue(auditActions.contains("match_completed"))
            assertTrue(
                auditActions.contains("auto_approved") ||
                    auditActions.contains("created"),
            )
        }
    }

    @Nested
    inner class InvoicedQtyUpdate {

        @Test
        fun `PO line invoiced_qty is updated after matching`() = runTest {
            val (invId, plId) = seedPerfectMatch()

            engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)

            val invoicedQty = transaction {
                PurchaseOrderLineTable.selectAll()
                    .where { PurchaseOrderLineTable.id eq plId }
                    .single()[PurchaseOrderLineTable.invoicedQty]
            }
            assertEquals(0, BigDecimal("20.0000").compareTo(invoicedQty))
        }
    }
}
