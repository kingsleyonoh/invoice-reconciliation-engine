package com.klevar.invoicerecon.discrepancy

import java.util.UUID

import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.kotlin.datetime.timestampWithTimeZone

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Exposed table definition for the discrepancies table.
 *
 * Maps to the discrepancies table created by Flyway V007.
 * FK constraints on tenant_id -> tenants(id), invoice_id -> invoices(id),
 * and match_result_id -> match_results(id) are managed by the migration.
 */
object DiscrepancyTable : Table("discrepancies") {
    val id: Column<UUID> = uuid("id").autoGenerate()
    val tenantId: Column<UUID> = uuid("tenant_id")
    val matchResultId: Column<UUID?> = uuid("match_result_id").nullable()
    val invoiceId: Column<UUID> = uuid("invoice_id")
    val type: Column<String> = varchar("type", 30)
    val severity: Column<String> = varchar("severity", 10)
    val status: Column<String> = varchar("status", 20).default("open")
    val amountCents: Column<Long> = long("amount_cents")
    val currency: Column<String> = varchar("currency", 3)
    val description: Column<String> = text("description")
    val resolutionNotes: Column<String?> = text("resolution_notes").nullable()
    val resolvedBy: Column<String?> = varchar("resolved_by", 255).nullable()
    val resolvedAt = timestampWithTimeZone("resolved_at").nullable()
    val createdAt = timestampWithTimeZone("created_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }
    val updatedAt = timestampWithTimeZone("updated_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }

    override val primaryKey = PrimaryKey(id)
}

/** Valid discrepancy types matching the CHECK constraint in V007. */
object DiscrepancyType {
    const val QUANTITY_MISMATCH = "quantity_mismatch"
    const val PRICE_MISMATCH = "price_mismatch"
    const val AMOUNT_MISMATCH = "amount_mismatch"
    const val NO_RECEIPT = "no_receipt"
    const val NO_PO = "no_po"
    const val DUPLICATE_INVOICE = "duplicate_invoice"
    const val OVERCHARGE = "overcharge"
    const val TAX_MISMATCH = "tax_mismatch"

    val ALL = setOf(
        QUANTITY_MISMATCH, PRICE_MISMATCH, AMOUNT_MISMATCH,
        NO_RECEIPT, NO_PO, DUPLICATE_INVOICE, OVERCHARGE, TAX_MISMATCH,
    )
}

/** Valid discrepancy severity levels matching the CHECK constraint in V007. */
object DiscrepancySeverity {
    const val LOW = "low"
    const val MEDIUM = "medium"
    const val HIGH = "high"
    const val CRITICAL = "critical"

    val ALL = setOf(LOW, MEDIUM, HIGH, CRITICAL)
}

/** Valid discrepancy statuses matching the CHECK constraint in V007. */
object DiscrepancyStatus {
    const val OPEN = "open"
    const val UNDER_REVIEW = "under_review"
    const val ESCALATED = "escalated"
    const val RESOLVED = "resolved"
    const val WAIVED = "waived"

    val ALL = setOf(OPEN, UNDER_REVIEW, ESCALATED, RESOLVED, WAIVED)

    /** Valid status transitions: source -> set of allowed targets. */
    val VALID_TRANSITIONS: Map<String, Set<String>> = mapOf(
        OPEN to setOf(UNDER_REVIEW, ESCALATED, RESOLVED, WAIVED),
        UNDER_REVIEW to setOf(ESCALATED, RESOLVED, WAIVED),
        ESCALATED to setOf(RESOLVED, WAIVED),
        RESOLVED to emptySet(),
        WAIVED to emptySet(),
    )

    fun isValidTransition(current: String, target: String): Boolean {
        return VALID_TRANSITIONS[current]?.contains(target) == true
    }
}

/** Discrepancy domain data class for API responses. */
@Serializable
data class Discrepancy(
    val id: String,
    @SerialName("tenant_id") val tenantId: String,
    @SerialName("match_result_id") val matchResultId: String? = null,
    @SerialName("invoice_id") val invoiceId: String,
    val type: String,
    val severity: String,
    val status: String,
    @SerialName("amount_cents") val amountCents: Long,
    val currency: String,
    val description: String,
    @SerialName("resolution_notes") val resolutionNotes: String? = null,
    @SerialName("resolved_by") val resolvedBy: String? = null,
    @SerialName("resolved_at") val resolvedAt: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

/** Request DTO for creating a discrepancy. */
@Serializable
data class CreateDiscrepancyRequest(
    @SerialName("invoice_id") val invoiceId: String,
    val type: String,
    val severity: String,
    @SerialName("amount_cents") val amountCents: Long,
    val currency: String,
    val description: String,
    @SerialName("match_result_id") val matchResultId: String? = null,
)

/** Request DTO for updating a discrepancy (PATCH). */
@Serializable
data class UpdateDiscrepancyRequest(
    val status: String,
    @SerialName("resolution_notes") val resolutionNotes: String? = null,
    @SerialName("resolved_by") val resolvedBy: String? = null,
)

/** Maps an Exposed ResultRow to a Discrepancy data class. */
internal fun ResultRow.toDiscrepancy(): Discrepancy = Discrepancy(
    id = this[DiscrepancyTable.id].toString(),
    tenantId = this[DiscrepancyTable.tenantId].toString(),
    matchResultId = this[DiscrepancyTable.matchResultId]?.toString(),
    invoiceId = this[DiscrepancyTable.invoiceId].toString(),
    type = this[DiscrepancyTable.type],
    severity = this[DiscrepancyTable.severity],
    status = this[DiscrepancyTable.status],
    amountCents = this[DiscrepancyTable.amountCents],
    currency = this[DiscrepancyTable.currency],
    description = this[DiscrepancyTable.description],
    resolutionNotes = this[DiscrepancyTable.resolutionNotes],
    resolvedBy = this[DiscrepancyTable.resolvedBy],
    resolvedAt = this[DiscrepancyTable.resolvedAt]?.toInstant()?.toString(),
    createdAt = this[DiscrepancyTable.createdAt].toInstant().toString(),
    updatedAt = this[DiscrepancyTable.updatedAt].toInstant().toString(),
)
