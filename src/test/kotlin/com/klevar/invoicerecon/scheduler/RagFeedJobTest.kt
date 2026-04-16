package com.klevar.invoicerecon.scheduler

import java.util.UUID

import kotlin.test.assertTrue

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.Clock
import kotlinx.datetime.LocalDate
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.json.JsonObject

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.ecosystem.RagClient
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
 * Tests for RagFeedJob — collects approved invoices from last 24h,
 * generates Markdown summaries, and uploads to RAG Platform.
 */
class RagFeedJobTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private lateinit var mockRagClient: RagClient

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
                it[name] = "RAG Feed Test"
                it[apiKeyHash] = "hash_rag_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "RAG Vendor"
            }
        }
        mockRagClient = mockk()
    }

    private fun insertApprovedInvoice(
        invoiceNumber: String = "INV-${UUID.randomUUID().toString().take(8)}",
        totalAmount: Long = 75000L,
    ): UUID {
        val invId = UUID.randomUUID()
        val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
        transaction {
            InvoiceTable.insert {
                it[id] = invId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[InvoiceTable.invoiceNumber] = invoiceNumber
                it[status] = InvoiceStatus.APPROVED
                it[invoiceDate] = LocalDate(2026, 3, 1)
                it[dueDate] = LocalDate(2026, 4, 1)
                it[currency] = "EUR"
                it[subtotal] = totalAmount
                it[taxAmount] = 0L
                it[InvoiceTable.totalAmount] = totalAmount
                it[poReference] = "PO-RAG-001"
                it[updatedAt] = now // recently updated (within 24h)
            }
        }
        return invId
    }

    @Nested
    inner class ApprovedInvoiceCollection {

        @Test
        fun `collects recently approved invoices and uploads to RAG`() = runTest {
            insertApprovedInvoice(invoiceNumber = "INV-RAG-001")

            coEvery {
                mockRagClient.uploadDocument(any(), any(), any(), any())
            } returns "doc-123"

            val job = RagFeedJob(mockRagClient)
            job.execute()

            coVerify(atLeast = 1) {
                mockRagClient.uploadDocument(
                    eq(testTenantId),
                    any(),
                    any(),
                    any(),
                )
            }
        }

        @Test
        fun `skips non-approved invoices`() = runTest {
            val invId = UUID.randomUUID()
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
            transaction {
                InvoiceTable.insert {
                    it[id] = invId
                    it[tenantId] = testTenantId
                    it[vendorId] = testVendorId
                    it[invoiceNumber] = "INV-PENDING-RAG"
                    it[status] = InvoiceStatus.PENDING
                    it[invoiceDate] = LocalDate(2026, 3, 1)
                    it[currency] = "EUR"
                    it[subtotal] = 50000L
                    it[taxAmount] = 0L
                    it[totalAmount] = 50000L
                    it[updatedAt] = now
                }
            }

            val job = RagFeedJob(mockRagClient)
            job.execute()

            coVerify(exactly = 0) {
                mockRagClient.uploadDocument(any(), any(), any(), any())
            }
        }

        @Test
        fun `uploads multiple approved invoices individually`() = runTest {
            insertApprovedInvoice(invoiceNumber = "INV-RAG-A")
            insertApprovedInvoice(invoiceNumber = "INV-RAG-B")

            coEvery {
                mockRagClient.uploadDocument(any(), any(), any(), any())
            } returns "doc-id"

            val job = RagFeedJob(mockRagClient)
            job.execute()

            coVerify(atLeast = 2) {
                mockRagClient.uploadDocument(any(), any(), any(), any())
            }
        }
    }

    @Nested
    inner class MarkdownContent {

        @Test
        fun `generated markdown contains invoice details`() = runTest {
            insertApprovedInvoice(
                invoiceNumber = "INV-MD-001",
                totalAmount = 125000L,
            )

            val contentSlot = slot<String>()
            coEvery {
                mockRagClient.uploadDocument(any(), any(), capture(contentSlot), any())
            } returns "doc-md"

            val job = RagFeedJob(mockRagClient)
            job.execute()

            val content = contentSlot.captured
            assertTrue(content.contains("INV-MD-001"), "Markdown should contain invoice number")
            assertTrue(content.contains("125000") || content.contains("1,250.00") || content.contains("1250"),
                "Markdown should contain amount information")
        }

        @Test
        fun `document title contains invoice number`() = runTest {
            insertApprovedInvoice(invoiceNumber = "INV-TITLE-001")

            val titleSlot = slot<String>()
            coEvery {
                mockRagClient.uploadDocument(any(), capture(titleSlot), any(), any())
            } returns "doc-title"

            val job = RagFeedJob(mockRagClient)
            job.execute()

            assertTrue(
                titleSlot.captured.contains("INV-TITLE-001"),
                "Title should contain invoice number",
            )
        }
    }

    @Nested
    inner class ErrorHandling {

        @Test
        fun `handles RAG client failure gracefully`() = runTest {
            insertApprovedInvoice()

            coEvery {
                mockRagClient.uploadDocument(any(), any(), any(), any())
            } throws RuntimeException("RAG Platform down")

            val job = RagFeedJob(mockRagClient)
            // Should not throw
            job.execute()
        }

        @Test
        fun `continues uploading after one failure`() = runTest {
            insertApprovedInvoice(invoiceNumber = "INV-FAIL")
            insertApprovedInvoice(invoiceNumber = "INV-PASS")

            var callCount = 0
            coEvery {
                mockRagClient.uploadDocument(any(), any(), any(), any())
            } answers {
                callCount++
                if (callCount == 1) throw RuntimeException("First upload fails")
                "doc-ok"
            }

            val job = RagFeedJob(mockRagClient)
            job.execute()

            // Should attempt both uploads
            coVerify(atLeast = 2) {
                mockRagClient.uploadDocument(any(), any(), any(), any())
            }
        }
    }
}
