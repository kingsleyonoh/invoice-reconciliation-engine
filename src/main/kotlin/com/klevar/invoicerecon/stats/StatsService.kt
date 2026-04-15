package com.klevar.invoicerecon.stats

import java.util.UUID

import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.reporting.StatsResponse
import com.klevar.invoicerecon.reporting.StatsWindow

/**
 * Operational stats service.
 *
 * Provides quick dashboard metrics: pending invoices, match rate,
 * open discrepancies, avg processing time, overdue count.
 * Includes rolling 7-day and 30-day windows.
 */
class StatsService {

    private val logger = LoggerFactory.getLogger(StatsService::class.java)

    /** Statuses that count as "matched" for match rate calculation. */
    private val matchedStatuses = "'matched', 'partial_match', 'approved', 'paid'"

    /**
     * Generates operational stats for a tenant.
     */
    suspend fun generate(tenantId: UUID): StatsResponse = newSuspendedTransaction {
        logger.debug("Generating stats for tenant={}", tenantId)

        // Pending invoices
        val pendingInvoices = execScalarLong(
            """
            SELECT COUNT(*) FROM invoices
            WHERE tenant_id = '$tenantId' AND status = 'pending'
            """.trimIndent()
        )

        // Overall match rate
        val matchRateRow = exec(
            """
            SELECT COUNT(*) as total,
                   COUNT(CASE WHEN status IN ($matchedStatuses) THEN 1 END) as matched
            FROM invoices
            WHERE tenant_id = '$tenantId'
            """.trimIndent()
        ) { rs ->
            if (rs.next()) Pair(rs.getLong("total"), rs.getLong("matched")) else Pair(0L, 0L)
        } ?: Pair(0L, 0L)

        val matchRatePercent = if (matchRateRow.first > 0) {
            (matchRateRow.second.toDouble() / matchRateRow.first) * 100.0
        } else 0.0

        // Open discrepancies
        val openDiscrepancies = execScalarLong(
            """
            SELECT COUNT(*) FROM discrepancies
            WHERE tenant_id = '$tenantId' AND status IN ('open', 'under_review', 'escalated')
            """.trimIndent()
        )

        // Avg processing time
        val avgProcessingMs = exec(
            """
            SELECT COALESCE(AVG(duration_ms), 0) as avg_ms
            FROM match_runs
            WHERE tenant_id = '$tenantId' AND status = 'completed' AND duration_ms IS NOT NULL
            """.trimIndent()
        ) { rs ->
            if (rs.next()) rs.getDouble("avg_ms") else 0.0
        } ?: 0.0

        // Overdue count
        val overdueCount = execScalarLong(
            """
            SELECT COUNT(*) FROM invoices
            WHERE tenant_id = '$tenantId'
              AND due_date < CURRENT_DATE
              AND status NOT IN ('paid', 'rejected')
            """.trimIndent()
        )

        // 7-day window
        val window7d = generateWindow(tenantId.toString(), 7)

        // 30-day window
        val window30d = generateWindow(tenantId.toString(), 30)

        StatsResponse(
            pendingInvoices = pendingInvoices,
            matchRatePercent = matchRatePercent,
            openDiscrepancies = openDiscrepancies,
            avgProcessingMs = avgProcessingMs,
            overdueCount = overdueCount,
            window7d = window7d,
            window30d = window30d,
        )
    }

    private fun org.jetbrains.exposed.sql.Transaction.generateWindow(
        tenantId: String,
        days: Int,
    ): StatsWindow {
        val windowRow = exec(
            """
            SELECT COUNT(*) as total,
                   COUNT(CASE WHEN status IN ($matchedStatuses) THEN 1 END) as matched
            FROM invoices
            WHERE tenant_id = '$tenantId'
              AND created_at >= NOW() - INTERVAL '$days days'
            """.trimIndent()
        ) { rs ->
            if (rs.next()) Pair(rs.getLong("total"), rs.getLong("matched")) else Pair(0L, 0L)
        } ?: Pair(0L, 0L)

        val windowMatchRate = if (windowRow.first > 0) {
            (windowRow.second.toDouble() / windowRow.first) * 100.0
        } else 0.0

        val windowDiscrepancies = execScalarLong(
            """
            SELECT COUNT(*) FROM discrepancies
            WHERE tenant_id = '$tenantId'
              AND created_at >= NOW() - INTERVAL '$days days'
            """.trimIndent()
        )

        val windowAvgMs = exec(
            """
            SELECT COALESCE(AVG(duration_ms), 0) as avg_ms
            FROM match_runs
            WHERE tenant_id = '$tenantId'
              AND status = 'completed'
              AND duration_ms IS NOT NULL
              AND created_at >= NOW() - INTERVAL '$days days'
            """.trimIndent()
        ) { rs ->
            if (rs.next()) rs.getDouble("avg_ms") else 0.0
        } ?: 0.0

        return StatsWindow(
            invoicesProcessed = windowRow.first,
            matchRatePercent = windowMatchRate,
            discrepanciesFound = windowDiscrepancies,
            avgProcessingMs = windowAvgMs,
        )
    }

    /**
     * Executes a scalar query returning a Long (COUNT, etc.).
     */
    private fun org.jetbrains.exposed.sql.Transaction.execScalarLong(sql: String): Long {
        return exec(sql) { rs ->
            if (rs.next()) rs.getLong(1) else 0L
        } ?: 0L
    }
}
