package com.klevar.invoicerecon.reporting

import java.util.UUID

import kotlinx.datetime.Clock
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn

import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import org.slf4j.LoggerFactory

/**
 * Invoice Aging Report service.
 *
 * Groups open invoices by age buckets (0-30, 31-60, 61-90, 91-120, 120+ days),
 * calculates total outstanding per bucket and per vendor, highlights overdue invoices.
 *
 * Only includes invoices with non-terminal status (excludes paid, rejected).
 */
class AgingReportService {

    private val logger = LoggerFactory.getLogger(AgingReportService::class.java)

    /** Terminal statuses excluded from aging report. */
    private val terminalStatuses = setOf("paid", "rejected")

    /** Bucket definitions: label, min days, max days (null = unbounded). */
    private val bucketDefs = listOf(
        Triple("0-30", 0, 30),
        Triple("31-60", 31, 60),
        Triple("61-90", 61, 90),
        Triple("91-120", 91, 120),
        Triple("120+", 121, null),
    )

    /**
     * Generates the invoice aging report.
     *
     * @param tenantId Tenant scope
     * @param vendorId Optional vendor filter
     * @param asOf Reference date for age calculation (defaults to today)
     */
    suspend fun generate(
        tenantId: UUID,
        vendorId: UUID? = null,
        asOf: LocalDate = Clock.System.todayIn(TimeZone.UTC),
    ): AgingReport = newSuspendedTransaction {
        logger.debug("Generating aging report for tenant={}, vendor={}, asOf={}", tenantId, vendorId, asOf)

        // Build WHERE clause
        val vendorFilter = if (vendorId != null) "AND i.vendor_id = '$vendorId'" else ""
        val terminalList = terminalStatuses.joinToString(",") { "'$it'" }

        // Query all open invoices with vendor info
        val rows = exec(
            """
            SELECT i.id, i.vendor_id, i.total_amount, i.invoice_date, i.due_date, i.status,
                   v.name as vendor_name
            FROM invoices i
            LEFT JOIN vendors v ON v.id = i.vendor_id AND v.tenant_id = i.tenant_id
            WHERE i.tenant_id = '$tenantId'
              AND i.status NOT IN ($terminalList)
              $vendorFilter
            """.trimIndent()
        ) { rs ->
            val result = mutableListOf<InvoiceAgingRow>()
            while (rs.next()) {
                result.add(
                    InvoiceAgingRow(
                        vendorId = rs.getString("vendor_id"),
                        vendorName = rs.getString("vendor_name") ?: "Unknown",
                        totalAmount = rs.getLong("total_amount"),
                        invoiceDate = LocalDate.parse(rs.getString("invoice_date")),
                        dueDate = rs.getString("due_date")?.let { LocalDate.parse(it) },
                    )
                )
            }
            result
        } ?: emptyList()

        // Calculate age in days and assign buckets
        val bucketCounts = bucketDefs.map { (label, min, max) ->
            val matching = rows.filter { row ->
                val ageDays = asOf.toEpochDays() - row.invoiceDate.toEpochDays()
                if (max != null) ageDays in min..max else ageDays >= min
            }
            AgingBucket(
                label = label,
                minDays = min,
                maxDays = max,
                invoiceCount = matching.size,
                totalAmountCents = matching.sumOf { it.totalAmount },
            )
        }

        // Vendor breakdown
        val vendorGroups = rows.groupBy { it.vendorId }
        val vendorBreakdown = vendorGroups.map { (vid, invoices) ->
            VendorAging(
                vendorId = vid,
                vendorName = invoices.first().vendorName,
                invoiceCount = invoices.size,
                totalAmountCents = invoices.sumOf { it.totalAmount },
            )
        }

        // Overdue count: past due_date
        val overdueCount = rows.count { row ->
            row.dueDate != null && row.dueDate < asOf
        }

        AgingReport(
            buckets = bucketCounts,
            vendorBreakdown = vendorBreakdown,
            totalOutstandingCents = rows.sumOf { it.totalAmount },
            overdueCount = overdueCount,
            asOf = asOf.toString(),
        )
    }
}

/** Internal data class for aging query results. */
private data class InvoiceAgingRow(
    val vendorId: String,
    val vendorName: String,
    val totalAmount: Long,
    val invoiceDate: LocalDate,
    val dueDate: LocalDate?,
)
