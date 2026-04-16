package com.klevar.invoicerecon.matching

import java.math.BigDecimal
import java.util.UUID

import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.kotlin.datetime.timestampWithTimeZone

import com.klevar.invoicerecon.shared.jsonbText

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Exposed table definition for the match_runs table.
 *
 * Maps to the match_runs table created by Flyway V006.
 * FK on tenant_id -> tenants(id) managed by migration.
 */
object MatchRunTable : Table("match_runs") {
    val id: Column<UUID> = uuid("id").autoGenerate()
    val tenantId: Column<UUID> = uuid("tenant_id")
    val status: Column<String> = varchar("status", 20).default("running")
    val triggerSource: Column<String> = varchar("trigger_source", 20).default("manual")
    val invoicesProcessed: Column<Int> = integer("invoices_processed").default(0)
    val linesMatched: Column<Int> = integer("lines_matched").default(0)
    val linesUnmatched: Column<Int> = integer("lines_unmatched").default(0)
    val discrepanciesFound: Column<Int> = integer("discrepancies_found").default(0)
    val avgConfidence: Column<BigDecimal?> = decimal("avg_confidence", 4, 3).nullable()
    val durationMs: Column<Int?> = integer("duration_ms").nullable()
    val errorMessage: Column<String?> = text("error_message").nullable()
    val startedAt = timestampWithTimeZone("started_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }
    val completedAt = timestampWithTimeZone("completed_at").nullable()
    val createdAt = timestampWithTimeZone("created_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }

    override val primaryKey = PrimaryKey(id)
}

/**
 * Exposed table definition for the match_results table.
 *
 * Maps to the match_results table created by Flyway V006.
 * FKs managed by migration: tenant_id, match_run_id, invoice_line_id, po_line_id, receipt_line_id.
 */
object MatchResultTable : Table("match_results") {
    val id: Column<UUID> = uuid("id").autoGenerate()
    val tenantId: Column<UUID> = uuid("tenant_id")
    val matchRunId: Column<UUID> = uuid("match_run_id")
    val invoiceLineId: Column<UUID> = uuid("invoice_line_id")
    val poLineId: Column<UUID?> = uuid("po_line_id").nullable()
    val receiptLineId: Column<UUID?> = uuid("receipt_line_id").nullable()
    val matchType: Column<String> = varchar("match_type", 20)
    val confidence: Column<BigDecimal> = decimal("confidence", 4, 3)
    val scoreBreakdown: Column<String> = jsonbText("score_breakdown")
    val quantityDelta: Column<BigDecimal> = decimal("quantity_delta", 12, 4)
        .default(BigDecimal.ZERO)
    val priceDelta: Column<Long> = long("price_delta").default(0L)
    val amountDelta: Column<Long> = long("amount_delta").default(0L)
    val createdAt = timestampWithTimeZone("created_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }
    val updatedAt = timestampWithTimeZone("updated_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }

    override val primaryKey = PrimaryKey(id)
}

/** Valid match run statuses matching the CHECK constraint in V006. */
object RunStatus {
    const val RUNNING = "running"
    const val COMPLETED = "completed"
    const val FAILED = "failed"

    val ALL = setOf(RUNNING, COMPLETED, FAILED)
}

/** Valid trigger sources matching the CHECK constraint in V006. */
object TriggerSource {
    const val MANUAL = "manual"
    const val SCHEDULED = "scheduled"
    const val WEBHOOK = "webhook"
    const val API = "api"

    val ALL = setOf(MANUAL, SCHEDULED, WEBHOOK, API)
}

/** Valid match types matching the CHECK constraint in V006. */
object MatchType {
    const val THREE_WAY = "three_way"
    const val TWO_WAY_NO_RECEIPT = "two_way_no_receipt"
    const val PO_ONLY = "po_only"
    const val UNMATCHED = "unmatched"

    val ALL = setOf(THREE_WAY, TWO_WAY_NO_RECEIPT, PO_ONLY, UNMATCHED)
}

/** Match run domain data class for API responses. */
@Serializable
data class MatchRun(
    val id: String,
    @SerialName("tenant_id") val tenantId: String,
    val status: String,
    @SerialName("trigger_source") val triggerSource: String,
    @SerialName("invoices_processed") val invoicesProcessed: Int,
    @SerialName("lines_matched") val linesMatched: Int,
    @SerialName("lines_unmatched") val linesUnmatched: Int,
    @SerialName("discrepancies_found") val discrepanciesFound: Int,
    @SerialName("avg_confidence") val avgConfidence: String? = null,
    @SerialName("duration_ms") val durationMs: Int? = null,
    @SerialName("error_message") val errorMessage: String? = null,
    @SerialName("started_at") val startedAt: String,
    @SerialName("completed_at") val completedAt: String? = null,
    @SerialName("created_at") val createdAt: String,
)

/** Match result domain data class for API responses. */
@Serializable
data class MatchResult(
    val id: String,
    @SerialName("tenant_id") val tenantId: String,
    @SerialName("match_run_id") val matchRunId: String,
    @SerialName("invoice_line_id") val invoiceLineId: String,
    @SerialName("po_line_id") val poLineId: String? = null,
    @SerialName("receipt_line_id") val receiptLineId: String? = null,
    @SerialName("match_type") val matchType: String,
    val confidence: String,
    @SerialName("score_breakdown") val scoreBreakdown: String,
    @SerialName("quantity_delta") val quantityDelta: String = "0.0000",
    @SerialName("price_delta") val priceDelta: Long = 0L,
    @SerialName("amount_delta") val amountDelta: Long = 0L,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)
