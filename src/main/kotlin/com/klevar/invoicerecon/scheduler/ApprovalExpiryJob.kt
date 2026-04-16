package com.klevar.invoicerecon.scheduler

import java.util.UUID

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.update

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.approval.ApprovalStatus
import com.klevar.invoicerecon.approval.ApprovalTable
import com.klevar.invoicerecon.ecosystem.NotificationClient
import com.klevar.invoicerecon.shared.AuditLogger

/**
 * Scheduled job: finds expired pending approval requests, marks them expired,
 * creates new approval requests with extended deadlines, and sends notifications.
 *
 * Runs every 15 minutes (configured in Application.kt).
 * For each expired approval:
 *   1. Sets status to 'expired'
 *   2. Creates a new approval_request with same invoice_id, type, amount
 *      and an extended deadline (now + expiryHours)
 *   3. Sends "invoice.approval_expired" notification via NotificationClient
 *   4. Audit logs each expiry and re-creation
 *
 * Tenant-scoped: queries are filtered by tenant_id.
 */
class ApprovalExpiryJob(
    private val notificationClient: NotificationClient?,
    private val expiryHours: Int = DEFAULT_EXPIRY_HOURS,
) {

    private val logger = LoggerFactory.getLogger(ApprovalExpiryJob::class.java)

    /**
     * Scans for expired pending approvals and processes each one.
     * Errors on individual approvals do not block others.
     */
    suspend fun execute() {
        logger.info("ApprovalExpiryJob started")

        try {
            val expired = findExpiredApprovals()

            if (expired.isEmpty()) {
                logger.info("ApprovalExpiryJob: no expired approvals found")
                return
            }

            var processed = 0
            var failed = 0

            for (approval in expired) {
                try {
                    processExpiredApproval(approval)
                    processed++
                } catch (e: Exception) {
                    failed++
                    logger.error(
                        "ApprovalExpiryJob failed for approval {}: {}",
                        approval.id, e.message, e,
                    )
                }
            }

            logger.info(
                "ApprovalExpiryJob completed: {} expired, {} processed, {} failed",
                expired.size, processed, failed,
            )
        } catch (e: Exception) {
            logger.error("ApprovalExpiryJob failed: {}", e.message, e)
        }
    }

    private suspend fun processExpiredApproval(approval: ExpiredApproval) {
        val newApprovalId = UUID.randomUUID()

        newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
            val extendedExpiry = now.plusHours(expiryHours.toLong())

            // 1. Mark original as expired
            ApprovalTable.update(
                where = {
                    (ApprovalTable.id eq approval.id) and
                        (ApprovalTable.tenantId eq approval.tenantId)
                }
            ) {
                it[status] = ApprovalStatus.EXPIRED
                it[updatedAt] = now
            }

            // 2. Create new approval with extended deadline
            ApprovalTable.insert {
                it[id] = newApprovalId
                it[tenantId] = approval.tenantId
                it[invoiceId] = approval.invoiceId
                it[discrepancyId] = approval.discrepancyId
                it[status] = ApprovalStatus.PENDING
                it[approvalType] = approval.approvalType
                it[amountCents] = approval.amountCents
                it[currency] = approval.currency
                it[requestedAt] = now
                it[expiresAt] = extendedExpiry
                it[createdAt] = now
                it[updatedAt] = now
            }

            // 3. Audit log: expiry
            AuditLogger.logAction(
                tenantId = approval.tenantId,
                entityType = "approval_request",
                entityId = approval.id,
                action = "expired",
                actor = "system",
                oldValues = """{"status":"pending"}""",
                newValues = """{"status":"expired"}""",
            )

            // 4. Audit log: new approval creation
            AuditLogger.logAction(
                tenantId = approval.tenantId,
                entityType = "approval_request",
                entityId = newApprovalId,
                action = "created",
                actor = "system",
                newValues = """{"approval_type":"${approval.approvalType}","amount_cents":${approval.amountCents},"reason":"re-created after expiry"}""",
            )

            logger.info(
                "Approval {} expired, new approval {} created (tenant {})",
                approval.id, newApprovalId, approval.tenantId,
            )
        }

        // 5. Send notification (outside transaction)
        sendExpiryNotification(approval, newApprovalId)
    }

    private suspend fun sendExpiryNotification(
        approval: ExpiredApproval,
        newApprovalId: UUID,
    ) {
        try {
            val payload = buildJsonObject {
                put("invoice_id", approval.invoiceId.toString())
                put("approval_id", approval.id.toString())
                put("new_approval_id", newApprovalId.toString())
                put("approval_type", approval.approvalType)
                put("amount_cents", approval.amountCents)
                put("currency", approval.currency)
            }

            notificationClient?.sendEvent(
                eventType = EVENT_TYPE,
                tenantId = approval.tenantId,
                payload = payload,
            )
        } catch (e: Exception) {
            logger.error(
                "Failed to send expiry notification for approval {}: {}",
                approval.id, e.message, e,
            )
        }
    }

    private suspend fun findExpiredApprovals(): List<ExpiredApproval> {
        return newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)

            ApprovalTable.selectAll()
                .where {
                    (ApprovalTable.status eq ApprovalStatus.PENDING)
                }
                .toList()
                .filter { row ->
                    val expiresAt = row[ApprovalTable.expiresAt]
                    expiresAt != null && expiresAt.toInstant().isBefore(now.toInstant())
                }
                .map { row ->
                    ExpiredApproval(
                        id = row[ApprovalTable.id],
                        tenantId = row[ApprovalTable.tenantId],
                        invoiceId = row[ApprovalTable.invoiceId],
                        discrepancyId = row[ApprovalTable.discrepancyId],
                        approvalType = row[ApprovalTable.approvalType],
                        amountCents = row[ApprovalTable.amountCents],
                        currency = row[ApprovalTable.currency],
                    )
                }
        }
    }

    /** Internal data class for expired approval query results. */
    private data class ExpiredApproval(
        val id: UUID,
        val tenantId: UUID,
        val invoiceId: UUID,
        val discrepancyId: UUID?,
        val approvalType: String,
        val amountCents: Long,
        val currency: String,
    )

    companion object {
        private const val EVENT_TYPE = "invoice.approval_expired"
        private const val DEFAULT_EXPIRY_HOURS = 168
    }
}
