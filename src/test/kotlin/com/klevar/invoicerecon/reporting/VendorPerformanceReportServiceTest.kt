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
import com.klevar.invoicerecon.discrepancy.createDiscrepancyTable

/**
 * Tests for VendorPerformanceReportService — per-vendor match rate,
 * discrepancy rates, processing time, and flagging.
 */
class VendorPerformanceReportServiceTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val tenantId2 = UUID.randomUUID()
    private val vendorId1 = UUID.randomUUID()
    private val vendorId2 = UUID.randomUUID()
    private lateinit var service: VendorPerformanceReportService

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable)
            createInvoiceTables()
            createVendorsTable()
            createMatchRunsTable()
            createMatchResultsTable()
            createDiscrepancyTable()
            exec("DELETE FROM match_results")
            exec("DELETE FROM match_runs")
            exec("DELETE FROM discrepancies")
            exec("DELETE FROM invoice_lines")
            exec("DELETE FROM invoices")
            exec("DELETE FROM vendors")
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "VP Test Tenant"
                it[TenantTable.apiKeyHash] = "hash_vp_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            TenantTable.insert {
                it[TenantTable.id] = tenantId2
                it[TenantTable.name] = "Other Tenant"
                it[TenantTable.apiKeyHash] = "hash_vp_other_${UUID.randomUUID()}"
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
        service = VendorPerformanceReportService()
    }

    private fun insertInvoice(
        vendorId: UUID = vendorId1,
        status: String = "matched",
        matchConfidence: String? = "0.900",
        invoiceDate: String = "2026-04-01",
        totalAmount: Long = 10000L,
    ): UUID {
        val id = UUID.randomUUID()
        transaction {
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "status, invoice_date, subtotal, tax_amount, total_amount, " +
                    "match_confidence, created_at, updated_at) VALUES " +
                    "('$id', '$tenantId', '$vendorId', 'INV-${UUID.randomUUID().toString().take(8)}', " +
                    "'$status', '$invoiceDate', ${totalAmount - 1000}, 1000, $totalAmount, " +
                    "${if (matchConfidence != null) matchConfidence else "NULL"}, now(), now())"
            )
        }
        return id
    }

    private fun insertDiscrepancy(
        invoiceId: UUID,
        type: String = "price_mismatch",
        amountCents: Long = 500L,
    ) {
        transaction {
            exec(
                "INSERT INTO discrepancies (id, tenant_id, invoice_id, type, severity, " +
                    "status, amount_cents, currency, description, created_at, updated_at) VALUES " +
                    "('${UUID.randomUUID()}', '$tenantId', '$invoiceId', '$type', 'medium', " +
                    "'open', $amountCents, 'EUR', 'Test discrepancy', now(), now())"
            )
        }
    }

    private fun insertMatchRun(
        durationMs: Int = 500,
        invoicesProcessed: Int = 1,
        createdAt: String = "2026-04-01",
    ): UUID {
        val id = UUID.randomUUID()
        transaction {
            exec(
                "INSERT INTO match_runs (id, tenant_id, status, trigger_source, " +
                    "invoices_processed, lines_matched, lines_unmatched, discrepancies_found, " +
                    "duration_ms, started_at, created_at) VALUES " +
                    "('$id', '$tenantId', 'completed', 'manual', $invoicesProcessed, 5, 1, 0, " +
                    "$durationMs, '$createdAt 00:00:00+00', '$createdAt 00:00:00+00')"
            )
        }
        return id
    }

    @Nested
    inner class BasicReport {

        @Test
        fun `returns empty report when no vendors have invoices`() = runTest {
            val report = service.generate(tenantId)

            assertNotNull(report)
            assertEquals(0, report.vendors.size)
        }

        @Test
        fun `calculates match rate for vendor`() = runTest {
            // 3 invoices matched at >= 0.80, 1 unmatched
            insertInvoice(vendorId = vendorId1, matchConfidence = "0.900")
            insertInvoice(vendorId = vendorId1, matchConfidence = "0.850")
            insertInvoice(vendorId = vendorId1, matchConfidence = "0.950")
            insertInvoice(vendorId = vendorId1, status = "unmatched", matchConfidence = "0.300")

            val report = service.generate(tenantId)

            val v1 = report.vendors.first { it.vendorId == vendorId1.toString() }
            assertEquals(75.0, v1.matchRatePercent)
        }

        @Test
        fun `calculates discrepancy rate for vendor`() = runTest {
            val inv1 = insertInvoice(vendorId = vendorId1)
            val inv2 = insertInvoice(vendorId = vendorId1)
            insertInvoice(vendorId = vendorId1) // No discrepancy
            insertDiscrepancy(inv1, "price_mismatch")
            insertDiscrepancy(inv2, "quantity_mismatch")

            val report = service.generate(tenantId)

            val v1 = report.vendors.first { it.vendorId == vendorId1.toString() }
            // 2 out of 3 invoices have discrepancies
            assertTrue(v1.discrepancyRatePercent > 0.0)
        }
    }

    @Nested
    inner class Flagging {

        @Test
        fun `flags vendor with match rate below 80 percent`() = runTest {
            insertInvoice(vendorId = vendorId1, matchConfidence = "0.900")
            insertInvoice(vendorId = vendorId1, status = "unmatched", matchConfidence = "0.200")
            insertInvoice(vendorId = vendorId1, status = "unmatched", matchConfidence = "0.100")

            val report = service.generate(tenantId)

            val v1 = report.vendors.first { it.vendorId == vendorId1.toString() }
            assertTrue(v1.lowMatchRate, "Vendor with <80% match rate should be flagged")
        }

        @Test
        fun `does not flag vendor with match rate above 80 percent`() = runTest {
            insertInvoice(vendorId = vendorId1, matchConfidence = "0.900")
            insertInvoice(vendorId = vendorId1, matchConfidence = "0.850")
            insertInvoice(vendorId = vendorId1, matchConfidence = "0.950")
            insertInvoice(vendorId = vendorId1, matchConfidence = "0.800")
            insertInvoice(vendorId = vendorId1, status = "unmatched", matchConfidence = "0.300")

            val report = service.generate(tenantId)

            val v1 = report.vendors.first { it.vendorId == vendorId1.toString() }
            assertTrue(!v1.lowMatchRate, "Vendor with 80% match rate should not be flagged")
        }

        @Test
        fun `flags vendor with frequent price mismatches`() = runTest {
            val inv1 = insertInvoice(vendorId = vendorId1)
            val inv2 = insertInvoice(vendorId = vendorId1)
            val inv3 = insertInvoice(vendorId = vendorId1)
            insertDiscrepancy(inv1, "price_mismatch")
            insertDiscrepancy(inv2, "price_mismatch")
            insertDiscrepancy(inv3, "price_mismatch")

            val report = service.generate(tenantId)

            val v1 = report.vendors.first { it.vendorId == vendorId1.toString() }
            assertTrue(v1.frequentPriceMismatch, "Vendor with 3+ price mismatches should be flagged")
        }
    }

    @Nested
    inner class DateFiltering {

        @Test
        fun `filters invoices by from date`() = runTest {
            insertInvoice(vendorId = vendorId1, invoiceDate = "2026-03-01")
            insertInvoice(vendorId = vendorId1, invoiceDate = "2026-04-01")

            val report = service.generate(
                tenantId,
                from = LocalDate(2026, 3, 15),
            )

            val v1 = report.vendors.first { it.vendorId == vendorId1.toString() }
            assertEquals(1, v1.totalInvoices)
        }

        @Test
        fun `filters invoices by to date`() = runTest {
            insertInvoice(vendorId = vendorId1, invoiceDate = "2026-03-01")
            insertInvoice(vendorId = vendorId1, invoiceDate = "2026-04-01")

            val report = service.generate(
                tenantId,
                to = LocalDate(2026, 3, 31),
            )

            val v1 = report.vendors.first { it.vendorId == vendorId1.toString() }
            assertEquals(1, v1.totalInvoices)
        }
    }

    @Nested
    inner class TenantIsolation {

        @Test
        fun `does not include data from other tenants`() = runTest {
            insertInvoice(vendorId = vendorId1, matchConfidence = "0.900")
            // Other tenant data
            val otherVendor = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO vendors (id, tenant_id, name) VALUES " +
                        "('$otherVendor', '$tenantId2', 'Other Vendor')"
                )
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('${UUID.randomUUID()}', '$tenantId2', '$otherVendor', 'INV-OTHER', " +
                        "'matched', '2026-04-01', 9000, 1000, 10000, 0.900, now(), now())"
                )
            }

            val report = service.generate(tenantId)

            assertEquals(1, report.vendors.size)
            assertEquals(vendorId1.toString(), report.vendors.first().vendorId)
        }
    }

    @Nested
    inner class ProcessingTime {

        @Test
        fun `calculates average processing time from match runs`() = runTest {
            insertMatchRun(durationMs = 400)
            insertMatchRun(durationMs = 600)

            val report = service.generate(tenantId)

            assertEquals(500.0, report.avgProcessingMs)
        }
    }
}
