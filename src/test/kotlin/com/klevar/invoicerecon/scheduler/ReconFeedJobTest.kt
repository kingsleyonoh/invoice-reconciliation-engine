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
import kotlinx.serialization.json.JsonArray

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.config.AppConfig
import com.klevar.invoicerecon.ecosystem.ReconClient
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
 * Tests for ReconFeedJob — collects paid invoices from last 24h
 * and pushes credit/debit transactions to the Recon Engine.
 */
class ReconFeedJobTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private lateinit var mockReconClient: ReconClient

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
                it[name] = "Recon Feed Test"
                it[apiKeyHash] = "hash_recon_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "Recon Vendor"
            }
        }
        mockReconClient = mockk()
    }

    private fun insertPaidInvoice(
        invoiceNumber: String = "INV-${UUID.randomUUID().toString().take(8)}",
        totalAmount: Long = 100000L,
        poReference: String? = "PO-001",
    ): UUID {
        val invId = UUID.randomUUID()
        val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
        transaction {
            InvoiceTable.insert {
                it[id] = invId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[InvoiceTable.invoiceNumber] = invoiceNumber
                it[status] = InvoiceStatus.PAID
                it[invoiceDate] = LocalDate(2026, 3, 1)
                it[currency] = "EUR"
                it[subtotal] = totalAmount
                it[taxAmount] = 0L
                it[InvoiceTable.totalAmount] = totalAmount
                it[InvoiceTable.poReference] = poReference
                it[updatedAt] = now // recently updated (within 24h)
            }
        }
        return invId
    }

    @Nested
    inner class PaidInvoiceCollection {

        @Test
        fun `collects recently paid invoices and sends to recon client`() = runTest {
            insertPaidInvoice()

            coEvery { mockReconClient.ingestBatch(any()) } returns true

            val job = ReconFeedJob(
                reconClient = mockReconClient,
                reconInvoiceSourceId = "inv-src",
                reconPoSourceId = "po-src",
            )
            job.execute()

            coVerify(atLeast = 1) {
                mockReconClient.ingestBatch(any())
            }
        }

        @Test
        fun `skips non-paid invoices`() = runTest {
            // Insert a pending invoice (not paid)
            val invId = UUID.randomUUID()
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
            transaction {
                InvoiceTable.insert {
                    it[id] = invId
                    it[tenantId] = testTenantId
                    it[vendorId] = testVendorId
                    it[invoiceNumber] = "INV-PENDING"
                    it[status] = InvoiceStatus.PENDING
                    it[invoiceDate] = LocalDate(2026, 3, 1)
                    it[currency] = "EUR"
                    it[subtotal] = 50000L
                    it[taxAmount] = 0L
                    it[totalAmount] = 50000L
                    it[updatedAt] = now
                }
            }

            val job = ReconFeedJob(
                reconClient = mockReconClient,
                reconInvoiceSourceId = "inv-src",
                reconPoSourceId = "po-src",
            )
            job.execute()

            coVerify(exactly = 0) {
                mockReconClient.ingestBatch(any())
            }
        }

        @Test
        fun `batch includes credit and debit transactions`() = runTest {
            insertPaidInvoice(poReference = "PO-RECON-001")

            val batchSlot = slot<JsonArray>()
            coEvery { mockReconClient.ingestBatch(capture(batchSlot)) } returns true

            val job = ReconFeedJob(
                reconClient = mockReconClient,
                reconInvoiceSourceId = "inv-src",
                reconPoSourceId = "po-src",
            )
            job.execute()

            val batch = batchSlot.captured
            assertTrue(batch.size >= 2, "Batch should have at least credit + debit")
        }
    }

    @Nested
    inner class ErrorHandling {

        @Test
        fun `handles recon client failure gracefully`() = runTest {
            insertPaidInvoice()

            coEvery {
                mockReconClient.ingestBatch(any())
            } throws RuntimeException("Recon Engine unavailable")

            val job = ReconFeedJob(
                reconClient = mockReconClient,
                reconInvoiceSourceId = "inv-src",
                reconPoSourceId = "po-src",
            )
            // Should not throw
            job.execute()
        }
    }
}
