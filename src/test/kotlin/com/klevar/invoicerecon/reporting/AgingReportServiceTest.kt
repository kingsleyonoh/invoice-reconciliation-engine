package com.klevar.invoicerecon.reporting

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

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
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.createInvoiceTables

/**
 * Tests for AgingReportService — groups open invoices by age buckets,
 * calculates outstanding amounts, highlights overdue invoices.
 */
class AgingReportServiceTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val tenantId2 = UUID.randomUUID()
    private val vendorId1 = UUID.randomUUID()
    private val vendorId2 = UUID.randomUUID()
    private lateinit var service: AgingReportService

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable)
            createInvoiceTables()
            createVendorsTable()
            exec("DELETE FROM invoice_lines")
            exec("DELETE FROM invoices")
            exec("DELETE FROM vendors")
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "Aging Test Tenant"
                it[TenantTable.apiKeyHash] = "hash_aging_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            TenantTable.insert {
                it[TenantTable.id] = tenantId2
                it[TenantTable.name] = "Other Tenant"
                it[TenantTable.apiKeyHash] = "hash_aging_other_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            exec(
                "INSERT INTO vendors (id, tenant_id, name, code) VALUES " +
                    "('$vendorId1', '$tenantId', 'Vendor Alpha', 'V-001')"
            )
            exec(
                "INSERT INTO vendors (id, tenant_id, name, code) VALUES " +
                    "('$vendorId2', '$tenantId', 'Vendor Beta', 'V-002')"
            )
        }
        service = AgingReportService()
    }

    private fun insertInvoice(
        tenantId: UUID = this.tenantId,
        vendorId: UUID = vendorId1,
        invoiceNumber: String = "INV-${UUID.randomUUID().toString().take(8)}",
        status: String = "pending",
        invoiceDate: String = "2026-04-01",
        dueDate: String? = null,
        totalAmount: Long = 10000L,
    ): UUID {
        val id = UUID.randomUUID()
        transaction {
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "status, invoice_date, due_date, subtotal, tax_amount, total_amount, " +
                    "created_at, updated_at) VALUES " +
                    "('$id', '$tenantId', '$vendorId', '$invoiceNumber', " +
                    "'$status', '$invoiceDate', ${if (dueDate != null) "'$dueDate'" else "NULL"}, " +
                    "${totalAmount - 1000}, 1000, $totalAmount, now(), now())"
            )
        }
        return id
    }

    @Nested
    inner class BasicAging {

        @Test
        fun `returns empty report when no invoices exist`() = runTest {
            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            assertNotNull(report)
            assertEquals(5, report.buckets.size)
            assertTrue(report.buckets.all { it.invoiceCount == 0 })
            assertTrue(report.buckets.all { it.totalAmountCents == 0L })
            assertEquals(0L, report.totalOutstandingCents)
            assertEquals(0, report.overdueCount)
        }

        @Test
        fun `groups invoice in current bucket (0-30 days)`() = runTest {
            insertInvoice(invoiceDate = "2026-04-01", totalAmount = 50000L)

            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            val currentBucket = report.buckets.first { it.label == "0-30" }
            assertEquals(1, currentBucket.invoiceCount)
            assertEquals(50000L, currentBucket.totalAmountCents)
        }

        @Test
        fun `groups invoice in 31-60 bucket`() = runTest {
            insertInvoice(invoiceDate = "2026-02-20", totalAmount = 30000L)

            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            val bucket = report.buckets.first { it.label == "31-60" }
            assertEquals(1, bucket.invoiceCount)
            assertEquals(30000L, bucket.totalAmountCents)
        }

        @Test
        fun `groups invoice in 61-90 bucket`() = runTest {
            insertInvoice(invoiceDate = "2026-01-20", totalAmount = 20000L)

            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            val bucket = report.buckets.first { it.label == "61-90" }
            assertEquals(1, bucket.invoiceCount)
            assertEquals(20000L, bucket.totalAmountCents)
        }

        @Test
        fun `groups invoice in 91-120 bucket`() = runTest {
            insertInvoice(invoiceDate = "2025-12-20", totalAmount = 15000L)

            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            val bucket = report.buckets.first { it.label == "91-120" }
            assertEquals(1, bucket.invoiceCount)
            assertEquals(15000L, bucket.totalAmountCents)
        }

        @Test
        fun `groups invoice in 120+ bucket`() = runTest {
            insertInvoice(invoiceDate = "2025-11-01", totalAmount = 8000L)

            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            val bucket = report.buckets.first { it.label == "120+" }
            assertEquals(1, bucket.invoiceCount)
            assertEquals(8000L, bucket.totalAmountCents)
        }

        @Test
        fun `calculates total outstanding across all buckets`() = runTest {
            insertInvoice(invoiceDate = "2026-04-01", totalAmount = 10000L)
            insertInvoice(invoiceDate = "2026-02-20", totalAmount = 20000L)
            insertInvoice(invoiceDate = "2025-11-01", totalAmount = 5000L)

            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            assertEquals(35000L, report.totalOutstandingCents)
        }
    }

    @Nested
    inner class OverdueDetection {

        @Test
        fun `highlights overdue invoices (past due_date)`() = runTest {
            insertInvoice(invoiceDate = "2026-03-01", dueDate = "2026-04-01")
            insertInvoice(invoiceDate = "2026-03-15", dueDate = "2026-04-20")

            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            assertEquals(1, report.overdueCount)
        }

        @Test
        fun `does not count invoices without due_date as overdue`() = runTest {
            insertInvoice(invoiceDate = "2026-03-01", dueDate = null)

            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            assertEquals(0, report.overdueCount)
        }
    }

    @Nested
    inner class VendorFilter {

        @Test
        fun `filters by vendor_id when specified`() = runTest {
            insertInvoice(vendorId = vendorId1, totalAmount = 10000L)
            insertInvoice(vendorId = vendorId2, totalAmount = 20000L)

            val report = service.generate(tenantId, vendorId = vendorId1, asOf = LocalDate(2026, 4, 15))

            assertEquals(10000L, report.totalOutstandingCents)
        }

        @Test
        fun `includes vendor breakdown in report`() = runTest {
            insertInvoice(vendorId = vendorId1, totalAmount = 10000L)
            insertInvoice(vendorId = vendorId1, totalAmount = 5000L)
            insertInvoice(vendorId = vendorId2, totalAmount = 20000L)

            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            assertEquals(2, report.vendorBreakdown.size)
            val v1 = report.vendorBreakdown.first { it.vendorId == vendorId1.toString() }
            assertEquals(15000L, v1.totalAmountCents)
            assertEquals(2, v1.invoiceCount)
        }
    }

    @Nested
    inner class StatusFiltering {

        @Test
        fun `excludes paid invoices from aging`() = runTest {
            insertInvoice(status = "pending", totalAmount = 10000L)
            insertInvoice(status = "paid", totalAmount = 50000L)

            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            assertEquals(10000L, report.totalOutstandingCents)
        }

        @Test
        fun `excludes rejected invoices from aging`() = runTest {
            insertInvoice(status = "pending", totalAmount = 10000L)
            insertInvoice(status = "rejected", totalAmount = 30000L)

            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            assertEquals(10000L, report.totalOutstandingCents)
        }

        @Test
        fun `includes matched and partial_match invoices`() = runTest {
            insertInvoice(status = "matched", totalAmount = 10000L)
            insertInvoice(status = "partial_match", totalAmount = 20000L)
            insertInvoice(status = "approved", totalAmount = 30000L)

            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            assertEquals(60000L, report.totalOutstandingCents)
        }
    }

    @Nested
    inner class TenantIsolation {

        @Test
        fun `does not include invoices from other tenants`() = runTest {
            insertInvoice(tenantId = tenantId, totalAmount = 10000L)
            // Other tenant needs its own vendor
            val otherVendor = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO vendors (id, tenant_id, name) VALUES " +
                        "('$otherVendor', '$tenantId2', 'Other Vendor')"
                )
            }
            insertInvoice(tenantId = tenantId2, vendorId = otherVendor, totalAmount = 99000L)

            val report = service.generate(tenantId, asOf = LocalDate(2026, 4, 15))

            assertEquals(10000L, report.totalOutstandingCents)
        }
    }
}
