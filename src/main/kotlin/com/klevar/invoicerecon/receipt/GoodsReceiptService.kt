package com.klevar.invoicerecon.receipt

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

import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderStatus
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.shared.AuditLogger
import com.klevar.invoicerecon.shared.CursorData
import com.klevar.invoicerecon.shared.PageResult
import com.klevar.invoicerecon.shared.Pagination

/** Goods receipt CRUD with PO line qty updates and auto PO status transitions. */
class GoodsReceiptService {

    private val logger = LoggerFactory.getLogger(GoodsReceiptService::class.java)

    /**
     * Creates a goods receipt with lines.
     * Updates PO line received_qty for each line.
     * Auto-transitions PO status to partially_received or fully_received.
     */
    suspend fun create(tenantId: UUID, request: CreateGoodsReceiptRequest): GoodsReceipt {
        require(request.receiptNumber.isNotBlank()) { "Receipt number must not be blank" }
        require(request.lines.isNotEmpty()) { "At least one line is required" }

        val poUuid = try {
            UUID.fromString(request.purchaseOrderId)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid purchase order ID format")
        }

        // Validate PO exists outside the main transaction for clean exception propagation
        val poExists = newSuspendedTransaction {
            PurchaseOrderTable.selectAll()
                .where {
                    (PurchaseOrderTable.id eq poUuid) and
                        (PurchaseOrderTable.tenantId eq tenantId)
                }
                .count() > 0
        }
        require(poExists) { "Purchase order not found for this tenant" }

        return newSuspendedTransaction {

            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
            val receiptId = UUID.randomUUID()

            GoodsReceiptTable.insert {
                it[GoodsReceiptTable.id] = receiptId
                it[GoodsReceiptTable.tenantId] = tenantId
                it[GoodsReceiptTable.purchaseOrderId] = poUuid
                it[GoodsReceiptTable.receiptNumber] = request.receiptNumber.trim()
                it[GoodsReceiptTable.receivedDate] = LocalDate.parse(request.receivedDate)
                it[GoodsReceiptTable.receivedBy] = request.receivedBy?.trim()
                it[GoodsReceiptTable.notes] = request.notes
                it[GoodsReceiptTable.metadata] = request.metadata ?: "{}"
                it[GoodsReceiptTable.createdAt] = now
                it[GoodsReceiptTable.updatedAt] = now
            }

            // Insert lines and update PO line received_qty
            for (line in request.lines) {
                val poLineUuid = UUID.fromString(line.poLineId)
                val qty = BigDecimal(line.quantity)

                GoodsReceiptLineTable.insert {
                    it[GoodsReceiptLineTable.tenantId] = tenantId
                    it[GoodsReceiptLineTable.goodsReceiptId] = receiptId
                    it[GoodsReceiptLineTable.poLineId] = poLineUuid
                    it[GoodsReceiptLineTable.quantity] = qty
                    it[GoodsReceiptLineTable.notes] = line.notes
                    it[GoodsReceiptLineTable.createdAt] = now
                    it[GoodsReceiptLineTable.updatedAt] = now
                }

                // Update PO line received_qty: add the received quantity
                val currentQty = PurchaseOrderLineTable.selectAll()
                    .where {
                        (PurchaseOrderLineTable.id eq poLineUuid) and
                            (PurchaseOrderLineTable.tenantId eq tenantId)
                    }
                    .single()[PurchaseOrderLineTable.receivedQty]

                PurchaseOrderLineTable.update(
                    where = {
                        (PurchaseOrderLineTable.id eq poLineUuid) and
                            (PurchaseOrderLineTable.tenantId eq tenantId)
                    }
                ) {
                    it[PurchaseOrderLineTable.receivedQty] = currentQty.add(qty)
                    it[PurchaseOrderLineTable.updatedAt] = now
                }
            }

            // Auto-update PO status based on received quantities
            updatePoStatus(tenantId, poUuid, now)

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "goods_receipt",
                entityId = receiptId,
                action = "created",
                newValues = Json.encodeToString(
                    CreateGoodsReceiptRequest.serializer(),
                    request,
                ),
            )

            logger.debug("Created goods receipt {} for tenant {}", receiptId, tenantId)

            fetchReceiptWithLines(tenantId, receiptId)!!
        }
    }

    /** Returns a goods receipt by ID with lines, scoped to the given tenant. */
    suspend fun getById(tenantId: UUID, id: UUID): GoodsReceipt? {
        return newSuspendedTransaction {
            fetchReceiptWithLines(tenantId, id)
        }
    }

    /** Lists goods receipts with optional PO filter and cursor-based pagination. */
    suspend fun list(
        tenantId: UUID,
        poId: UUID? = null,
        cursor: String? = null,
        pageSize: Int? = null,
    ): PageResult<GoodsReceipt> {
        val size = Pagination.clampPageSize(pageSize)
        val cursorData: CursorData? = Pagination.decodeCursorOrNull(cursor)

        return newSuspendedTransaction {
            val query = GoodsReceiptTable.selectAll()
                .where { GoodsReceiptTable.tenantId eq tenantId }

            if (poId != null) {
                query.andWhere { GoodsReceiptTable.purchaseOrderId eq poId }
            }

            if (cursorData != null) {
                val cursorInstant = cursorData.createdAt.toJavaInstant()
                    .atOffset(java.time.ZoneOffset.UTC)
                val cursorId = UUID.fromString(cursorData.id)
                query.andWhere {
                    (GoodsReceiptTable.createdAt less cursorInstant) or
                        ((GoodsReceiptTable.createdAt eq cursorInstant) and
                            (GoodsReceiptTable.id less cursorId))
                }
            }

            query.orderBy(GoodsReceiptTable.createdAt, SortOrder.DESC)
                .orderBy(GoodsReceiptTable.id, SortOrder.DESC)
                .limit(size + 1)

            val rows = query.toList()
            val hasMore = rows.size > size
            val items = rows.take(size).map { it.toGoodsReceipt() }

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
     * Checks all PO lines and auto-transitions PO status:
     * - If ALL lines have received_qty >= quantity -> fully_received
     * - If SOME lines have received_qty > 0 -> partially_received
     *
     * Handles multi-step transitions (open -> partially_received -> fully_received)
     * when a single receipt fulfills all PO lines at once.
     */
    private fun updatePoStatus(
        tenantId: UUID,
        poId: UUID,
        now: java.time.OffsetDateTime,
    ) {
        val currentStatus = PurchaseOrderTable.selectAll()
            .where {
                (PurchaseOrderTable.id eq poId) and (PurchaseOrderTable.tenantId eq tenantId)
            }
            .single()[PurchaseOrderTable.status]

        val poLines = PurchaseOrderLineTable.selectAll()
            .where {
                (PurchaseOrderLineTable.purchaseOrderId eq poId) and
                    (PurchaseOrderLineTable.tenantId eq tenantId)
            }
            .toList()

        val allFullyReceived = poLines.all { line ->
            line[PurchaseOrderLineTable.receivedQty] >= line[PurchaseOrderLineTable.quantity]
        }
        val someReceived = poLines.any { line ->
            line[PurchaseOrderLineTable.receivedQty] > BigDecimal.ZERO
        }

        // Determine target statuses to transition through
        val targetStatuses = when {
            allFullyReceived && currentStatus == PurchaseOrderStatus.OPEN ->
                // Need to go open -> partially_received -> fully_received
                listOf(PurchaseOrderStatus.PARTIALLY_RECEIVED, PurchaseOrderStatus.FULLY_RECEIVED)
            allFullyReceived ->
                listOf(PurchaseOrderStatus.FULLY_RECEIVED)
            someReceived ->
                listOf(PurchaseOrderStatus.PARTIALLY_RECEIVED)
            else -> return // no change needed
        }

        var prevStatus = currentStatus
        for (newStatus in targetStatuses) {
            if (prevStatus != newStatus &&
                PurchaseOrderStatus.isValidTransition(prevStatus, newStatus)
            ) {
                PurchaseOrderTable.update(
                    where = {
                        (PurchaseOrderTable.id eq poId) and
                            (PurchaseOrderTable.tenantId eq tenantId)
                    }
                ) {
                    it[PurchaseOrderTable.status] = newStatus
                    it[PurchaseOrderTable.updatedAt] = now
                }

                AuditLogger.logAction(
                    tenantId = tenantId,
                    entityType = "purchase_order",
                    entityId = poId,
                    action = "status_changed",
                    oldValues = """{"status": "$prevStatus"}""",
                    newValues = """{"status": "$newStatus"}""",
                    metadata = """{"trigger": "goods_receipt"}""",
                )

                prevStatus = newStatus
            }
        }
    }

    /** Fetches a receipt row and its lines within a transaction context. */
    private fun fetchReceiptWithLines(tenantId: UUID, receiptId: UUID): GoodsReceipt? {
        val receiptRow = GoodsReceiptTable.selectAll()
            .where {
                (GoodsReceiptTable.id eq receiptId) and
                    (GoodsReceiptTable.tenantId eq tenantId)
            }
            .singleOrNull() ?: return null

        val lines = GoodsReceiptLineTable.selectAll()
            .where {
                (GoodsReceiptLineTable.goodsReceiptId eq receiptId) and
                    (GoodsReceiptLineTable.tenantId eq tenantId)
            }
            .map { it.toGoodsReceiptLine() }

        return receiptRow.toGoodsReceipt(lines)
    }
}

/** Maps ResultRow to GoodsReceipt, optionally with lines. */
internal fun ResultRow.toGoodsReceipt(
    lines: List<GoodsReceiptLine> = emptyList(),
): GoodsReceipt = GoodsReceipt(
    id = this[GoodsReceiptTable.id].toString(),
    tenantId = this[GoodsReceiptTable.tenantId].toString(),
    purchaseOrderId = this[GoodsReceiptTable.purchaseOrderId].toString(),
    receiptNumber = this[GoodsReceiptTable.receiptNumber],
    receivedDate = this[GoodsReceiptTable.receivedDate].toString(),
    receivedBy = this[GoodsReceiptTable.receivedBy],
    notes = this[GoodsReceiptTable.notes],
    metadata = this[GoodsReceiptTable.metadata],
    lines = lines,
    createdAt = this[GoodsReceiptTable.createdAt].toInstant().toString(),
    updatedAt = this[GoodsReceiptTable.updatedAt].toInstant().toString(),
)

/** Maps ResultRow to GoodsReceiptLine. */
internal fun ResultRow.toGoodsReceiptLine(): GoodsReceiptLine = GoodsReceiptLine(
    id = this[GoodsReceiptLineTable.id].toString(),
    tenantId = this[GoodsReceiptLineTable.tenantId].toString(),
    goodsReceiptId = this[GoodsReceiptLineTable.goodsReceiptId].toString(),
    poLineId = this[GoodsReceiptLineTable.poLineId].toString(),
    quantity = this[GoodsReceiptLineTable.quantity].toPlainString(),
    notes = this[GoodsReceiptLineTable.notes],
    createdAt = this[GoodsReceiptLineTable.createdAt].toInstant().toString(),
    updatedAt = this[GoodsReceiptLineTable.updatedAt].toInstant().toString(),
)
