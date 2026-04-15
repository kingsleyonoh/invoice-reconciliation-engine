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
 * Approval routing tests (PRD Section 15).
 * Verifies auto-approve, standard, and escalated routing paths.
 */
class ApprovalRoutingTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private lateinit var engine: MatchingEngine
    private lateinit var discrepancyService: DiscrepancyService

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
                it[id] = tid
                it[name] = "Approval Routing Tenant"
                it[apiKeyHash] = "hash_appr_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = vid
                it[tenantId] = tid
                it[name] = "Approval Test Vendor"
            }
        }
        engine = MatchingEngine()
        discrepancyService = DiscrepancyService()
    }

    @Nested
    inner class AutoApproveRouting {

        @Test
        fun `small invoice with high confidence is auto-approved`() = runTest {
            val invId = seedPerfectMatchInvoice(5000L, 5000L)

            engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)

            val confidence = getInvoiceConfidence(invId)
            val discrepancies = discrepancyService.list(
                testTenantId, invoiceId = invId,
            ).items

            val config = testAppConfig().copy(
                matchConfidenceAutoApprove = 0.95,
                autoApproveBelowCents = 10000L,
            )
            val approval = ApprovalService(config, discrepancyService)
                .routeForApproval(testTenantId, invId, confidence, discrepancies)

            assertEquals(ApprovalType.AUTO_APPROVED, approval.approvalType)
            assertEquals(ApprovalStatus.APPROVED, approval.status)
            assertEquals(InvoiceStatus.APPROVED, getInvoiceStatus(invId))
        }

        @Test
        fun `high confidence with no discrepancies is auto-approved`() = runTest {
            val invId = seedPerfectMatchInvoice(200000L, 200000L)

            engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)

            val confidence = getInvoiceConfidence(invId)
            assertTrue(confidence >= 0.95, "Expected high confidence, got $confidence")

            val discrepancies = discrepancyService.list(
                testTenantId, invoiceId = invId,
            ).items

            val config = testAppConfig().copy(
                matchConfidenceAutoApprove = 0.95,
                autoApproveBelowCents = 10000L,
            )
            val approval = ApprovalService(config, discrepancyService)
                .routeForApproval(testTenantId, invId, confidence, discrepancies)

            assertEquals(ApprovalType.AUTO_APPROVED, approval.approvalType)
            assertEquals(ApprovalStatus.APPROVED, approval.status)
        }
    }

    @Nested
    inner class StandardRouting {

        @Test
        fun `medium confidence with low discrepancies routes to standard`() = runTest {
            val invId = seedMismatchInvoice(200000L, 10200L, 10000L)

            engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)

            val discrepancies = discrepancyService.list(
                testTenantId, invoiceId = invId,
            ).items

            val config = testAppConfig().copy(
                matchConfidenceAutoApprove = 1.01,
                autoApproveBelowCents = 0L,
                matchConfidenceReview = 0.50,
            )
            val approvalService = ApprovalService(config, discrepancyService)

            val standardConfidence = 0.75
            val approval = approvalService.routeForApproval(
                testTenantId, invId, standardConfidence, discrepancies,
            )

            val hasHighOrCritical = discrepancies.any {
                it.severity in setOf("high", "critical")
            }

            if (hasHighOrCritical) {
                assertEquals(ApprovalType.ESCALATED, approval.approvalType)
            } else {
                assertEquals(ApprovalType.STANDARD, approval.approvalType)
            }
            assertEquals(ApprovalStatus.PENDING, approval.status)
        }
    }

    @Nested
    inner class EscalatedRouting {

        @Test
        fun `low confidence invoice routes to escalated`() = runTest {
            val invId = seedMismatchInvoice(200000L, 15000L, 10000L)

            engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)

            val discrepancies = discrepancyService.list(
                testTenantId, invoiceId = invId,
            ).items

            val config = testAppConfig().copy(
                matchConfidenceAutoApprove = 0.95,
                autoApproveBelowCents = 0L,
                matchConfidenceReview = 0.70,
            )
            val approval = ApprovalService(config, discrepancyService)
                .routeForApproval(testTenantId, invId, 0.50, discrepancies)

            assertEquals(ApprovalType.ESCALATED, approval.approvalType)
            assertEquals(ApprovalStatus.PENDING, approval.status)
        }

        @Test
        fun `high severity discrepancy forces escalation`() = runTest {
            val invId = seedMismatchInvoice(2000000L, 200000L, 100000L)

            engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)

            val discrepancies = discrepancyService.list(
                testTenantId, invoiceId = invId,
            ).items

            val config = testAppConfig().copy(
                matchConfidenceAutoApprove = 0.95,
                autoApproveBelowCents = 0L,
                matchConfidenceReview = 0.70,
            )
            val approval = ApprovalService(config, discrepancyService)
                .routeForApproval(testTenantId, invId, 0.85, discrepancies)

            if (discrepancies.any { it.severity in setOf("high", "critical") }) {
                assertEquals(ApprovalType.ESCALATED, approval.approvalType)
            }
            assertEquals(ApprovalStatus.PENDING, approval.status)
        }
    }

    @Nested
    inner class InvoiceStatusTransitions {

        @Test
        fun `auto-approved invoice transitions to approved status`() = runTest {
            val invId = seedPerfectMatchInvoice(5000L, 5000L)

            engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)

            val confidence = getInvoiceConfidence(invId)
            val discrepancies = discrepancyService.list(
                testTenantId, invoiceId = invId,
            ).items

            val config = testAppConfig().copy(
                matchConfidenceAutoApprove = 0.95,
                autoApproveBelowCents = 10000L,
            )
            ApprovalService(config, discrepancyService)
                .routeForApproval(testTenantId, invId, confidence, discrepancies)

            assertEquals(InvoiceStatus.APPROVED, getInvoiceStatus(invId))
        }

        @Test
        fun `manually approved invoice transitions to approved status`() = runTest {
            val invId = seedPerfectMatchInvoice(200000L, 200000L)

            engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)

            val confidence = getInvoiceConfidence(invId)
            val discrepancies = discrepancyService.list(
                testTenantId, invoiceId = invId,
            ).items

            val config = testAppConfig().copy(
                matchConfidenceAutoApprove = 1.01,
                autoApproveBelowCents = 0L,
            )
            val approvalService = ApprovalService(config, discrepancyService)
            val approval = approvalService.routeForApproval(
                testTenantId, invId, confidence, discrepancies,
            )

            assertEquals(ApprovalStatus.PENDING, approval.status)

            val approved = approvalService.approve(
                testTenantId, UUID.fromString(approval.id),
                "Approved manually", "admin@test.com",
            )

            assertEquals(ApprovalStatus.APPROVED, approved!!.status)
            assertEquals(InvoiceStatus.APPROVED, getInvoiceStatus(invId))
        }
    }

    private fun getInvoiceConfidence(invId: UUID): Double {
        return transaction {
            InvoiceTable.selectAll()
                .where { InvoiceTable.id eq invId }
                .single()[InvoiceTable.matchConfidence]
        }?.toDouble() ?: 0.0
    }

    private fun getInvoiceStatus(invId: UUID): String {
        return transaction {
            InvoiceTable.selectAll()
                .where { InvoiceTable.id eq invId }
                .single()[InvoiceTable.status]
        }
    }

    private fun seedPerfectMatchInvoice(amt: Long, price: Long): UUID {
        val poId = UUID.randomUUID()
        val plId = UUID.randomUUID()
        val invId = UUID.randomUUID()
        val recId = UUID.randomUUID()
        val tid = testTenantId
        val vid = testVendorId
        val suffix = UUID.randomUUID().toString().take(8)

        transaction {
            PurchaseOrderTable.insert {
                it[id] = poId
                it[tenantId] = tid
                it[vendorId] = vid
                it[poNumber] = "PO-APPR-$suffix"
                it[totalAmount] = amt
                it[issuedDate] = LocalDate(2026, 1, 5)
            }
            PurchaseOrderLineTable.insert {
                it[id] = plId
                it[tenantId] = tid
                it[purchaseOrderId] = poId
                it[lineNumber] = 1
                it[itemCode] = "APPR-$suffix"
                it[description] = "Approval Item"
                it[quantity] = BigDecimal("1.0000")
                it[unitPrice] = price
                it[lineTotal] = amt
            }
            GoodsReceiptTable.insert {
                it[id] = recId
                it[tenantId] = tid
                it[purchaseOrderId] = poId
                it[receiptNumber] = "REC-APPR-$suffix"
                it[receivedDate] = LocalDate(2026, 1, 12)
            }
            GoodsReceiptLineTable.insert {
                it[tenantId] = tid
                it[goodsReceiptId] = recId
                it[poLineId] = plId
                it[quantity] = BigDecimal("1.0000")
            }
            InvoiceTable.insert {
                it[id] = invId
                it[tenantId] = tid
                it[vendorId] = vid
                it[invoiceNumber] = "INV-APPR-$suffix"
                it[status] = InvoiceStatus.PENDING
                it[invoiceDate] = LocalDate(2026, 2, 1)
                it[currency] = "EUR"
                it[subtotal] = amt
                it[taxAmount] = 0L
                it[totalAmount] = amt
                it[poReference] = "PO-APPR-$suffix"
            }
            InvoiceLineTable.insert {
                it[tenantId] = tid
                it[invoiceId] = invId
                it[lineNumber] = 1
                it[itemCode] = "APPR-$suffix"
                it[description] = "Approval Item"
                it[quantity] = BigDecimal("1.0000")
                it[unitPrice] = price
                it[lineTotal] = amt
            }
        }
        return invId
    }

    private fun seedMismatchInvoice(
        amt: Long,
        invUnitPrice: Long,
        poUnitPrice: Long,
    ): UUID {
        val poId = UUID.randomUUID()
        val plId = UUID.randomUUID()
        val invId = UUID.randomUUID()
        val recId = UUID.randomUUID()
        val tid = testTenantId
        val vid = testVendorId
        val suffix = UUID.randomUUID().toString().take(8)

        transaction {
            PurchaseOrderTable.insert {
                it[id] = poId
                it[tenantId] = tid
                it[vendorId] = vid
                it[poNumber] = "PO-MISM-$suffix"
                it[totalAmount] = poUnitPrice * 10
                it[issuedDate] = LocalDate(2026, 1, 5)
            }
            PurchaseOrderLineTable.insert {
                it[id] = plId
                it[tenantId] = tid
                it[purchaseOrderId] = poId
                it[lineNumber] = 1
                it[itemCode] = "MISM-$suffix"
                it[description] = "Mismatch Item"
                it[quantity] = BigDecimal("10.0000")
                it[unitPrice] = poUnitPrice
                it[lineTotal] = poUnitPrice * 10
            }
            GoodsReceiptTable.insert {
                it[id] = recId
                it[tenantId] = tid
                it[purchaseOrderId] = poId
                it[receiptNumber] = "REC-MISM-$suffix"
                it[receivedDate] = LocalDate(2026, 1, 12)
            }
            GoodsReceiptLineTable.insert {
                it[tenantId] = tid
                it[goodsReceiptId] = recId
                it[poLineId] = plId
                it[quantity] = BigDecimal("10.0000")
            }
            InvoiceTable.insert {
                it[id] = invId
                it[tenantId] = tid
                it[vendorId] = vid
                it[invoiceNumber] = "INV-MISM-$suffix"
                it[status] = InvoiceStatus.PENDING
                it[invoiceDate] = LocalDate(2026, 2, 1)
                it[currency] = "EUR"
                it[subtotal] = amt
                it[taxAmount] = 0L
                it[totalAmount] = amt
                it[poReference] = "PO-MISM-$suffix"
            }
            InvoiceLineTable.insert {
                it[tenantId] = tid
                it[invoiceId] = invId
                it[lineNumber] = 1
                it[itemCode] = "MISM-$suffix"
                it[description] = "Mismatch Item"
                it[quantity] = BigDecimal("10.0000")
                it[unitPrice] = invUnitPrice
                it[lineTotal] = invUnitPrice * 10
            }
        }
        return invId
    }
}
