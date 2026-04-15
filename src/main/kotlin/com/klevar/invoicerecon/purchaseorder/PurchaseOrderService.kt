package com.klevar.invoicerecon.purchaseorder

import java.math.BigDecimal
import java.util.UUID

import kotlinx.datetime.Clock
import kotlinx.datetime.LocalDate
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.json.Json

import org.jetbrains.exposed.sql.ResultRow
import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.or
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.update

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.shared.AuditLogger
import com.klevar.invoicerecon.shared.CursorData
import com.klevar.invoicerecon.shared.PageResult
import com.klevar.invoicerecon.shared.Pagination
import com.klevar.invoicerecon.vendor.VendorTable

/** PO CRUD with line management, cursor-based pagination, and tenant isolation. */
class PurchaseOrderService {

    private val logger = LoggerFactory.getLogger(PurchaseOrderService::class.java)

    /** Creates a PO with lines. Validates vendor, calculates totals. */
    suspend fun create(tenantId: UUID, request: CreatePurchaseOrderRequest): PurchaseOrder {
        require(request.poNumber.isNotBlank()) { "PO number must not be blank" }
        require(request.lines.isNotEmpty()) { "At least one line is required" }

        val vendorUuid = try {
            UUID.fromString(request.vendorId)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid vendor ID format")
        }

        // Calculate line totals and validate total amount BEFORE transaction
        val lineData = request.lines.map { line ->
            val qty = BigDecimal(line.quantity)
            val lineTotal = qty.multiply(BigDecimal(line.unitPrice)).toLong()
            line to lineTotal
        }
        val calculatedTotal = lineData.sumOf { it.second }

        if (request.totalAmount != null && request.totalAmount != calculatedTotal) {
            throw IllegalArgumentException(
                "Provided total amount (${request.totalAmount}) does not match " +
                    "sum of line totals ($calculatedTotal)"
            )
        }

        // Validate vendor exists in a separate read transaction
        val vendorExists = newSuspendedTransaction {
            VendorTable.selectAll()
                .where {
                    (VendorTable.id eq vendorUuid) and (VendorTable.tenantId eq tenantId)
                }
                .count() > 0
        }
        require(vendorExists) { "Vendor not found for this tenant" }

        return newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
            val poId = UUID.randomUUID()

            PurchaseOrderTable.insert {
                it[PurchaseOrderTable.id] = poId
                it[PurchaseOrderTable.tenantId] = tenantId
                it[PurchaseOrderTable.vendorId] = vendorUuid
                it[PurchaseOrderTable.poNumber] = request.poNumber.trim()
                it[PurchaseOrderTable.status] = PurchaseOrderStatus.OPEN
                it[PurchaseOrderTable.issuedDate] = LocalDate.parse(request.issuedDate)
                it[PurchaseOrderTable.expectedDate] =
                    request.expectedDate?.let { d -> LocalDate.parse(d) }
                it[PurchaseOrderTable.currency] = request.currency ?: "EUR"
                it[PurchaseOrderTable.totalAmount] = calculatedTotal
                it[PurchaseOrderTable.notes] = request.notes
                it[PurchaseOrderTable.metadata] = request.metadata ?: "{}"
                it[PurchaseOrderTable.createdAt] = now
                it[PurchaseOrderTable.updatedAt] = now
            }

            // Insert lines
            for ((line, lineTotal) in lineData) {
                PurchaseOrderLineTable.insert {
                    it[PurchaseOrderLineTable.tenantId] = tenantId
                    it[PurchaseOrderLineTable.purchaseOrderId] = poId
                    it[PurchaseOrderLineTable.lineNumber] = line.lineNumber
                    it[PurchaseOrderLineTable.itemCode] = line.itemCode?.trim()
                    it[PurchaseOrderLineTable.description] = line.description.trim()
                    it[PurchaseOrderLineTable.quantity] = BigDecimal(line.quantity)
                    it[PurchaseOrderLineTable.unitPrice] = line.unitPrice
                    it[PurchaseOrderLineTable.lineTotal] = lineTotal
                    it[PurchaseOrderLineTable.createdAt] = now
                    it[PurchaseOrderLineTable.updatedAt] = now
                }
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "purchase_order",
                entityId = poId,
                action = "created",
                newValues = Json.encodeToString(
                    CreatePurchaseOrderRequest.serializer(),
                    request,
                ),
            )

            logger.debug("Created PO {} for tenant {}", poId, tenantId)

            fetchPoWithLines(tenantId, poId)!!
        }
    }

    /** Returns a PO by ID with lines, scoped to the given tenant. */
    suspend fun getById(tenantId: UUID, id: UUID): PurchaseOrder? {
        return newSuspendedTransaction {
            fetchPoWithLines(tenantId, id)
        }
    }

    /** Lists POs with optional filters and cursor-based pagination (no lines). */
    suspend fun list(
        tenantId: UUID,
        vendorId: UUID? = null,
        status: String? = null,
        cursor: String? = null,
        pageSize: Int? = null,
    ): PageResult<PurchaseOrder> {
        val size = Pagination.clampPageSize(pageSize)
        val cursorData: CursorData? = Pagination.decodeCursorOrNull(cursor)

        return newSuspendedTransaction {
            val query = PurchaseOrderTable.selectAll()
                .where { PurchaseOrderTable.tenantId eq tenantId }

            if (vendorId != null) {
                query.andWhere { PurchaseOrderTable.vendorId eq vendorId }
            }

            if (!status.isNullOrBlank()) {
                query.andWhere { PurchaseOrderTable.status eq status }
            }

            if (cursorData != null) {
                val cursorInstant = cursorData.createdAt.toJavaInstant()
                    .atOffset(java.time.ZoneOffset.UTC)
                val cursorId = UUID.fromString(cursorData.id)
                query.andWhere {
                    (PurchaseOrderTable.createdAt less cursorInstant) or
                        ((PurchaseOrderTable.createdAt eq cursorInstant) and
                            (PurchaseOrderTable.id less cursorId))
                }
            }

            query.orderBy(PurchaseOrderTable.createdAt, SortOrder.DESC)
                .orderBy(PurchaseOrderTable.id, SortOrder.DESC)
                .limit(size + 1)

            val rows = query.toList()
            val hasMore = rows.size > size
            val items = rows.take(size).map { it.toPurchaseOrder() }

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

    /** Updates PO header fields. Only non-null fields are updated. */
    suspend fun update(
        tenantId: UUID,
        id: UUID,
        request: UpdatePurchaseOrderRequest,
    ): PurchaseOrder? {
        return newSuspendedTransaction {
            val existing = PurchaseOrderTable.selectAll()
                .where {
                    (PurchaseOrderTable.id eq id) and (PurchaseOrderTable.tenantId eq tenantId)
                }
                .singleOrNull() ?: return@newSuspendedTransaction null

            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)

            PurchaseOrderTable.update(
                where = {
                    (PurchaseOrderTable.id eq id) and (PurchaseOrderTable.tenantId eq tenantId)
                }
            ) {
                request.status?.let { s -> it[PurchaseOrderTable.status] = s }
                request.expectedDate?.let { d ->
                    it[PurchaseOrderTable.expectedDate] = LocalDate.parse(d)
                }
                if (request.notes != null) it[PurchaseOrderTable.notes] = request.notes
                request.metadata?.let { m -> it[PurchaseOrderTable.metadata] = m }
                it[PurchaseOrderTable.updatedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "purchase_order",
                entityId = id,
                action = "updated",
                oldValues = Json.encodeToString(
                    PurchaseOrder.serializer(),
                    existing.toPurchaseOrder(),
                ),
                newValues = Json.encodeToString(
                    UpdatePurchaseOrderRequest.serializer(),
                    request,
                ),
            )

            logger.debug("Updated PO {} for tenant {}", id, tenantId)

            fetchPoWithLines(tenantId, id)
        }
    }

    /**
     * Transitions a PO to a new status, enforcing the valid state machine.
     * Throws IllegalStateException for invalid transitions.
     * Throws NoSuchElementException if PO not found for the tenant.
     */
    suspend fun updateStatus(tenantId: UUID, id: UUID, newStatus: String): PurchaseOrder {
        // Read current status outside the write transaction
        val currentStatus = newSuspendedTransaction {
            PurchaseOrderTable.selectAll()
                .where {
                    (PurchaseOrderTable.id eq id) and (PurchaseOrderTable.tenantId eq tenantId)
                }
                .singleOrNull()
                ?.get(PurchaseOrderTable.status)
        } ?: throw NoSuchElementException("Purchase order not found")

        // Validate transition outside the transaction so exceptions propagate cleanly
        if (!PurchaseOrderStatus.isValidTransition(currentStatus, newStatus)) {
            throw IllegalStateException(
                "Invalid status transition from '$currentStatus' to '$newStatus'"
            )
        }

        return newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)

            PurchaseOrderTable.update(
                where = {
                    (PurchaseOrderTable.id eq id) and (PurchaseOrderTable.tenantId eq tenantId)
                }
            ) {
                it[PurchaseOrderTable.status] = newStatus
                it[PurchaseOrderTable.updatedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "purchase_order",
                entityId = id,
                action = "status_changed",
                oldValues = """{"status": "$currentStatus"}""",
                newValues = """{"status": "$newStatus"}""",
            )

            logger.debug("PO {} status changed: {} -> {}", id, currentStatus, newStatus)

            fetchPoWithLines(tenantId, id)!!
        }
    }

    /** Fetches a PO row and its lines within a transaction context. */
    private fun fetchPoWithLines(tenantId: UUID, poId: UUID): PurchaseOrder? {
        val poRow = PurchaseOrderTable.selectAll()
            .where {
                (PurchaseOrderTable.id eq poId) and (PurchaseOrderTable.tenantId eq tenantId)
            }
            .singleOrNull() ?: return null

        val lines = PurchaseOrderLineTable.selectAll()
            .where {
                (PurchaseOrderLineTable.purchaseOrderId eq poId) and
                    (PurchaseOrderLineTable.tenantId eq tenantId)
            }
            .orderBy(PurchaseOrderLineTable.lineNumber, SortOrder.ASC)
            .map { it.toPurchaseOrderLine() }

        return poRow.toPurchaseOrder(lines)
    }
}

/** Maps ResultRow to PurchaseOrder, optionally with lines. */
internal fun ResultRow.toPurchaseOrder(
    lines: List<PurchaseOrderLine> = emptyList(),
): PurchaseOrder = PurchaseOrder(
    id = this[PurchaseOrderTable.id].toString(),
    tenantId = this[PurchaseOrderTable.tenantId].toString(),
    vendorId = this[PurchaseOrderTable.vendorId].toString(),
    poNumber = this[PurchaseOrderTable.poNumber],
    status = this[PurchaseOrderTable.status],
    issuedDate = this[PurchaseOrderTable.issuedDate].toString(),
    expectedDate = this[PurchaseOrderTable.expectedDate]?.toString(),
    currency = this[PurchaseOrderTable.currency],
    totalAmount = this[PurchaseOrderTable.totalAmount],
    notes = this[PurchaseOrderTable.notes],
    metadata = this[PurchaseOrderTable.metadata],
    lines = lines,
    createdAt = this[PurchaseOrderTable.createdAt].toInstant().toString(),
    updatedAt = this[PurchaseOrderTable.updatedAt].toInstant().toString(),
)

/** Maps ResultRow to PurchaseOrderLine. */
internal fun ResultRow.toPurchaseOrderLine(): PurchaseOrderLine = PurchaseOrderLine(
    id = this[PurchaseOrderLineTable.id].toString(),
    tenantId = this[PurchaseOrderLineTable.tenantId].toString(),
    purchaseOrderId = this[PurchaseOrderLineTable.purchaseOrderId].toString(),
    lineNumber = this[PurchaseOrderLineTable.lineNumber],
    itemCode = this[PurchaseOrderLineTable.itemCode],
    description = this[PurchaseOrderLineTable.description],
    quantity = this[PurchaseOrderLineTable.quantity].toPlainString(),
    unitPrice = this[PurchaseOrderLineTable.unitPrice],
    lineTotal = this[PurchaseOrderLineTable.lineTotal],
    receivedQty = this[PurchaseOrderLineTable.receivedQty].toPlainString(),
    invoicedQty = this[PurchaseOrderLineTable.invoicedQty].toPlainString(),
    createdAt = this[PurchaseOrderLineTable.createdAt].toInstant().toString(),
    updatedAt = this[PurchaseOrderLineTable.updatedAt].toInstant().toString(),
)
