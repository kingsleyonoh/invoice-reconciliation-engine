package com.klevar.invoicerecon.scheduler

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertTrue

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonObject

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.ecosystem.NotificationClient
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.InvoiceLineTable
import com.klevar.invoicerecon.invoice.InvoiceStatus
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.matching.MatchResultTable
import com.klevar.invoicerecon.matching.MatchRunTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.receipt.GoodsReceiptLineTable
import com.klevar.invoicerecon.receipt.GoodsReceiptTable
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for AgingAlertJob — scans for overdue invoices and sends
 * notification events.
 */
class AgingAlertJobTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private lateinit var mockNotificationClient: NotificationClient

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
                it[name] = "Aging Alert Test"
                it[apiKeyHash] = "hash_aging_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "Aging Vendor"
            }
        }
        mockNotificationClient = mockk()
    }

    private fun insertInvoice(
        status: String = InvoiceStatus.PENDING,
        dueDate: LocalDate? = LocalDate(2026, 1, 1), // past due
        invoiceNumber: String = "INV-${UUID.randomUUID().toString().take(8)}",
    ): UUID {
        val invId = UUID.randomUUID()
        transaction {
            InvoiceTable.insert {
                it[id] = invId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[InvoiceTable.invoiceNumber] = invoiceNumber
                it[InvoiceTable.status] = status
                it[invoiceDate] = LocalDate(2026, 1, 1)
                it[InvoiceTable.dueDate] = dueDate
                it[currency] = "EUR"
                it[subtotal] = 50000L
                it[taxAmount] = 0L
                it[totalAmount] = 50000L
            }
        }
        return invId
    }

    @Nested
    inner class OverdueDetection {

        @Test
        fun `sends notification for overdue pending invoice`() = runTest {
            insertInvoice(
                status = InvoiceStatus.PENDING,
                dueDate = LocalDate(2026, 1, 1), // past due
            )

            coEvery {
                mockNotificationClient.sendEvent(any(), any(), any())
            } returns true

            val job = AgingAlertJob(mockNotificationClient)
            job.execute()

            coVerify(atLeast = 1) {
                mockNotificationClient.sendEvent(
                    eq("invoice.overdue"),
                    eq(testTenantId),
                    any(),
                )
            }
        }

        @Test
        fun `sends notification for overdue matched invoice`() = runTest {
            insertInvoice(
                status = InvoiceStatus.MATCHED,
                dueDate = LocalDate(2026, 1, 1),
            )

            coEvery {
                mockNotificationClient.sendEvent(any(), any(), any())
            } returns true

            val job = AgingAlertJob(mockNotificationClient)
            job.execute()

            coVerify(atLeast = 1) {
                mockNotificationClient.sendEvent(
                    eq("invoice.overdue"),
                    any(),
                    any(),
                )
            }
        }

        @Test
        fun `skips terminal status invoices (paid)`() = runTest {
            insertInvoice(
                status = InvoiceStatus.PAID,
                dueDate = LocalDate(2026, 1, 1),
            )

            val job = AgingAlertJob(mockNotificationClient)
            job.execute()

            coVerify(exactly = 0) {
                mockNotificationClient.sendEvent(any(), any(), any())
            }
        }

        @Test
        fun `skips terminal status invoices (rejected)`() = runTest {
            insertInvoice(
                status = InvoiceStatus.REJECTED,
                dueDate = LocalDate(2026, 1, 1),
            )

            val job = AgingAlertJob(mockNotificationClient)
            job.execute()

            coVerify(exactly = 0) {
                mockNotificationClient.sendEvent(any(), any(), any())
            }
        }

        @Test
        fun `skips invoices with no due_date`() = runTest {
            insertInvoice(
                status = InvoiceStatus.PENDING,
                dueDate = null,
            )

            val job = AgingAlertJob(mockNotificationClient)
            job.execute()

            coVerify(exactly = 0) {
                mockNotificationClient.sendEvent(any(), any(), any())
            }
        }

        @Test
        fun `skips invoices with future due_date`() = runTest {
            insertInvoice(
                status = InvoiceStatus.PENDING,
                dueDate = LocalDate(2099, 12, 31), // far future
            )

            val job = AgingAlertJob(mockNotificationClient)
            job.execute()

            coVerify(exactly = 0) {
                mockNotificationClient.sendEvent(any(), any(), any())
            }
        }
    }

    @Nested
    inner class NotificationPayload {

        @Test
        fun `notification payload includes invoice details`() = runTest {
            val invId = insertInvoice(
                status = InvoiceStatus.PENDING,
                dueDate = LocalDate(2026, 1, 15),
                invoiceNumber = "INV-AGING-001",
            )

            val payloadSlot = slot<JsonObject>()
            coEvery {
                mockNotificationClient.sendEvent(any(), any(), capture(payloadSlot))
            } returns true

            val job = AgingAlertJob(mockNotificationClient)
            job.execute()

            val payload = payloadSlot.captured
            assertTrue(payload.containsKey("invoice_id"))
            assertTrue(payload.containsKey("invoice_number"))
            assertTrue(payload.containsKey("due_date"))
        }
    }

    @Nested
    inner class ErrorHandling {

        @Test
        fun `handles notification failure gracefully`() = runTest {
            insertInvoice(
                status = InvoiceStatus.PENDING,
                dueDate = LocalDate(2026, 1, 1),
            )

            coEvery {
                mockNotificationClient.sendEvent(any(), any(), any())
            } throws RuntimeException("Notification Hub down")

            val job = AgingAlertJob(mockNotificationClient)
            // Should not throw
            job.execute()
        }
    }
}
