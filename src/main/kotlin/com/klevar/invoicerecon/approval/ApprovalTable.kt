package com.klevar.invoicerecon.approval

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
 * Exposed table definition for the approval_requests table.
 *
 * Maps to the approval_requests table created by Flyway V008.
 * FK constraints on tenant_id -> tenants(id), invoice_id -> invoices(id),
 * and discrepancy_id -> discrepancies(id) are managed by the migration.
 */
object ApprovalTable : Table("approval_requests") {
    val id: Column<UUID> = uuid("id").autoGenerate()
    val tenantId: Column<UUID> = uuid("tenant_id")
    val invoiceId: Column<UUID> = uuid("invoice_id")
    val discrepancyId: Column<UUID?> = uuid("discrepancy_id").nullable()
    val status: Column<String> = varchar("status", 20).default("pending")
    val approvalType: Column<String> = varchar("approval_type", 20)
    val amountCents: Column<Long> = long("amount_cents")
    val currency: Column<String> = varchar("currency", 3)
    val requestedAt = timestampWithTimeZone("requested_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }
    val decidedAt = timestampWithTimeZone("decided_at").nullable()
    val decidedBy: Column<String?> = varchar("decided_by", 255).nullable()
    val reason: Column<String?> = text("reason").nullable()
    val workflowExecutionId: Column<String?> = varchar("workflow_execution_id", 255).nullable()
    val expiresAt = timestampWithTimeZone("expires_at").nullable()
    val createdAt = timestampWithTimeZone("created_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }
    val updatedAt = timestampWithTimeZone("updated_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }

    override val primaryKey = PrimaryKey(id)
}

/** Valid approval statuses matching the CHECK constraint in V008. */
object ApprovalStatus {
    const val PENDING = "pending"
    const val APPROVED = "approved"
    const val REJECTED = "rejected"
    const val EXPIRED = "expired"

    val ALL = setOf(PENDING, APPROVED, REJECTED, EXPIRED)
}

/** Valid approval types matching the CHECK constraint in V008. */
object ApprovalType {
    const val AUTO_APPROVED = "auto_approved"
    const val STANDARD = "standard"
    const val ESCALATED = "escalated"

    val ALL = setOf(AUTO_APPROVED, STANDARD, ESCALATED)
}

/** Approval request domain data class for API responses. */
@Serializable
data class ApprovalRequest(
    val id: String,
    @SerialName("tenant_id") val tenantId: String,
    @SerialName("invoice_id") val invoiceId: String,
    @SerialName("discrepancy_id") val discrepancyId: String? = null,
    val status: String,
    @SerialName("approval_type") val approvalType: String,
    @SerialName("amount_cents") val amountCents: Long,
    val currency: String,
    @SerialName("requested_at") val requestedAt: String,
    @SerialName("decided_at") val decidedAt: String? = null,
    @SerialName("decided_by") val decidedBy: String? = null,
    val reason: String? = null,
    @SerialName("workflow_execution_id") val workflowExecutionId: String? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

/** Request DTO for creating an approval request (internal use). */
@Serializable
data class CreateApprovalRequest(
    @SerialName("invoice_id") val invoiceId: String,
    @SerialName("approval_type") val approvalType: String,
    @SerialName("amount_cents") val amountCents: Long,
    val currency: String,
    @SerialName("discrepancy_id") val discrepancyId: String? = null,
)

/** Request DTO for approving an approval request. */
@Serializable
data class ApproveAction(
    val reason: String? = null,
    @SerialName("decided_by") val decidedBy: String? = null,
)

/** Request DTO for rejecting an approval request. */
@Serializable
data class RejectAction(
    val reason: String? = null,
    @SerialName("decided_by") val decidedBy: String? = null,
)

/** Maps an Exposed ResultRow to an ApprovalRequest data class. */
internal fun ResultRow.toApprovalRequest(): ApprovalRequest = ApprovalRequest(
    id = this[ApprovalTable.id].toString(),
    tenantId = this[ApprovalTable.tenantId].toString(),
    invoiceId = this[ApprovalTable.invoiceId].toString(),
    discrepancyId = this[ApprovalTable.discrepancyId]?.toString(),
    status = this[ApprovalTable.status],
    approvalType = this[ApprovalTable.approvalType],
    amountCents = this[ApprovalTable.amountCents],
    currency = this[ApprovalTable.currency],
    requestedAt = this[ApprovalTable.requestedAt].toInstant().toString(),
    decidedAt = this[ApprovalTable.decidedAt]?.toInstant()?.toString(),
    decidedBy = this[ApprovalTable.decidedBy],
    reason = this[ApprovalTable.reason],
    workflowExecutionId = this[ApprovalTable.workflowExecutionId],
    expiresAt = this[ApprovalTable.expiresAt]?.toInstant()?.toString(),
    createdAt = this[ApprovalTable.createdAt].toInstant().toString(),
    updatedAt = this[ApprovalTable.updatedAt].toInstant().toString(),
)
