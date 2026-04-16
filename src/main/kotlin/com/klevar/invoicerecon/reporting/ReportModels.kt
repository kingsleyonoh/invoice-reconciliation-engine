package com.klevar.invoicerecon.reporting

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// ──────────────────────────── Aging Report ────────────────────────────

/** Invoice aging report response. */
@Serializable
data class AgingReport(
    val buckets: List<AgingBucket>,
    @SerialName("vendor_breakdown") val vendorBreakdown: List<VendorAging>,
    @SerialName("total_outstanding_cents") val totalOutstandingCents: Long,
    @SerialName("overdue_count") val overdueCount: Int,
    @SerialName("as_of") val asOf: String,
)

/** A single aging bucket (e.g., 0-30 days). */
@Serializable
data class AgingBucket(
    val label: String,
    @SerialName("min_days") val minDays: Int,
    @SerialName("max_days") val maxDays: Int?,
    @SerialName("invoice_count") val invoiceCount: Int,
    @SerialName("total_amount_cents") val totalAmountCents: Long,
)

/** Per-vendor breakdown within the aging report. */
@Serializable
data class VendorAging(
    @SerialName("vendor_id") val vendorId: String,
    @SerialName("vendor_name") val vendorName: String,
    @SerialName("invoice_count") val invoiceCount: Int,
    @SerialName("total_amount_cents") val totalAmountCents: Long,
)

// ──────────────────────── Vendor Performance ────────────────────────

/** Vendor performance report response. */
@Serializable
data class VendorPerformanceReport(
    val vendors: List<VendorPerformance>,
    @SerialName("avg_processing_ms") val avgProcessingMs: Double,
)

/** Per-vendor performance summary. */
@Serializable
data class VendorPerformance(
    @SerialName("vendor_id") val vendorId: String,
    @SerialName("vendor_name") val vendorName: String,
    @SerialName("total_invoices") val totalInvoices: Int,
    @SerialName("match_rate_percent") val matchRatePercent: Double,
    @SerialName("discrepancy_rate_percent") val discrepancyRatePercent: Double,
    @SerialName("price_mismatch_count") val priceMismatchCount: Int,
    @SerialName("low_match_rate") val lowMatchRate: Boolean,
    @SerialName("frequent_price_mismatch") val frequentPriceMismatch: Boolean,
)

// ──────────────────────── Match Summary ──────────────────────────

/** Match summary report response. */
@Serializable
data class MatchSummaryReport(
    @SerialName("overall_match_rate_percent") val overallMatchRatePercent: Double,
    @SerialName("total_invoices") val totalInvoices: Int,
    @SerialName("matched_invoices") val matchedInvoices: Int,
    @SerialName("confidence_distribution") val confidenceDistribution: List<ConfidenceBucket>,
    @SerialName("discrepancy_breakdown") val discrepancyBreakdown: List<DiscrepancyTypeCount>,
    @SerialName("processing_time_trends") val processingTimeTrends: List<ProcessingTimeTrend>,
)

/** Confidence distribution bucket. */
@Serializable
data class ConfidenceBucket(
    val label: String,
    @SerialName("min_confidence") val minConfidence: Double,
    @SerialName("max_confidence") val maxConfidence: Double,
    val count: Int,
)

/** Discrepancy count per type. */
@Serializable
data class DiscrepancyTypeCount(
    val type: String,
    val count: Int,
)

/** Processing time trend data point. */
@Serializable
data class ProcessingTimeTrend(
    val date: String,
    @SerialName("avg_duration_ms") val avgDurationMs: Double,
    @SerialName("run_count") val runCount: Int,
)

// ──────────────────────────── Stats ────────────────────────────

/** Operational stats response. */
@Serializable
data class StatsResponse(
    @SerialName("pending_invoices") val pendingInvoices: Long,
    @SerialName("match_rate_percent") val matchRatePercent: Double,
    @SerialName("open_discrepancies") val openDiscrepancies: Long,
    @SerialName("avg_processing_ms") val avgProcessingMs: Double,
    @SerialName("overdue_count") val overdueCount: Long,
    @SerialName("window_7d") val window7d: StatsWindow,
    @SerialName("window_30d") val window30d: StatsWindow,
)

/** Rolling stats window (7-day or 30-day). */
@Serializable
data class StatsWindow(
    @SerialName("invoices_processed") val invoicesProcessed: Long,
    @SerialName("match_rate_percent") val matchRatePercent: Double,
    @SerialName("discrepancies_found") val discrepanciesFound: Long,
    @SerialName("avg_processing_ms") val avgProcessingMs: Double,
)
