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
 * Tests for MatchSummaryReportService — overall match rate, confidence
 * distribution, discrepancy type breakdown, processing time trends.
 */
class MatchSummaryReportServiceTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val tenantId2 = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private lateinit var service: MatchSummaryReportService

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
                it[TenantTable.name] = "MS Test Tenant"
                it[TenantTable.apiKeyHash] = "hash_ms_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            TenantTable.insert {
                it[TenantTable.id] = tenantId2
                it[TenantTable.name] = "Other Tenant"
                it[TenantTable.apiKeyHash] = "hash_ms_other_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            exec(
                "INSERT INTO vendors (id, tenant_id, name) VALUES " +
                    "('$vendorId', '$tenantId', 'Test Vendor')"
            )
        }
        service = MatchSummaryReportService()
    }

    private fun insertInvoice(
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
    ) {
        transaction {
            exec(
                "INSERT INTO discrepancies (id, tenant_id, invoice_id, type, severity, " +
                    "status, amount_cents, currency, description, created_at, updated_at) VALUES " +
                    "('${UUID.randomUUID()}', '$tenantId', '$invoiceId', '$type', 'medium', " +
                    "'open', 500, 'EUR', 'Test discrepancy', now(), now())"
            )
        }
    }

    private fun insertMatchRun(
        durationMs: Int = 500,
        createdAt: String = "2026-04-01 10:00:00+00",
    ): UUID {
        val id = UUID.randomUUID()
        transaction {
            exec(
                "INSERT INTO match_runs (id, tenant_id, status, trigger_source, " +
                    "invoices_processed, lines_matched, lines_unmatched, discrepancies_found, " +
                    "duration_ms, started_at, created_at) VALUES " +
                    "('$id', '$tenantId', 'completed', 'manual', 1, 5, 0, 0, " +
                    "$durationMs, '$createdAt', '$createdAt')"
            )
        }
        return id
    }

    @Nested
    inner class OverallMatchRate {

        @Test
        fun `returns empty report when no invoices exist`() = runTest {
            val report = service.generate(tenantId)

            assertNotNull(report)
            assertEquals(0.0, report.overallMatchRatePercent)
            assertEquals(0, report.totalInvoices)
            assertEquals(0, report.matchedInvoices)
        }

        @Test
        fun `calculates overall match rate`() = runTest {
            insertInvoice(status = "matched")
            insertInvoice(status = "matched")
            insertInvoice(status = "approved")
            insertInvoice(status = "unmatched")

            val report = service.generate(tenantId)

            // 3 matched (matched + approved) out of 4
            assertEquals(75.0, report.overallMatchRatePercent)
            assertEquals(4, report.totalInvoices)
            assertEquals(3, report.matchedInvoices)
        }

        @Test
        fun `counts partial_match as matched`() = runTest {
            insertInvoice(status = "matched")
            insertInvoice(status = "partial_match")

            val report = service.generate(tenantId)

            assertEquals(100.0, report.overallMatchRatePercent)
        }
    }

    @Nested
    inner class ConfidenceDistribution {

        @Test
        fun `distributes invoices into confidence buckets`() = runTest {
            insertInvoice(matchConfidence = "0.950") // 0.9-1.0
            insertInvoice(matchConfidence = "0.850") // 0.7-0.9
            insertInvoice(matchConfidence = "0.750") // 0.7-0.9
            insertInvoice(matchConfidence = "0.600") // 0.5-0.7
            insertInvoice(matchConfidence = "0.300") // 0.0-0.5

            val report = service.generate(tenantId)

            assertEquals(4, report.confidenceDistribution.size)
            val high = report.confidenceDistribution.first { it.label == "0.9-1.0" }
            assertEquals(1, high.count)
            val goodRange = report.confidenceDistribution.first { it.label == "0.7-0.9" }
            assertEquals(2, goodRange.count)
            val medRange = report.confidenceDistribution.first { it.label == "0.5-0.7" }
            assertEquals(1, medRange.count)
            val lowRange = report.confidenceDistribution.first { it.label == "0.0-0.5" }
            assertEquals(1, lowRange.count)
        }

        @Test
        fun `excludes invoices without match_confidence`() = runTest {
            insertInvoice(matchConfidence = "0.900")
            insertInvoice(matchConfidence = null, status = "pending")

            val report = service.generate(tenantId)

            val totalInBuckets = report.confidenceDistribution.sumOf { it.count }
            assertEquals(1, totalInBuckets)
        }
    }

    @Nested
    inner class DiscrepancyTypeBreakdown {

        @Test
        fun `counts discrepancies by type`() = runTest {
            val inv1 = insertInvoice()
            val inv2 = insertInvoice()
            val inv3 = insertInvoice()
            insertDiscrepancy(inv1, "price_mismatch")
            insertDiscrepancy(inv2, "price_mismatch")
            insertDiscrepancy(inv3, "quantity_mismatch")

            val report = service.generate(tenantId)

            val priceCount = report.discrepancyBreakdown.first { it.type == "price_mismatch" }
            assertEquals(2, priceCount.count)
            val qtyCount = report.discrepancyBreakdown.first { it.type == "quantity_mismatch" }
            assertEquals(1, qtyCount.count)
        }

        @Test
        fun `returns empty breakdown when no discrepancies`() = runTest {
            insertInvoice()

            val report = service.generate(tenantId)

            assertTrue(report.discrepancyBreakdown.isEmpty())
        }
    }

    @Nested
    inner class ProcessingTimeTrends {

        @Test
        fun `calculates avg processing time per day`() = runTest {
            insertMatchRun(durationMs = 400, createdAt = "2026-04-01 10:00:00+00")
            insertMatchRun(durationMs = 600, createdAt = "2026-04-01 14:00:00+00")
            insertMatchRun(durationMs = 1000, createdAt = "2026-04-02 10:00:00+00")

            val report = service.generate(tenantId)

            assertTrue(report.processingTimeTrends.isNotEmpty())
        }
    }

    @Nested
    inner class DateFiltering {

        @Test
        fun `filters by from date`() = runTest {
            insertInvoice(invoiceDate = "2026-03-01", matchConfidence = "0.900")
            insertInvoice(invoiceDate = "2026-04-01", matchConfidence = "0.800")

            val report = service.generate(
                tenantId,
                from = LocalDate(2026, 3, 15),
            )

            assertEquals(1, report.totalInvoices)
        }

        @Test
        fun `filters by to date`() = runTest {
            insertInvoice(invoiceDate = "2026-03-01", matchConfidence = "0.900")
            insertInvoice(invoiceDate = "2026-04-01", matchConfidence = "0.800")

            val report = service.generate(
                tenantId,
                to = LocalDate(2026, 3, 31),
            )

            assertEquals(1, report.totalInvoices)
        }
    }

    @Nested
    inner class TenantIsolation {

        @Test
        fun `does not include data from other tenants`() = runTest {
            insertInvoice()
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

            assertEquals(1, report.totalInvoices)
        }
    }
}
