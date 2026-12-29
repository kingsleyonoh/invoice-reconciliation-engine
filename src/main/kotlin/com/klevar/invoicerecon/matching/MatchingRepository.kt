package com.klevar.invoicerecon.matching

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.batchInsert
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.update

import com.klevar.invoicerecon.invoice.InvoiceLineTable
import com.klevar.invoicerecon.invoice.InvoiceStatus
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.shared.AuditLogger

/**
 * Database operations for the matching engine.
 *
 * All methods must be called within an Exposed transaction scope.
 * Extracted from MatchingEngine to respect the 300-line file limit.
 */
internal object MatchingRepository {

    fun createMatchRun(tenantId: UUID, triggerSource: String): UUID {
        val runId = UUID.randomUUID()
        val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
        MatchRunTable.insert {
            it[MatchRunTable.id] = runId
            it[MatchRunTable.tenantId] = tenantId
            it[MatchRunTable.status] = RunStatus.RUNNING
            it[MatchRunTable.triggerSource] = triggerSource
            it[MatchRunTable.startedAt] = now
            it[MatchRunTable.createdAt] = now
        }
        return runId
    }

    fun completeMatchRun(matchRunId: UUID, stats: MatchStats, durationMs: Int) {
        val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
        MatchRunTable.update({ MatchRunTable.id eq matchRunId }) {
            it[status] = RunStatus.COMPLETED
            it[invoicesProcessed] = stats.invoicesProcessed
            it[linesMatched] = stats.linesMatched
            it[linesUnmatched] = stats.linesUnmatched
            it[discrepanciesFound] = stats.discrepanciesFound
            it[avgConfidence] = BigDecimal(stats.avgConfidence)
                .setScale(3, RoundingMode.HALF_UP)
            it[MatchRunTable.durationMs] = durationMs
            it[completedAt] = now
        }
    }

    fun failMatchRun(matchRunId: UUID, error: String, durationMs: Int) {
        val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
        MatchRunTable.update({ MatchRunTable.id eq matchRunId }) {
            it[status] = RunStatus.FAILED
            it[errorMessage] = error
            it[MatchRunTable.durationMs] = durationMs
            it[completedAt] = now
        }
    }

    fun loadPendingInvoices(
        tenantId: UUID,
        invoiceIds: List<UUID>?,
    ): List<InvoiceData> {
        if (invoiceIds != null && invoiceIds.isEmpty()) return emptyList()

        val query = InvoiceTable.selectAll()
            .where {
                (InvoiceTable.tenantId eq tenantId) and
                    (InvoiceTable.status eq InvoiceStatus.PENDING)
            }

        if (invoiceIds != null) {
            query.andWhere { InvoiceTable.id inList invoiceIds }
        }

        return query.map { it.toInvoiceData() }
    }

    fun loadInvoiceLines(
        tenantId: UUID,
        invoiceId: UUID,
    ): List<MatchableInvoiceLine> {
        return InvoiceLineTable.selectAll()
            .where {
                (InvoiceLineTable.tenantId eq tenantId) and
                    (InvoiceLineTable.invoiceId eq invoiceId)
            }
            .orderBy(InvoiceLineTable.lineNumber, SortOrder.ASC)
            .map { row ->
                MatchableInvoiceLine(
                    id = row[InvoiceLineTable.id].toString(),
                    itemCode = row[InvoiceLineTable.itemCode],
                    description = row[InvoiceLineTable.description],
                    quantity = row[InvoiceLineTable.quantity],
                    unitPrice = row[InvoiceLineTable.unitPrice],
                    lineTotal = row[InvoiceLineTable.lineTotal],
                )
            }
    }

    fun loadPoLines(
        tenantId: UUID,
        poId: UUID,
    ): List<MatchablePoLine> {
        return PurchaseOrderLineTable.selectAll()
            .where {
                (PurchaseOrderLineTable.tenantId eq tenantId) and
                    (PurchaseOrderLineTable.purchaseOrderId eq poId)
            }
            .orderBy(PurchaseOrderLineTable.lineNumber, SortOrder.ASC)
            .map { row ->
                MatchablePoLine(
                    id = row[PurchaseOrderLineTable.id].toString(),
                    itemCode = row[PurchaseOrderLineTable.itemCode],
                    description = row[PurchaseOrderLineTable.description],
                    quantity = row[PurchaseOrderLineTable.quantity],
                    unitPrice = row[PurchaseOrderLineTable.unitPrice],
                    lineTotal = row[PurchaseOrderLineTable.lineTotal],
                    invoicedQty = row[PurchaseOrderLineTable.invoicedQty],
                )
            }
    }

    fun storeMatchResults(
        tenantId: UUID,
        matchRunId: UUID,
        lineMatches: List<LineMatch>,
        receiptVerifications: List<ReceiptVerification>,
        confidenceScore: ConfidenceScore,
    ) {
        if (lineMatches.isEmpty()) return
        val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
        val breakdownJson = Json.encodeToString(confidenceScore.breakdown)
        val roundedConfidence = BigDecimal(confidenceScore.overall)
            .setScale(3, RoundingMode.HALF_UP)

        val entries = lineMatches.mapIndexed { index, lm ->
            val rv = receiptVerifications.getOrNull(index)
            val matchType = determineMatchType(lm, rv)
            val qtyDelta = lm.poLine?.let { lm.invoiceLine.quantity - it.quantity }
                ?: BigDecimal.ZERO
            val priceDelta = lm.poLine?.let { lm.invoiceLine.unitPrice - it.unitPrice }
                ?: 0L
            val amountDelta = lm.poLine?.let { lm.invoiceLine.lineTotal - it.lineTotal }
                ?: 0L
            Triple(lm, rv, arrayOf<Any?>(matchType, qtyDelta, priceDelta, amountDelta))
        }

        MatchResultTable.batchInsert(entries) { (lm, rv, extras) ->
            this[MatchResultTable.tenantId] = tenantId
            this[MatchResultTable.matchRunId] = matchRunId
            this[MatchResultTable.invoiceLineId] = UUID.fromString(lm.invoiceLine.id)
            this[MatchResultTable.poLineId] = lm.poLine?.id?.let { id -> UUID.fromString(id) }
            this[MatchResultTable.receiptLineId] = rv?.receiptLineId
            this[MatchResultTable.matchType] = extras[0] as String
            this[MatchResultTable.confidence] = roundedConfidence
            this[MatchResultTable.scoreBreakdown] = breakdownJson
            this[MatchResultTable.quantityDelta] = extras[1] as BigDecimal
            this[MatchResultTable.priceDelta] = extras[2] as Long
            this[MatchResultTable.amountDelta] = extras[3] as Long
            this[MatchResultTable.createdAt] = now
            this[MatchResultTable.updatedAt] = now
        }
    }

    fun updateInvoiceStatus(tenantId: UUID, invoiceId: UUID, newStatus: String) {
        val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
        InvoiceTable.update(
            where = {
                (InvoiceTable.id eq invoiceId) and (InvoiceTable.tenantId eq tenantId)
            },
        ) {
            it[status] = newStatus
            it[updatedAt] = now
        }
    }

    fun updateInvoiceConfidence(tenantId: UUID, invoiceId: UUID, confidence: Double) {
        val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
        InvoiceTable.update(
            where = {
                (InvoiceTable.id eq invoiceId) and (InvoiceTable.tenantId eq tenantId)
            },
        ) {
            it[matchConfidence] = BigDecimal(confidence).setScale(3, RoundingMode.HALF_UP)
            it[updatedAt] = now
        }
    }

    fun updatePoLineInvoicedQty(tenantId: UUID, lineMatches: List<LineMatch>) {
        val deltasByPoLine = linkedMapOf<UUID, BigDecimal>()
        for (lm in lineMatches) {
            val poLine = lm.poLine ?: continue
            val poLineId = UUID.fromString(poLine.id)
            deltasByPoLine[poLineId] = (deltasByPoLine[poLineId] ?: BigDecimal.ZERO) + lm.invoiceLine.quantity
        }
        if (deltasByPoLine.isEmpty()) return

        val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
        val currentQtyById = PurchaseOrderLineTable.selectAll()
            .where {
                (PurchaseOrderLineTable.tenantId eq tenantId) and
                    (PurchaseOrderLineTable.id inList deltasByPoLine.keys.toList())
            }
            .associate { it[PurchaseOrderLineTable.id] to it[PurchaseOrderLineTable.invoicedQty] }

        for ((poLineId, delta) in deltasByPoLine) {
            val currentQty = currentQtyById[poLineId] ?: continue
            PurchaseOrderLineTable.update(
                where = {
                    (PurchaseOrderLineTable.id eq poLineId) and
                        (PurchaseOrderLineTable.tenantId eq tenantId)
                },
            ) {
                it[invoicedQty] = currentQty + delta
                it[updatedAt] = now
            }
        }
    }

    fun logMatchDecision(
        tenantId: UUID,
        invoiceId: UUID,
        confidenceScore: ConfidenceScore,
        matchedCount: Int,
        unmatchedCount: Int,
        discrepancyCount: Int,
    ) {
        AuditLogger.logAction(
            tenantId = tenantId,
            entityType = "invoice",
            entityId = invoiceId,
            action = "match_completed",
            actor = "system",
            newValues = Json.encodeToString(
                mapOf(
                    "confidence" to confidenceScore.overall.toString(),
                    "lines_matched" to matchedCount.toString(),
                    "lines_unmatched" to unmatchedCount.toString(),
                    "discrepancies" to discrepancyCount.toString(),
                ),
            ),
        )
    }

    private fun determineMatchType(
        lm: LineMatch,
        rv: ReceiptVerification?,
    ): String = when {
        lm.poLine == null -> MatchType.UNMATCHED
        rv?.matchType == MatchType.TWO_WAY_NO_RECEIPT -> MatchType.TWO_WAY_NO_RECEIPT
        rv?.matchType == MatchType.THREE_WAY -> MatchType.THREE_WAY
        else -> MatchType.PO_ONLY
    }

    private fun org.jetbrains.exposed.sql.ResultRow.toInvoiceData() = InvoiceData(
        id = this[InvoiceTable.id],
        vendorId = this[InvoiceTable.vendorId],
        poReference = this[InvoiceTable.poReference],
        totalAmount = this[InvoiceTable.totalAmount],
        currency = this[InvoiceTable.currency],
        invoiceDate = this[InvoiceTable.invoiceDate],
        metadata = this[InvoiceTable.metadata],
    )
}
