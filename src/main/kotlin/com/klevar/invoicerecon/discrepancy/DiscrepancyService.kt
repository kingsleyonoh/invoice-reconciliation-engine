package com.klevar.invoicerecon.discrepancy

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
import kotlinx.serialization.json.Json

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.ecosystem.NatsPublisher
import com.klevar.invoicerecon.ecosystem.NotificationClient
import com.klevar.invoicerecon.shared.AuditLogger
import com.klevar.invoicerecon.shared.CursorData
import com.klevar.invoicerecon.shared.PageResult
import com.klevar.invoicerecon.shared.Pagination

/**
 * Discrepancy management: CRUD, status transitions, resolution, waiving, escalation.
 *
 * All queries are scoped by tenant_id. Uses newSuspendedTransaction for
 * coroutine-compatible DB access.
 */
class DiscrepancyService(
    private val notificationClient: NotificationClient? = null,
    private val natsPublisher: NatsPublisher? = null,
) {

    private val logger = LoggerFactory.getLogger(DiscrepancyService::class.java)

    /**
     * Creates a new discrepancy for the given tenant.
     */
    suspend fun create(tenantId: UUID, request: CreateDiscrepancyRequest): Discrepancy {
        require(request.type in DiscrepancyType.ALL) {
            "Invalid discrepancy type: ${request.type}"
        }
        require(request.severity in DiscrepancySeverity.ALL) {
            "Invalid discrepancy severity: ${request.severity}"
        }
        require(request.description.isNotBlank()) { "Description must not be blank" }
        require(request.amountCents >= 0) { "Amount must not be negative" }
        require(request.currency.length == 3) { "Currency must be a 3-letter code" }

        return newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
            val discrepancyId = UUID.randomUUID()

            DiscrepancyTable.insert {
                it[DiscrepancyTable.id] = discrepancyId
                it[DiscrepancyTable.tenantId] = tenantId
                it[DiscrepancyTable.matchResultId] =
                    request.matchResultId?.let { id -> UUID.fromString(id) }
                it[DiscrepancyTable.invoiceId] = UUID.fromString(request.invoiceId)
                it[DiscrepancyTable.type] = request.type
                it[DiscrepancyTable.severity] = request.severity
                it[DiscrepancyTable.status] = DiscrepancyStatus.OPEN
                it[DiscrepancyTable.amountCents] = request.amountCents
                it[DiscrepancyTable.currency] = request.currency
                it[DiscrepancyTable.description] = request.description.trim()
                it[DiscrepancyTable.createdAt] = now
                it[DiscrepancyTable.updatedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "discrepancy",
                entityId = discrepancyId,
                action = "created",
                newValues = Json.encodeToString(
                    CreateDiscrepancyRequest.serializer(), request,
                ),
            )

            logger.debug("Created discrepancy {} for tenant {}", discrepancyId, tenantId)

            DiscrepancyTable.selectAll()
                .where {
                    (DiscrepancyTable.id eq discrepancyId) and
                        (DiscrepancyTable.tenantId eq tenantId)
                }
                .single()
                .toDiscrepancy()
        }
    }

    /**
     * Returns a discrepancy by ID, scoped to the given tenant.
     */
    suspend fun getById(tenantId: UUID, id: UUID): Discrepancy? {
        return newSuspendedTransaction {
            DiscrepancyTable.selectAll()
                .where {
                    (DiscrepancyTable.id eq id) and (DiscrepancyTable.tenantId eq tenantId)
                }
                .singleOrNull()
                ?.toDiscrepancy()
        }
    }

    /**
     * Lists discrepancies for a tenant with optional filters and cursor-based pagination.
     */
    suspend fun list(
        tenantId: UUID,
        status: String? = null,
        severity: String? = null,
        type: String? = null,
        invoiceId: UUID? = null,
        cursor: String? = null,
        pageSize: Int? = null,
    ): PageResult<Discrepancy> {
        val size = Pagination.clampPageSize(pageSize)
        val cursorData: CursorData? = Pagination.decodeCursorOrNull(cursor)

        return newSuspendedTransaction {
            val query = DiscrepancyTable.selectAll()
                .where { DiscrepancyTable.tenantId eq tenantId }

            if (status != null) {
                query.andWhere { DiscrepancyTable.status eq status }
            }
            if (severity != null) {
                query.andWhere { DiscrepancyTable.severity eq severity }
            }
            if (type != null) {
                query.andWhere { DiscrepancyTable.type eq type }
            }
            if (invoiceId != null) {
                query.andWhere { DiscrepancyTable.invoiceId eq invoiceId }
            }

            if (cursorData != null) {
                val cursorInstant = cursorData.createdAt.toJavaInstant()
                    .atOffset(java.time.ZoneOffset.UTC)
                val cursorId = UUID.fromString(cursorData.id)
                query.andWhere {
                    (DiscrepancyTable.createdAt less cursorInstant) or
                        ((DiscrepancyTable.createdAt eq cursorInstant) and
                            (DiscrepancyTable.id less cursorId))
                }
            }

            query.orderBy(DiscrepancyTable.createdAt, SortOrder.DESC)
                .orderBy(DiscrepancyTable.id, SortOrder.DESC)
                .limit(size + 1)

            val rows = query.toList()
            val hasMore = rows.size > size
            val items = rows.take(size).map { it.toDiscrepancy() }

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
     * Updates the status of a discrepancy with optional resolution notes.
     * Enforces valid status transitions.
     *
     * @return Updated discrepancy, or null if not found
     * @throws IllegalStateException if the transition is invalid
     */
    suspend fun updateStatus(
        tenantId: UUID,
        id: UUID,
        newStatus: String,
        notes: String? = null,
        resolvedBy: String? = null,
    ): Discrepancy? {
        // Fetch current status first to validate transition outside the write transaction
        val currentStatus = newSuspendedTransaction {
            DiscrepancyTable.selectAll()
                .where {
                    (DiscrepancyTable.id eq id) and (DiscrepancyTable.tenantId eq tenantId)
                }
                .singleOrNull()
                ?.get(DiscrepancyTable.status)
        } ?: return null

        if (!DiscrepancyStatus.isValidTransition(currentStatus, newStatus)) {
            throw IllegalStateException(
                "Invalid transition: $currentStatus -> $newStatus"
            )
        }

        return newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
            val isTerminal = newStatus in setOf(
                DiscrepancyStatus.RESOLVED, DiscrepancyStatus.WAIVED,
            )

            DiscrepancyTable.update(
                where = {
                    (DiscrepancyTable.id eq id) and (DiscrepancyTable.tenantId eq tenantId)
                }
            ) {
                it[DiscrepancyTable.status] = newStatus
                it[DiscrepancyTable.updatedAt] = now
                if (notes != null) it[DiscrepancyTable.resolutionNotes] = notes
                if (resolvedBy != null) it[DiscrepancyTable.resolvedBy] = resolvedBy
                if (isTerminal) it[DiscrepancyTable.resolvedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "discrepancy",
                entityId = id,
                action = "status_changed",
                oldValues = """{"status":"$currentStatus"}""",
                newValues = """{"status":"$newStatus"}""",
                actor = resolvedBy,
            )

            logger.debug(
                "Discrepancy {} status: {} -> {} (tenant {})",
                id, currentStatus, newStatus, tenantId,
            )

            DiscrepancyTable.selectAll()
                .where {
                    (DiscrepancyTable.id eq id) and (DiscrepancyTable.tenantId eq tenantId)
                }
                .single()
                .toDiscrepancy()
        }
    }

    /**
     * Resolves a discrepancy with corrective action notes.
     */
    suspend fun resolve(
        tenantId: UUID,
        id: UUID,
        notes: String,
        resolvedBy: String,
    ): Discrepancy? {
        return updateStatus(
            tenantId, id, DiscrepancyStatus.RESOLVED,
            notes = notes, resolvedBy = resolvedBy,
        )
    }

    /**
     * Waives a discrepancy with justification.
     */
    suspend fun waive(
        tenantId: UUID,
        id: UUID,
        justification: String,
        waivedBy: String,
    ): Discrepancy? {
        return updateStatus(
            tenantId, id, DiscrepancyStatus.WAIVED,
            notes = justification, resolvedBy = waivedBy,
        )
    }

    /**
     * Auto-waives all open discrepancies for an invoice (used on invoice approval).
     *
     * @return Number of discrepancies waived
     */
    suspend fun autoWaiveForInvoice(
        tenantId: UUID,
        invoiceId: UUID,
        approverId: String,
    ): Int {
        return newSuspendedTransaction {
            val openDiscs = DiscrepancyTable.selectAll()
                .where {
                    (DiscrepancyTable.tenantId eq tenantId) and
                        (DiscrepancyTable.invoiceId eq invoiceId) and
                        (DiscrepancyTable.status eq DiscrepancyStatus.OPEN)
                }
                .toList()

            var count = 0
            for (row in openDiscs) {
                val discId = row[DiscrepancyTable.id]
                val now = Clock.System.now().toJavaInstant()
                    .atOffset(java.time.ZoneOffset.UTC)

                DiscrepancyTable.update(
                    where = {
                        (DiscrepancyTable.id eq discId) and
                            (DiscrepancyTable.tenantId eq tenantId)
                    }
                ) {
                    it[DiscrepancyTable.status] = DiscrepancyStatus.WAIVED
                    it[DiscrepancyTable.resolutionNotes] = "Auto-waived on invoice approval"
                    it[DiscrepancyTable.resolvedBy] = approverId
                    it[DiscrepancyTable.resolvedAt] = now
                    it[DiscrepancyTable.updatedAt] = now
                }

                AuditLogger.logAction(
                    tenantId = tenantId,
                    entityType = "discrepancy",
                    entityId = discId,
                    action = "auto_waived",
                    actor = approverId,
                    newValues = """{"status":"waived","reason":"invoice_approval"}""",
                )
                count++
            }

            logger.debug(
                "Auto-waived {} discrepancies for invoice {} (tenant {})",
                count, invoiceId, tenantId,
            )
            count
        }
    }

    /**
     * Escalates a discrepancy if its severity is high or critical.
     * Only escalates discrepancies in open or under_review status.
     *
     * @return true if escalated, false if not needed or not eligible
     */
    suspend fun escalateIfNeeded(tenantId: UUID, discrepancyId: UUID): Boolean {
        val escalated = newSuspendedTransaction {
            val disc = DiscrepancyTable.selectAll()
                .where {
                    (DiscrepancyTable.id eq discrepancyId) and
                        (DiscrepancyTable.tenantId eq tenantId)
                }
                .singleOrNull() ?: return@newSuspendedTransaction false

            val severity = disc[DiscrepancyTable.severity]
            val currentStatus = disc[DiscrepancyTable.status]

            if (severity !in setOf(DiscrepancySeverity.HIGH, DiscrepancySeverity.CRITICAL)) {
                return@newSuspendedTransaction false
            }

            if (!DiscrepancyStatus.isValidTransition(currentStatus, DiscrepancyStatus.ESCALATED)) {
                return@newSuspendedTransaction false
            }

            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
            DiscrepancyTable.update(
                where = {
                    (DiscrepancyTable.id eq discrepancyId) and
                        (DiscrepancyTable.tenantId eq tenantId)
                }
            ) {
                it[DiscrepancyTable.status] = DiscrepancyStatus.ESCALATED
                it[DiscrepancyTable.updatedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "discrepancy",
                entityId = discrepancyId,
                action = "escalated",
                newValues = """{"status":"escalated","severity":"$severity"}""",
            )

            logger.info(
                "Escalated discrepancy {} (severity={}) for tenant {}",
                discrepancyId, severity, tenantId,
            )
            true
        }

        if (escalated) {
            publishEscalationEvents(tenantId, discrepancyId)
        }

        return escalated
    }

    /**
     * Publishes escalation events to Notification Hub and NATS.
     * Called after a discrepancy is escalated (high/critical severity).
     */
    private suspend fun publishEscalationEvents(tenantId: UUID, discrepancyId: UUID) {
        val disc = getById(tenantId, discrepancyId) ?: return

        val payload = buildJsonObject {
            put("tenant_id", tenantId.toString())
            put("discrepancy_id", disc.id)
            put("invoice_id", disc.invoiceId)
            put("type", disc.type)
            put("severity", disc.severity)
            put("amount_cents", disc.amountCents)
            put("currency", disc.currency)
            put("description", disc.description)
        }

        // Notification Hub
        notificationClient?.sendEvent(
            eventType = "invoice.discrepancy.detected",
            tenantId = tenantId,
            payload = payload,
        )

        // NATS JetStream
        natsPublisher?.publish(
            subject = "invoice.discrepancy.detected",
            payload = payload.toString(),
        )
    }
}
