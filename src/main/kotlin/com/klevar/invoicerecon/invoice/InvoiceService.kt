package com.klevar.invoicerecon.invoice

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

/**
 * Invoice CRUD with duplicate detection, amount validation,
 * cursor-based pagination, and tenant isolation.
 */
class InvoiceService {

    private val logger = LoggerFactory.getLogger(InvoiceService::class.java)

    /** Creates an invoice with lines. Validates vendor, amounts, detects duplicates. */
    suspend fun create(tenantId: UUID, request: CreateInvoiceRequest): Invoice {
        require(request.invoiceNumber.isNotBlank()) { "Invoice number must not be blank" }
        require(request.lines.isNotEmpty()) { "At least one line is required" }

        val vendorUuid = try {
            UUID.fromString(request.vendorId)
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid vendor ID format")
        }

        // Validate amount totals: subtotal + tax_amount == total_amount (1 cent tolerance)
        val expectedTotal = request.subtotal + request.taxAmount
        val totalDiff = kotlin.math.abs(expectedTotal - request.totalAmount)
        require(totalDiff <= 1) {
            "Total amount (${request.totalAmount}) does not match " +
                "subtotal (${request.subtotal}) + tax (${request.taxAmount}) = $expectedTotal"
        }
        val hasTaxMismatch = totalDiff == 1L

        // Calculate and validate line totals
        val lineData = request.lines.map { line ->
            val qty = BigDecimal(line.quantity)
            val calculatedLineTotal = qty.multiply(BigDecimal(line.unitPrice)).toLong()

            if (line.lineTotal != null) {
                val lineDiff = kotlin.math.abs(calculatedLineTotal - line.lineTotal)
                require(lineDiff <= 1) {
                    "Line ${line.lineNumber}: line_total (${line.lineTotal}) does not match " +
                        "quantity (${line.quantity}) * unit_price (${line.unitPrice}) = $calculatedLineTotal"
                }
            }

            line to calculatedLineTotal
        }

        // Validate vendor exists for this tenant
        val vendorExists = newSuspendedTransaction {
            VendorTable.selectAll()
                .where {
                    (VendorTable.id eq vendorUuid) and (VendorTable.tenantId eq tenantId)
                }
                .count() > 0
        }
        require(vendorExists) { "Vendor not found for this tenant" }

        // Check for exact duplicate (same tenant + vendor + invoice_number)
        val existingInvoice = newSuspendedTransaction {
            InvoiceTable.selectAll()
                .where {
                    (InvoiceTable.tenantId eq tenantId) and
                        (InvoiceTable.vendorId eq vendorUuid) and
                        (InvoiceTable.invoiceNumber eq request.invoiceNumber.trim())
                }
                .singleOrNull()
        }
        if (existingInvoice != null) {
            throw DuplicateInvoiceException(
                existingInvoiceId = existingInvoice[InvoiceTable.id].toString(),
                message = "Invoice ${request.invoiceNumber} already exists for this vendor",
            )
        }

        // Check for potential duplicate (same vendor + total + date within 7 days)
        val invoiceDate = LocalDate.parse(request.invoiceDate)
        val potentialDuplicate = newSuspendedTransaction {
            checkPotentialDuplicate(tenantId, vendorUuid, request.totalAmount, invoiceDate)
        }

        // Build metadata with potential flags
        val metadataStr = buildMetadata(request.metadata, hasTaxMismatch)

        return newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
            val invoiceId = UUID.randomUUID()

            InvoiceTable.insert {
                it[InvoiceTable.id] = invoiceId
                it[InvoiceTable.tenantId] = tenantId
                it[InvoiceTable.vendorId] = vendorUuid
                it[InvoiceTable.invoiceNumber] = request.invoiceNumber.trim()
                it[InvoiceTable.status] = InvoiceStatus.PENDING
                it[InvoiceTable.invoiceDate] = invoiceDate
                it[InvoiceTable.dueDate] = request.dueDate?.let { d -> LocalDate.parse(d) }
                it[InvoiceTable.currency] = request.currency ?: "EUR"
                it[InvoiceTable.subtotal] = request.subtotal
                it[InvoiceTable.taxAmount] = request.taxAmount
                it[InvoiceTable.totalAmount] = request.totalAmount
                it[InvoiceTable.poReference] = request.poReference
                it[InvoiceTable.sourceType] = request.source ?: InvoiceSource.API
                it[InvoiceTable.rawPayload] = request.rawPayload
                it[InvoiceTable.metadata] = metadataStr
                it[InvoiceTable.createdAt] = now
                it[InvoiceTable.updatedAt] = now
            }

            for ((line, calculatedTotal) in lineData) {
                InvoiceLineTable.insert {
                    it[InvoiceLineTable.tenantId] = tenantId
                    it[InvoiceLineTable.invoiceId] = invoiceId
                    it[InvoiceLineTable.lineNumber] = line.lineNumber
                    it[InvoiceLineTable.itemCode] = line.itemCode?.trim()
                    it[InvoiceLineTable.description] = line.description.trim()
                    it[InvoiceLineTable.quantity] = BigDecimal(line.quantity)
                    it[InvoiceLineTable.unitPrice] = line.unitPrice
                    it[InvoiceLineTable.lineTotal] = calculatedTotal
                    it[InvoiceLineTable.poLineReference] = line.poLineReference
                    it[InvoiceLineTable.createdAt] = now
                    it[InvoiceLineTable.updatedAt] = now
                }
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "invoice",
                entityId = invoiceId,
                action = "created",
                newValues = Json.encodeToString(
                    CreateInvoiceRequest.serializer(),
                    request,
                ),
            )

            logger.debug("Created invoice {} for tenant {}", invoiceId, tenantId)

            fetchInvoiceWithLines(tenantId, invoiceId, potentialDuplicate)!!
        }
    }

    /** Returns an invoice by ID with lines, scoped to the given tenant. */
    suspend fun getById(tenantId: UUID, id: UUID): Invoice? {
        return newSuspendedTransaction {
            fetchInvoiceWithLines(tenantId, id)
        }
    }

    /** Lists invoices with optional filters and cursor-based pagination (no lines). */
    suspend fun list(
        tenantId: UUID,
        vendorId: UUID? = null,
        status: String? = null,
        from: String? = null,
        to: String? = null,
        cursor: String? = null,
        pageSize: Int? = null,
    ): PageResult<Invoice> {
        val size = Pagination.clampPageSize(pageSize)
        val cursorData: CursorData? = Pagination.decodeCursorOrNull(cursor)

        return newSuspendedTransaction {
            val query = InvoiceTable.selectAll()
                .where { InvoiceTable.tenantId eq tenantId }

            if (vendorId != null) {
                query.andWhere { InvoiceTable.vendorId eq vendorId }
            }

            if (!status.isNullOrBlank()) {
                query.andWhere { InvoiceTable.status eq status }
            }

            if (!from.isNullOrBlank()) {
                val fromDate = LocalDate.parse(from)
                query.andWhere { InvoiceTable.invoiceDate greaterEq fromDate }
            }

            if (!to.isNullOrBlank()) {
                val toDate = LocalDate.parse(to)
                query.andWhere { InvoiceTable.invoiceDate lessEq toDate }
            }

            if (cursorData != null) {
                val cursorInstant = cursorData.createdAt.toJavaInstant()
                    .atOffset(java.time.ZoneOffset.UTC)
                val cursorId = UUID.fromString(cursorData.id)
                query.andWhere {
                    (InvoiceTable.createdAt less cursorInstant) or
                        ((InvoiceTable.createdAt eq cursorInstant) and
                            (InvoiceTable.id less cursorId))
                }
            }

            query.orderBy(InvoiceTable.createdAt, SortOrder.DESC)
                .orderBy(InvoiceTable.id, SortOrder.DESC)
                .limit(size + 1)

            val rows = query.toList()
            val hasMore = rows.size > size
            val items = rows.take(size).map { it.toInvoice() }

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
     * Transitions an invoice to a new status, enforcing the valid state machine.
     * Throws IllegalStateException for invalid transitions.
     * Throws NoSuchElementException if invoice not found for the tenant.
     */
    suspend fun updateStatus(tenantId: UUID, id: UUID, newStatus: String): Invoice {
        val currentStatus = newSuspendedTransaction {
            InvoiceTable.selectAll()
                .where {
                    (InvoiceTable.id eq id) and (InvoiceTable.tenantId eq tenantId)
                }
                .singleOrNull()
                ?.get(InvoiceTable.status)
        } ?: throw NoSuchElementException("Invoice not found")

        if (!InvoiceStatus.isValidTransition(currentStatus, newStatus)) {
            throw IllegalStateException(
                "Invalid status transition from '$currentStatus' to '$newStatus'"
            )
        }

        return newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)

            InvoiceTable.update(
                where = {
                    (InvoiceTable.id eq id) and (InvoiceTable.tenantId eq tenantId)
                }
            ) {
                it[InvoiceTable.status] = newStatus
                it[InvoiceTable.updatedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenantId,
                entityType = "invoice",
                entityId = id,
                action = "status_changed",
                oldValues = """{"status": "$currentStatus"}""",
                newValues = """{"status": "$newStatus"}""",
            )

            logger.debug("Invoice {} status changed: {} -> {}", id, currentStatus, newStatus)

            fetchInvoiceWithLines(tenantId, id)!!
        }
    }

    /** Fetches an invoice row and its lines within a transaction context. */
    private fun fetchInvoiceWithLines(
        tenantId: UUID,
        invoiceId: UUID,
        potentialDuplicate: String? = null,
    ): Invoice? {
        val invoiceRow = InvoiceTable.selectAll()
            .where {
                (InvoiceTable.id eq invoiceId) and (InvoiceTable.tenantId eq tenantId)
            }
            .singleOrNull() ?: return null

        val lines = InvoiceLineTable.selectAll()
            .where {
                (InvoiceLineTable.invoiceId eq invoiceId) and
                    (InvoiceLineTable.tenantId eq tenantId)
            }
            .orderBy(InvoiceLineTable.lineNumber, SortOrder.ASC)
            .map { it.toInvoiceLine() }

        return invoiceRow.toInvoice(lines, potentialDuplicate)
    }

    /**
     * Checks for potential duplicate: same vendor + total_amount + invoice_date within 7 days.
     * Returns the existing invoice ID as a warning string, or null if no potential duplicate.
     */
    private fun checkPotentialDuplicate(
        tenantId: UUID,
        vendorId: UUID,
        totalAmount: Long,
        invoiceDate: LocalDate,
    ): String? {
        val windowStart = LocalDate.fromEpochDays(invoiceDate.toEpochDays() - 7)
        val windowEnd = LocalDate.fromEpochDays(invoiceDate.toEpochDays() + 7)

        val match = InvoiceTable.selectAll()
            .where {
                (InvoiceTable.tenantId eq tenantId) and
                    (InvoiceTable.vendorId eq vendorId) and
                    (InvoiceTable.totalAmount eq totalAmount) and
                    (InvoiceTable.invoiceDate greaterEq windowStart) and
                    (InvoiceTable.invoiceDate lessEq windowEnd)
            }
            .firstOrNull()

        return match?.let { it[InvoiceTable.id].toString() }
    }

    /** Builds metadata JSON, injecting flags like tax_mismatch. */
    private fun buildMetadata(requestMetadata: String?, hasTaxMismatch: Boolean): String {
        if (!hasTaxMismatch) return requestMetadata ?: "{}"

        // Parse existing metadata and add flag
        return try {
            val base = if (requestMetadata.isNullOrBlank()) "{}" else requestMetadata
            val element = Json.parseToJsonElement(base)
            val obj = element as kotlinx.serialization.json.JsonObject
            val parsed = obj.toMutableMap()
            parsed["tax_mismatch"] = kotlinx.serialization.json.JsonPrimitive(true)
            Json.encodeToString(
                kotlinx.serialization.json.JsonObject.serializer(),
                kotlinx.serialization.json.JsonObject(parsed),
            )
        } catch (e: Exception) {
            """{"tax_mismatch": true}"""
        }
    }
}
