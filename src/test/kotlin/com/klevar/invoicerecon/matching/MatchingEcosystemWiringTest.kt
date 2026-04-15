package com.klevar.invoicerecon.matching

import java.math.BigDecimal
import java.util.UUID

import kotlin.test.assertTrue

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk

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
import com.klevar.invoicerecon.ecosystem.NatsPublisher
import com.klevar.invoicerecon.ecosystem.NotificationClient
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
 * Tests for wiring MatchingEngine -> NatsPublisher and NotificationClient.
 * Verifies discrepancy detection publishes NATS events.
 */
class MatchingEcosystemWiringTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private lateinit var mockNatsPublisher: NatsPublisher
    private lateinit var mockNotificationClient: NotificationClient
    private lateinit var engine: MatchingEngine

    @BeforeEach
    fun setup() {
        ensureDatabase()
        mockNatsPublisher = mockk(relaxed = true)
        mockNotificationClient = mockk(relaxed = true)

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
                it[name] = "Matching Wiring Test"
                it[apiKeyHash] = "hash_matching_wiring_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "Test Vendor"
            }
        }
    }

    private fun createEngine(
        natsPublisher: NatsPublisher? = null,
        notificationClient: NotificationClient? = null,
    ): MatchingEngine {
        engine = MatchingEngine(
            natsPublisher = natsPublisher,
            notificationClient = notificationClient,
        )
        return engine
    }

    private fun insertPo(poNumber: String = "PO-001", totalAmount: Long = 100000L): UUID {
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

    private fun insertPoLine(
        poId: UUID, itemCode: String = "ITEM-A",
        quantity: BigDecimal = BigDecimal("10.0000"),
        unitPrice: Long = 10000L, lineTotal: Long = 100000L,
    ): UUID {
        val lineId = UUID.randomUUID()
        transaction {
            PurchaseOrderLineTable.insert {
                it[id] = lineId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = poId
                it[lineNumber] = 1
                it[PurchaseOrderLineTable.itemCode] = itemCode
                it[description] = "Widget A"
                it[PurchaseOrderLineTable.quantity] = quantity
                it[PurchaseOrderLineTable.unitPrice] = unitPrice
                it[PurchaseOrderLineTable.lineTotal] = lineTotal
            }
        }
        return lineId
    }

    private fun insertInvoice(
        poReference: String? = "PO-001",
        totalAmount: Long = 100000L,
    ): UUID {
        val invId = UUID.randomUUID()
        transaction {
            InvoiceTable.insert {
                it[id] = invId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[invoiceNumber] = "INV-${invId.toString().take(8)}"
                it[status] = InvoiceStatus.PENDING
                it[invoiceDate] = LocalDate(2026, 2, 1)
                it[currency] = "EUR"
                it[subtotal] = totalAmount
                it[taxAmount] = 0L
                it[InvoiceTable.totalAmount] = totalAmount
                it[InvoiceTable.poReference] = poReference
            }
        }
        return invId
    }

    private fun insertInvoiceLine(
        invoiceId: UUID, itemCode: String = "ITEM-A",
        quantity: BigDecimal = BigDecimal("10.0000"),
        unitPrice: Long = 10000L, lineTotal: Long = 100000L,
    ): UUID {
        val lineId = UUID.randomUUID()
        transaction {
            InvoiceLineTable.insert {
                it[id] = lineId
                it[tenantId] = testTenantId
                it[InvoiceLineTable.invoiceId] = invoiceId
                it[lineNumber] = 1
                it[InvoiceLineTable.itemCode] = itemCode
                it[description] = "Widget A"
                it[InvoiceLineTable.quantity] = quantity
                it[InvoiceLineTable.unitPrice] = unitPrice
                it[InvoiceLineTable.lineTotal] = lineTotal
            }
        }
        return lineId
    }

    private fun insertReceipt(poId: UUID, poLineId: UUID): UUID {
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
                it[GoodsReceiptLineTable.quantity] = BigDecimal("10.0000")
            }
        }
        return receiptLineId
    }

    @Nested
    inner class NatsDiscrepancyPublishing {

        @Test
        fun `publishes NATS event when discrepancies detected`() = runTest {
            coEvery { mockNatsPublisher.publish(any(), any()) } returns true

            createEngine(natsPublisher = mockNatsPublisher)

            // Invoice with no PO reference -> unmatched -> discrepancy
            val invId = insertInvoice(poReference = null, totalAmount = 50000L)
            insertInvoiceLine(invId, unitPrice = 50000L, lineTotal = 50000L)

            engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(invId),
                triggerSource = TriggerSource.MANUAL,
            )

            coVerify(atLeast = 1) {
                mockNatsPublisher.publish(
                    eq("invoice.discrepancy.detected"),
                    match { payload ->
                        payload.contains(testTenantId.toString()) &&
                            payload.contains(invId.toString())
                    },
                )
            }
        }

        @Test
        fun `does not publish NATS event when no discrepancies`() = runTest {
            createEngine(natsPublisher = mockNatsPublisher)

            // Perfect match: PO + receipt + identical amounts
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

            coVerify(exactly = 0) {
                mockNatsPublisher.publish(any(), any())
            }
        }

        @Test
        fun `does not publish when NATS publisher is null`() = runTest {
            createEngine(natsPublisher = null)

            val invId = insertInvoice(poReference = null)
            insertInvoiceLine(invId)

            // Should not throw even with null publisher
            engine.runMatching(
                tenantId = testTenantId,
                invoiceIds = listOf(invId),
                triggerSource = TriggerSource.MANUAL,
            )

            // No exception = success; null publisher means no NATS calls possible
        }
    }
}
