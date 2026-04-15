package com.klevar.invoicerecon.reporting

import java.util.UUID

import kotlinx.datetime.LocalDate

import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import org.slf4j.LoggerFactory

/**
 * Vendor Performance Report service.
 *
 * Per vendor: match rate (% of invoices matched at >= 0.80 confidence),
 * avg discrepancy rate, avg processing time.
 * Flags vendors with match rate < 80% and frequent price mismatches.
 */
class VendorPerformanceReportService {

    private val logger = LoggerFactory.getLogger(VendorPerformanceReportService::class.java)

    /** Minimum price mismatches to be flagged as frequent. */
    private val priceMismatchThreshold = 3

    /** Match confidence threshold for "matched". */
    private val matchConfidenceThreshold = 0.80

    /**
     * Generates the vendor performance report.
     *
     * @param tenantId Tenant scope
     * @param from Optional start date filter on invoice_date
     * @param to Optional end date filter on invoice_date
     */
    suspend fun generate(
        tenantId: UUID,
        from: LocalDate? = null,
        to: LocalDate? = null,
    ): VendorPerformanceReport = newSuspendedTransaction {
        logger.debug("Generating vendor performance report for tenant={}", tenantId)

        val dateFilter = buildDateFilter(from, to)

        // Per-vendor invoice stats
        val vendorStats = exec(
            """
            SELECT v.id as vendor_id, v.name as vendor_name,
                   COUNT(i.id) as total_invoices,
                   COUNT(CASE WHEN i.match_confidence >= $matchConfidenceThreshold THEN 1 END) as matched_count
            FROM vendors v
            INNER JOIN invoices i ON i.vendor_id = v.id AND i.tenant_id = v.tenant_id
            WHERE v.tenant_id = '$tenantId'
              $dateFilter
            GROUP BY v.id, v.name
            """.trimIndent()
        ) { rs ->
            val result = mutableListOf<VendorStatRow>()
            while (rs.next()) {
                result.add(
                    VendorStatRow(
                        vendorId = rs.getString("vendor_id"),
                        vendorName = rs.getString("vendor_name"),
                        totalInvoices = rs.getInt("total_invoices"),
                        matchedCount = rs.getInt("matched_count"),
                    )
                )
            }
            result
        } ?: emptyList()

        // Per-vendor discrepancy stats
        val discrepancyStats = exec(
            """
            SELECT i.vendor_id,
                   COUNT(DISTINCT d.invoice_id) as invoices_with_discrepancies,
                   COUNT(CASE WHEN d.type = 'price_mismatch' THEN 1 END) as price_mismatch_count
            FROM discrepancies d
            INNER JOIN invoices i ON i.id = d.invoice_id AND i.tenant_id = d.tenant_id
            WHERE d.tenant_id = '$tenantId'
              $dateFilter
            GROUP BY i.vendor_id
            """.trimIndent()
        ) { rs ->
            val result = mutableMapOf<String, Pair<Int, Int>>()
            while (rs.next()) {
                result[rs.getString("vendor_id")] = Pair(
                    rs.getInt("invoices_with_discrepancies"),
                    rs.getInt("price_mismatch_count"),
                )
            }
            result
        } ?: emptyMap()

        // Average processing time from match runs
        val avgProcessingMs = exec(
            """
            SELECT COALESCE(AVG(duration_ms), 0) as avg_ms
            FROM match_runs
            WHERE tenant_id = '$tenantId' AND status = 'completed' AND duration_ms IS NOT NULL
            """.trimIndent()
        ) { rs ->
            if (rs.next()) rs.getDouble("avg_ms") else 0.0
        } ?: 0.0

        val vendors = vendorStats.map { stat ->
            val (discInvoices, priceMismatches) = discrepancyStats[stat.vendorId] ?: Pair(0, 0)
            val matchRate = if (stat.totalInvoices > 0) {
                (stat.matchedCount.toDouble() / stat.totalInvoices) * 100.0
            } else 0.0
            val discRate = if (stat.totalInvoices > 0) {
                (discInvoices.toDouble() / stat.totalInvoices) * 100.0
            } else 0.0

            VendorPerformance(
                vendorId = stat.vendorId,
                vendorName = stat.vendorName,
                totalInvoices = stat.totalInvoices,
                matchRatePercent = matchRate,
                discrepancyRatePercent = discRate,
                priceMismatchCount = priceMismatches,
                lowMatchRate = matchRate < 80.0,
                frequentPriceMismatch = priceMismatches >= priceMismatchThreshold,
            )
        }

        VendorPerformanceReport(
            vendors = vendors,
            avgProcessingMs = avgProcessingMs,
        )
    }

    private fun buildDateFilter(from: LocalDate?, to: LocalDate?): String {
        val parts = mutableListOf<String>()
        if (from != null) parts.add("AND i.invoice_date >= '$from'")
        if (to != null) parts.add("AND i.invoice_date <= '$to'")
        return parts.joinToString(" ")
    }
}

/** Internal data class for vendor stats query results. */
private data class VendorStatRow(
    val vendorId: String,
    val vendorName: String,
    val totalInvoices: Int,
    val matchedCount: Int,
)
