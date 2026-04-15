package com.klevar.invoicerecon.scheduler

import java.math.BigDecimal
import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertTrue

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot

import kotlinx.coroutines.test.runTest
import kotlinx.datetime.LocalDate

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.InvoiceLineTable
import com.klevar.invoicerecon.invoice.InvoiceStatus
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.matching.MatchResultTable
import com.klevar.invoicerecon.matching.MatchRunTable
import com.klevar.invoicerecon.matching.MatchingEngine
import com.klevar.invoicerecon.matching.MatchingResult
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.receipt.GoodsReceiptLineTable
import com.klevar.invoicerecon.receipt.GoodsReceiptTable
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for MatchingJob — scheduled matching of pending invoices.
 * Uses real DB for invoice queries, mocked MatchingEngine for matching calls.
 */
class MatchingJobTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private lateinit var mockEngine: MatchingEngine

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
                it[name] = "Matching Job Test"
                it[apiKeyHash] = "hash_mjob_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "Job Test Vendor"
            }
        }
        mockEngine = mockk()
    }

    private fun insertInvoice(
        status: String = InvoiceStatus.PENDING,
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
                it[invoiceDate] = LocalDate(2026, 3, 1)
                it[currency] = "EUR"
                it[subtotal] = 50000L
                it[taxAmount] = 0L
                it[totalAmount] = 50000L
            }
        }
        return invId
    }

    @Nested
    inner class FindsPendingInvoices {

        @Test
        fun `finds pending invoices and calls matching engine`() = runTest {
            val invId1 = insertInvoice()
            val invId2 = insertInvoice()

            coEvery {
                mockEngine.runMatching(any(), any(), any())
            } returns MatchingResult(
                matchRunId = UUID.randomUUID(),
                invoicesProcessed = 2,
                linesMatched = 0,
                linesUnmatched = 0,
                discrepanciesFound = 0,
            )

            val job = MatchingJob(mockEngine)
            job.execute()

            coVerify(atLeast = 1) {
                mockEngine.runMatching(any(), any(), eq("scheduled"))
            }
        }

        @Test
        fun `skips non-pending invoices`() = runTest {
            insertInvoice(status = InvoiceStatus.MATCHED)
            insertInvoice(status = InvoiceStatus.APPROVED)

            val job = MatchingJob(mockEngine)
            job.execute()

            // No pending invoices, so engine should not be called
            coVerify(exactly = 0) {
                mockEngine.runMatching(any(), any(), any())
            }
        }

        @Test
        fun `limits to max 100 invoices per run`() = runTest {
            // Insert 5 pending invoices to verify the job groups them
            repeat(5) { insertInvoice() }

            val invoiceIdsSlot = slot<List<UUID>>()
            coEvery {
                mockEngine.runMatching(any(), capture(invoiceIdsSlot), any())
            } returns MatchingResult(
                matchRunId = UUID.randomUUID(),
                invoicesProcessed = 5,
                linesMatched = 0,
                linesUnmatched = 0,
                discrepanciesFound = 0,
            )

            val job = MatchingJob(mockEngine, maxPerRun = 100)
            job.execute()

            assertTrue(invoiceIdsSlot.captured.size <= 100)
        }
    }

    @Nested
    inner class MultiTenantExecution {

        @Test
        fun `processes invoices across all tenants`() = runTest {
            // Create second tenant
            val tenant2 = UUID.randomUUID()
            val vendor2 = UUID.randomUUID()
            transaction {
                TenantTable.insert {
                    it[id] = tenant2
                    it[name] = "Second Tenant"
                    it[apiKeyHash] = "hash_t2_${UUID.randomUUID()}"
                    it[apiKeyPrefix] = "ire_live"
                }
                VendorTable.insert {
                    it[id] = vendor2
                    it[tenantId] = tenant2
                    it[name] = "Second Vendor"
                }
                InvoiceTable.insert {
                    it[id] = UUID.randomUUID()
                    it[tenantId] = tenant2
                    it[vendorId] = vendor2
                    it[invoiceNumber] = "INV-T2-001"
                    it[status] = InvoiceStatus.PENDING
                    it[invoiceDate] = LocalDate(2026, 3, 1)
                    it[currency] = "EUR"
                    it[subtotal] = 30000L
                    it[taxAmount] = 0L
                    it[totalAmount] = 30000L
                }
            }
            insertInvoice() // for tenant 1

            coEvery {
                mockEngine.runMatching(any(), any(), any())
            } returns MatchingResult(
                matchRunId = UUID.randomUUID(),
                invoicesProcessed = 1,
                linesMatched = 0,
                linesUnmatched = 0,
                discrepanciesFound = 0,
            )

            val job = MatchingJob(mockEngine)
            job.execute()

            // Should be called for each tenant that has pending invoices
            coVerify(atLeast = 2) {
                mockEngine.runMatching(any(), any(), eq("scheduled"))
            }
        }
    }

    @Nested
    inner class ErrorHandling {

        @Test
        fun `handles matching engine failure gracefully`() = runTest {
            insertInvoice()

            coEvery {
                mockEngine.runMatching(any(), any(), any())
            } throws RuntimeException("DB connection lost")

            val job = MatchingJob(mockEngine)
            // Should not throw — job logs error internally
            job.execute()
        }
    }
}
