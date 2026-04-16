package com.klevar.invoicerecon.reporting

import java.util.UUID

import kotlinx.datetime.LocalDate

import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import org.slf4j.LoggerFactory

/**
 * Match Summary Report service.
 *
 * Overall match rate, confidence distribution, discrepancy type breakdown,
 * and processing time trends.
 */
class MatchSummaryReportService {

    private val logger = LoggerFactory.getLogger(MatchSummaryReportService::class.java)

    /** Statuses that count as "matched" for the match rate calculation. */
    private val matchedStatuses = setOf("matched", "partial_match", "approved", "paid")

    /** Confidence bucket definitions. */
    private val confidenceBuckets = listOf(
        Triple("0.0-0.5", 0.0, 0.5),
        Triple("0.5-0.7", 0.5, 0.7),
        Triple("0.7-0.9", 0.7, 0.9),
        Triple("0.9-1.0", 0.9, 1.001),
    )

    /**
     * Generates the match summary report.
     *
     * @param tenantId Tenant scope
     * @param from Optional start date filter on invoice_date
     * @param to Optional end date filter on invoice_date
     */
    suspend fun generate(
        tenantId: UUID,
        from: LocalDate? = null,
        to: LocalDate? = null,
    ): MatchSummaryReport = newSuspendedTransaction {
        logger.debug("Generating match summary for tenant={}", tenantId)

        val dateFilter = buildDateFilter(from, to)
        val matchedList = matchedStatuses.joinToString(",") { "'$it'" }

        // Overall match rate
        val matchRateRow = exec(
            """
            SELECT COUNT(*) as total,
                   COUNT(CASE WHEN i.status IN ($matchedList) THEN 1 END) as matched
            FROM invoices i
            WHERE i.tenant_id = '$tenantId'
              $dateFilter
            """.trimIndent()
        ) { rs ->
            if (rs.next()) Pair(rs.getInt("total"), rs.getInt("matched")) else Pair(0, 0)
        } ?: Pair(0, 0)

        val (totalInvoices, matchedInvoices) = matchRateRow
        val matchRate = if (totalInvoices > 0) {
            (matchedInvoices.toDouble() / totalInvoices) * 100.0
        } else 0.0

        // Confidence distribution
        val confidences = exec(
            """
            SELECT i.match_confidence
            FROM invoices i
            WHERE i.tenant_id = '$tenantId'
              AND i.match_confidence IS NOT NULL
              $dateFilter
            """.trimIndent()
        ) { rs ->
            val result = mutableListOf<Double>()
            while (rs.next()) {
                result.add(rs.getDouble("match_confidence"))
            }
            result
        } ?: emptyList()

        val confDist = confidenceBuckets.map { (label, min, max) ->
            val count = confidences.count { c -> c >= min && c < max }
            ConfidenceBucket(
                label = label,
                minConfidence = min,
                maxConfidence = if (max > 1.0) 1.0 else max,
                count = count,
            )
        }

        // Discrepancy type breakdown
        val discBreakdown = exec(
            """
            SELECT d.type, COUNT(*) as cnt
            FROM discrepancies d
            INNER JOIN invoices i ON i.id = d.invoice_id AND i.tenant_id = d.tenant_id
            WHERE d.tenant_id = '$tenantId'
              $dateFilter
            GROUP BY d.type
            ORDER BY cnt DESC
            """.trimIndent()
        ) { rs ->
            val result = mutableListOf<DiscrepancyTypeCount>()
            while (rs.next()) {
                result.add(
                    DiscrepancyTypeCount(
                        type = rs.getString("type"),
                        count = rs.getInt("cnt"),
                    )
                )
            }
            result
        } ?: emptyList()

        // Processing time trends (avg per day)
        val trends = exec(
            """
            SELECT DATE(created_at) as run_date,
                   AVG(duration_ms) as avg_ms,
                   COUNT(*) as run_count
            FROM match_runs
            WHERE tenant_id = '$tenantId'
              AND status = 'completed'
              AND duration_ms IS NOT NULL
            GROUP BY DATE(created_at)
            ORDER BY run_date DESC
            LIMIT 30
            """.trimIndent()
        ) { rs ->
            val result = mutableListOf<ProcessingTimeTrend>()
            while (rs.next()) {
                result.add(
                    ProcessingTimeTrend(
                        date = rs.getString("run_date"),
                        avgDurationMs = rs.getDouble("avg_ms"),
                        runCount = rs.getInt("run_count"),
                    )
                )
            }
            result
        } ?: emptyList()

        MatchSummaryReport(
            overallMatchRatePercent = matchRate,
            totalInvoices = totalInvoices,
            matchedInvoices = matchedInvoices,
            confidenceDistribution = confDist,
            discrepancyBreakdown = discBreakdown,
            processingTimeTrends = trends,
        )
    }

    private fun buildDateFilter(from: LocalDate?, to: LocalDate?): String {
        val parts = mutableListOf<String>()
        if (from != null) parts.add("AND i.invoice_date >= '$from'")
        if (to != null) parts.add("AND i.invoice_date <= '$to'")
        return parts.joinToString(" ")
    }
}
