package com.klevar.invoicerecon.approval

import java.util.UUID

import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.or
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.update

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.config.AppConfig
import com.klevar.invoicerecon.discrepancy.Discrepancy
import com.klevar.invoicerecon.discrepancy.DiscrepancyService
import com.klevar.invoicerecon.discrepancy.DiscrepancySeverity
import com.klevar.invoicerecon.invoice.InvoiceStatus
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.shared.AuditLogger
import com.klevar.invoicerecon.shared.CursorData
import com.klevar.invoicerecon.shared.PageResult
import com.klevar.invoicerecon.shared.Pagination

/**
 * Approval routing and action service.
 *
 * Determines approval type (auto-approve, standard, escalated) based on
 * match confidence, invoice amount, and discrepancy severity.
 * Handles approve/reject actions with invoice status updates.
 */
class ApprovalService(
    private val config: AppConfig,
    private val discrepancyService: DiscrepancyService,
) {

    private val logger = LoggerFactory.getLogger(ApprovalService::class.java)

    /**
     * Routes an invoice for approval based on match confidence and discrepancies.
     *
     * Auto-approve conditions (either triggers auto-approve):
     *   a. total_amount < AUTO_APPROVE_BELOW_CENTS AND no high/critical discrepancies
     *   b. match_confidence >= MATCH_CONFIDENCE_AUTO_APPROVE AND no discrepancies
     *
     * Standard: confidence >= MATCH_CONFIDENCE_REVIEW AND all discrepancies are 'low'
     * Escalated: confidence < MATCH_CONFIDENCE_REVIEW OR any high/critical discrepancy
     */
    suspend fun routeForApproval(
        tenantId: UUID,
        invoiceId: UUID,
        matchConfidence: Double,
        discrepancies: List<Discrepancy>,
    ): ApprovalRequest {
        val invoice = newSuspendedTransaction {
            InvoiceTable.selectAll()
                .where {
                    (InvoiceTable.id eq invoiceId) and (InvoiceTable.tenantId eq tenantId)
                }
                .single()
        }

        val totalAmount = invoice[InvoiceTable.totalAmount]
        val currency = invoice[InvoiceTable.currency]

        val hasHighOrCritical = discrepancies.any {
            it.severity in setOf(DiscrepancySeverity.HIGH, DiscrepancySeverity.CRITICAL)
        }

        val approvalType = determineApprovalType(
            totalAmount, matchConfidence, discrepancies, hasHighOrCritical,
        )

        val isAutoApproved = approvalType == ApprovalType.AUTO_APPROVED

        return newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
            val approvalId = UUID.randomUUID()

            val expiresAt = if (!isAutoApproved) {
                now.plusHours(config.approvalExpiryHours.toLong())
            } else null

            ApprovalTable.insert {
                it[ApprovalTable.id] = approvalId
                it[ApprovalTable.tenantId] = tenantId
                it[ApprovalTable.invoiceId] = invoiceId
                it[ApprovalTable.status] = if (isAutoApproved) {
                    ApprovalStatus.APPROVED
                } else {
                    ApprovalStatus.PENDING
                }
                it[ApprovalTable.approvalType] = approvalType
                it[ApprovalTable.amountCents] = totalAmount
                it[ApprovalTable.currency] = currency
                it[ApprovalTable.requestedAt] = now
                if (isAutoApproved) {
                    it[ApprovalTable.decidedAt] = now
                    it[ApprovalTable.decidedBy] = "system"
                    it[ApprovalTable.reason] = "Auto-approved"
                }
                if (expiresAt != null) {
                    it[ApprovalTable.expiresAt] = expiresAt
                }
                it[ApprovalTable.createdAt] = now
                it[ApprovalTable.updatedAt] = now
            }

            if (isAutoApproved) {
                InvoiceTable.update(
                    where = {
                        (InvoiceTable.id eq invoiceId) and
                            (InvoiceTable.tenantId eq tenantId)
                    }
                ) {
                    it[InvoiceTable.status] = InvoiceStatus.APPROVED
                    it[InvoiceTable.updatedAt] = now
                }
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "approval_request",
                entityId = approvalId,
                action = if (isAutoApproved) "auto_approved" else "created",
                newValues = """{"approval_type":"$approvalType","amount_cents":$totalAmount}""",
            )

            logger.info(
                "Approval {} routed as {} for invoice {} (tenant {})",
                approvalId, approvalType, invoiceId, tenantId,
            )

            ApprovalTable.selectAll()
                .where {
                    (ApprovalTable.id eq approvalId) and
                        (ApprovalTable.tenantId eq tenantId)
                }
                .single()
                .toApprovalRequest()
        }
    }

    /** Returns an approval request by ID, scoped to the given tenant. */
    suspend fun getById(tenantId: UUID, id: UUID): ApprovalRequest? {
        return newSuspendedTransaction {
            ApprovalTable.selectAll()
                .where {
                    (ApprovalTable.id eq id) and (ApprovalTable.tenantId eq tenantId)
                }
                .singleOrNull()
                ?.toApprovalRequest()
        }
    }

    /** Lists approval requests with optional status filter and cursor pagination. */
    suspend fun list(
        tenantId: UUID,
        status: String? = null,
        cursor: String? = null,
        pageSize: Int? = null,
    ): PageResult<ApprovalRequest> {
        val size = Pagination.clampPageSize(pageSize)
        val cursorData: CursorData? = Pagination.decodeCursorOrNull(cursor)

        return newSuspendedTransaction {
            val query = ApprovalTable.selectAll()
                .where { ApprovalTable.tenantId eq tenantId }

            if (status != null) {
                query.andWhere { ApprovalTable.status eq status }
            }

            if (cursorData != null) {
                val cursorInstant = cursorData.createdAt.toJavaInstant()
                    .atOffset(java.time.ZoneOffset.UTC)
                val cursorId = UUID.fromString(cursorData.id)
                query.andWhere {
                    (ApprovalTable.createdAt less cursorInstant) or
                        ((ApprovalTable.createdAt eq cursorInstant) and
                            (ApprovalTable.id less cursorId))
                }
            }

            query.orderBy(ApprovalTable.createdAt, SortOrder.DESC)
                .orderBy(ApprovalTable.id, SortOrder.DESC)
                .limit(size + 1)

            val rows = query.toList()
            val hasMore = rows.size > size
            val items = rows.take(size).map { it.toApprovalRequest() }

            val nextCursor = if (hasMore && items.isNotEmpty()) {
                val last = items.last()
                Pagination.encodeCursor(
                    createdAt = kotlinx.datetime.Instant.parse(last.createdAt),
                    id = last.id,
                )
            } else null

            PageResult(items = items, nextCursor = nextCursor, hasMore = hasMore)
        }
    }

    /**
     * Approves an approval request.
     * Updates invoice status to approved and auto-waives open discrepancies.
     */
    suspend fun approve(
        tenantId: UUID,
        approvalId: UUID,
        reason: String?,
        decidedBy: String?,
    ): ApprovalRequest? {
        val current = getById(tenantId, approvalId) ?: return null

        if (current.status != ApprovalStatus.PENDING) {
            throw IllegalStateException(
                "Approval request ${current.id} is not pending (status: ${current.status})"
            )
        }

        val invoiceId = UUID.fromString(current.invoiceId)
        val actor = decidedBy ?: "unknown"

        return newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)

            ApprovalTable.update(
                where = {
                    (ApprovalTable.id eq approvalId) and
                        (ApprovalTable.tenantId eq tenantId)
                }
            ) {
                it[ApprovalTable.status] = ApprovalStatus.APPROVED
                it[ApprovalTable.decidedAt] = now
                it[ApprovalTable.decidedBy] = actor
                it[ApprovalTable.reason] = reason
                it[ApprovalTable.updatedAt] = now
            }

            InvoiceTable.update(
                where = {
                    (InvoiceTable.id eq invoiceId) and
                        (InvoiceTable.tenantId eq tenantId)
                }
            ) {
                it[InvoiceTable.status] = InvoiceStatus.APPROVED
                it[InvoiceTable.updatedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "approval_request",
                entityId = approvalId,
                action = "approved",
                actor = actor,
                oldValues = """{"status":"pending"}""",
                newValues = """{"status":"approved","reason":"$reason"}""",
            )

            logger.info(
                "Approval {} approved by {} (tenant {})", approvalId, actor, tenantId,
            )

            ApprovalTable.selectAll()
                .where {
                    (ApprovalTable.id eq approvalId) and
                        (ApprovalTable.tenantId eq tenantId)
                }
                .single()
                .toApprovalRequest()
        }.also {
            // Auto-waive open discrepancies outside the main transaction
            discrepancyService.autoWaiveForInvoice(tenantId, invoiceId, actor)
        }
    }

    /**
     * Rejects an approval request and updates invoice status to rejected.
     */
    suspend fun reject(
        tenantId: UUID,
        approvalId: UUID,
        reason: String?,
        decidedBy: String?,
    ): ApprovalRequest? {
        val current = getById(tenantId, approvalId) ?: return null

        if (current.status != ApprovalStatus.PENDING) {
            throw IllegalStateException(
                "Approval request ${current.id} is not pending (status: ${current.status})"
            )
        }

        val invoiceId = UUID.fromString(current.invoiceId)
        val actor = decidedBy ?: "unknown"

        return newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)

            ApprovalTable.update(
                where = {
                    (ApprovalTable.id eq approvalId) and
                        (ApprovalTable.tenantId eq tenantId)
                }
            ) {
                it[ApprovalTable.status] = ApprovalStatus.REJECTED
                it[ApprovalTable.decidedAt] = now
                it[ApprovalTable.decidedBy] = actor
                it[ApprovalTable.reason] = reason
                it[ApprovalTable.updatedAt] = now
            }

            InvoiceTable.update(
                where = {
                    (InvoiceTable.id eq invoiceId) and
                        (InvoiceTable.tenantId eq tenantId)
                }
            ) {
                it[InvoiceTable.status] = InvoiceStatus.REJECTED
                it[InvoiceTable.updatedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "approval_request",
                entityId = approvalId,
                action = "rejected",
                actor = actor,
                oldValues = """{"status":"pending"}""",
                newValues = """{"status":"rejected","reason":"$reason"}""",
            )

            logger.info(
                "Approval {} rejected by {} (tenant {})", approvalId, actor, tenantId,
            )

            ApprovalTable.selectAll()
                .where {
                    (ApprovalTable.id eq approvalId) and
                        (ApprovalTable.tenantId eq tenantId)
                }
                .single()
                .toApprovalRequest()
        }
    }

    private fun determineApprovalType(
        totalAmount: Long,
        matchConfidence: Double,
        discrepancies: List<Discrepancy>,
        hasHighOrCritical: Boolean,
    ): String {
        // Auto-approve path a: low amount AND no high/critical discrepancies
        if (totalAmount < config.autoApproveBelowCents && !hasHighOrCritical) {
            return ApprovalType.AUTO_APPROVED
        }

        // Auto-approve path b: high confidence AND no discrepancies at all
        if (matchConfidence >= config.matchConfidenceAutoApprove && discrepancies.isEmpty()) {
            return ApprovalType.AUTO_APPROVED
        }

        // Escalated: low confidence OR any high/critical discrepancy
        if (matchConfidence < config.matchConfidenceReview || hasHighOrCritical) {
            return ApprovalType.ESCALATED
        }

        // Standard: confidence >= review AND all discrepancies are 'low'
        return ApprovalType.STANDARD
    }
}
