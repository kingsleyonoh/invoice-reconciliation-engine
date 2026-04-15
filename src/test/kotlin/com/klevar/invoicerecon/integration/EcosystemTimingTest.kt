package com.klevar.invoicerecon.integration

import java.math.BigDecimal
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList

import kotlin.test.assertEquals
import kotlin.test.assertTrue

import io.mockk.coEvery
import io.mockk.mockk

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonObject

import com.klevar.invoicerecon.approval.ApprovalService
import com.klevar.invoicerecon.approval.ApprovalTable
import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.discrepancy.DiscrepancyService
import com.klevar.invoicerecon.discrepancy.DiscrepancyTable
import com.klevar.invoicerecon.ecosystem.NotificationClient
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
 * Ecosystem timing verification (PRD Section 15).
 * Uses MockK to capture NotificationClient calls with timing data,
 * measuring latency from discrepancy detection to notification dispatch.
 */
class EcosystemTimingTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()

    private data class CapturedEvent(
        val eventType: String,
        val tid: UUID,
        val payload: JsonObject,
        val capturedAtMs: Long,
    )

    private val capturedEvents = CopyOnWriteArrayList<CapturedEvent>()
    private lateinit var mockNotificationClient: NotificationClient

    @BeforeEach
    fun setup() {
        ensureDatabase()
        capturedEvents.clear()

        mockNotificationClient = mockk<NotificationClient>()
        coEvery {
            mockNotificationClient.sendEvent(any(), any(), any())
        } coAnswers {
            val eventType = firstArg<String>()
            val tid = secondArg<UUID>()
            val payload = thirdArg<JsonObject>()
            capturedEvents.add(
                CapturedEvent(eventType, tid, payload, System.currentTimeMillis()),
            )
            true
        }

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
                it[name] = "Timing Test Tenant"
                it[apiKeyHash] = "hash_timing_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = vid
                it[tenantId] = tid
                it[name] = "Timing Test Vendor"
            }
        }
    }

    @Test
    fun `matching with discrepancy detection completes within 500ms`() = runTest {
        seedInvoiceWithPriceMismatch()

        val engine = MatchingEngine()
        val startMs = System.currentTimeMillis()
        val result = engine.runMatching(testTenantId, null, TriggerSource.MANUAL)
        val matchDurationMs = System.currentTimeMillis() - startMs

        assertTrue(
            result.discrepanciesFound > 0,
            "Expected discrepancies from price mismatch invoice",
        )
        assertTrue(
            matchDurationMs < 500,
            "Matching + discrepancy detection took ${matchDurationMs}ms, expected < 500ms",
        )
    }

    @Test
    fun `approval routing notification fires within 500ms`() = runTest {
        val invId = seedPerfectMatchInvoice()
        val engine = MatchingEngine(notificationClient = mockNotificationClient)
        engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)

        val confidence = transaction {
            InvoiceTable.selectAll()
                .where { InvoiceTable.id eq invId }
                .single()[InvoiceTable.matchConfidence]
        }!!.toDouble()

        val discrepancyService = DiscrepancyService(
            notificationClient = mockNotificationClient,
        )
        val discrepancies = discrepancyService.list(testTenantId, invoiceId = invId).items

        val config = testAppConfig().copy(
            notificationHubEnabled = true,
            matchConfidenceAutoApprove = 0.95,
            autoApproveBelowCents = 10000L,
        )
        val approvalService = ApprovalService(
            config, discrepancyService, notificationClient = mockNotificationClient,
        )

        val startMs = System.currentTimeMillis()
        approvalService.routeForApproval(testTenantId, invId, confidence, discrepancies)
        val approvalDurationMs = System.currentTimeMillis() - startMs

        assertTrue(capturedEvents.isNotEmpty(), "Expected notification events")
        assertTrue(
            approvalDurationMs < 500,
            "Approval routing + notification took ${approvalDurationMs}ms, expected < 500ms",
        )

        val event = capturedEvents.first()
        assertEquals(testTenantId, event.tid)
        assertTrue(event.eventType.startsWith("invoice."))
    }

    @Test
    fun `notification payload contains correct event details`() = runTest {
        val invId = seedPerfectMatchInvoice()
        val engine = MatchingEngine(notificationClient = mockNotificationClient)
        engine.runMatching(testTenantId, listOf(invId), TriggerSource.MANUAL)

        val confidence = transaction {
            InvoiceTable.selectAll()
                .where { InvoiceTable.id eq invId }
                .single()[InvoiceTable.matchConfidence]
        }!!.toDouble()

        val discrepancyService = DiscrepancyService(
            notificationClient = mockNotificationClient,
        )
        val discrepancies = discrepancyService.list(testTenantId, invoiceId = invId).items

        val config = testAppConfig().copy(
            notificationHubEnabled = true,
            matchConfidenceAutoApprove = 0.95,
            autoApproveBelowCents = 10000L,
        )
        val approvalService = ApprovalService(
            config, discrepancyService, notificationClient = mockNotificationClient,
        )
        approvalService.routeForApproval(testTenantId, invId, confidence, discrepancies)

        assertTrue(capturedEvents.isNotEmpty(), "Expected notification events")
        val payloadStr = capturedEvents.first().payload.toString()
        assertTrue(payloadStr.contains("invoice_id"))
        assertTrue(payloadStr.contains("approval_id"))
    }

    private fun seedInvoiceWithPriceMismatch() {
        val tid = testTenantId
        val vid = testVendorId
        transaction {
            val poId = UUID.randomUUID()
            val plId = UUID.randomUUID()
            PurchaseOrderTable.insert {
                it[id] = poId
                it[tenantId] = tid
                it[vendorId] = vid
                it[poNumber] = "PO-TIME-001"
                it[totalAmount] = 100000L
                it[issuedDate] = LocalDate(2026, 1, 5)
            }
            PurchaseOrderLineTable.insert {
                it[id] = plId
                it[tenantId] = tid
                it[purchaseOrderId] = poId
                it[lineNumber] = 1
                it[itemCode] = "WIDGET-T"
                it[description] = "Timing Widget"
                it[quantity] = BigDecimal("10.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 100000L
            }
            val recId = UUID.randomUUID()
            GoodsReceiptTable.insert {
                it[id] = recId
                it[tenantId] = tid
                it[purchaseOrderId] = poId
                it[receiptNumber] = "REC-TIME-001"
                it[receivedDate] = LocalDate(2026, 1, 12)
            }
            GoodsReceiptLineTable.insert {
                it[tenantId] = tid
                it[goodsReceiptId] = recId
                it[poLineId] = plId
                it[quantity] = BigDecimal("10.0000")
            }
            val invId = UUID.randomUUID()
            InvoiceTable.insert {
                it[id] = invId
                it[tenantId] = tid
                it[vendorId] = vid
                it[invoiceNumber] = "INV-TIME-001"
                it[status] = InvoiceStatus.PENDING
                it[invoiceDate] = LocalDate(2026, 2, 1)
                it[currency] = "EUR"
                it[subtotal] = 150000L
                it[taxAmount] = 0L
                it[totalAmount] = 150000L
                it[poReference] = "PO-TIME-001"
            }
            InvoiceLineTable.insert {
                it[tenantId] = tid
                it[invoiceId] = invId
                it[lineNumber] = 1
                it[itemCode] = "WIDGET-T"
                it[description] = "Timing Widget"
                it[quantity] = BigDecimal("10.0000")
                it[unitPrice] = 15000L
                it[lineTotal] = 150000L
            }
        }
    }

    private fun seedPerfectMatchInvoice(): UUID {
        val invId = UUID.randomUUID()
        val tid = testTenantId
        val vid = testVendorId
        transaction {
            SchemaUtils.create(DiscrepancyTable, ApprovalTable)
            ApprovalTable.deleteAll()
            DiscrepancyTable.deleteAll()

            val poId = UUID.randomUUID()
            val plId = UUID.randomUUID()
            PurchaseOrderTable.insert {
                it[id] = poId
                it[tenantId] = tid
                it[vendorId] = vid
                it[poNumber] = "PO-TIME-002"
                it[totalAmount] = 5000L
                it[issuedDate] = LocalDate(2026, 1, 5)
            }
            PurchaseOrderLineTable.insert {
                it[id] = plId
                it[tenantId] = tid
                it[purchaseOrderId] = poId
                it[lineNumber] = 1
                it[itemCode] = "SMALL-ITEM"
                it[description] = "Small Item"
                it[quantity] = BigDecimal("1.0000")
                it[unitPrice] = 5000L
                it[lineTotal] = 5000L
            }
            val recId = UUID.randomUUID()
            GoodsReceiptTable.insert {
                it[id] = recId
                it[tenantId] = tid
                it[purchaseOrderId] = poId
                it[receiptNumber] = "REC-TIME-002"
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
                it[invoiceNumber] = "INV-TIME-002"
                it[status] = InvoiceStatus.PENDING
                it[invoiceDate] = LocalDate(2026, 2, 1)
                it[currency] = "EUR"
                it[subtotal] = 5000L
                it[taxAmount] = 0L
                it[totalAmount] = 5000L
                it[poReference] = "PO-TIME-002"
            }
            InvoiceLineTable.insert {
                it[tenantId] = tid
                it[invoiceId] = invId
                it[lineNumber] = 1
                it[itemCode] = "SMALL-ITEM"
                it[description] = "Small Item"
                it[quantity] = BigDecimal("1.0000")
                it[unitPrice] = 5000L
                it[lineTotal] = 5000L
            }
        }
        return invId
    }
}
