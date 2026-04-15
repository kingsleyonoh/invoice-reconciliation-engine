package com.klevar.invoicerecon.matching

import java.math.BigDecimal
import java.util.UUID

import org.jetbrains.exposed.sql.JoinType
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import kotlinx.datetime.LocalDate

import com.klevar.invoicerecon.receipt.GoodsReceiptLineTable
import com.klevar.invoicerecon.receipt.GoodsReceiptTable

/**
 * Phase 3: Receipt Verification.
 *
 * Takes matched PO lines and verifies goods receipts exist.
 * - Find receipt lines linked to PO line via po_line_id
 * - Sum quantities across all receipt lines for the PO line
 * - Quantity comparison:
 *   - Exact match: confidence 1.0
 *   - Within 5% tolerance: confidence 0.90
 *   - Outside tolerance: confidence 0.70 (receipt exists but qty mismatch)
 *   - No receipt found: confidence 0.50, match_type = two_way_no_receipt
 * - Date validation: receipt_date <= invoice_date
 */
class ReceiptVerifier(
    private val quantityTolerancePercent: Double = DEFAULT_QTY_TOLERANCE,
) {

    /**
     * Verifies receipt existence and quantity for a matched PO line.
     *
     * @param tenantId Tenant scope
     * @param poLineId The matched PO line ID
     * @param invoicedQuantity The invoiced quantity to compare
     * @param invoiceDate The invoice date for date validation
     * @return ReceiptVerification with confidence, date validity, and match type
     */
    suspend fun verify(
        tenantId: UUID,
        poLineId: UUID,
        invoicedQuantity: BigDecimal,
        invoiceDate: LocalDate,
    ): ReceiptVerification = newSuspendedTransaction {
        // Find all receipt lines for this PO line within the tenant
        // Explicit join because FK is managed by migration, not Exposed
        val receiptLines = GoodsReceiptLineTable
            .join(
                GoodsReceiptTable,
                JoinType.INNER,
                onColumn = GoodsReceiptLineTable.goodsReceiptId,
                otherColumn = GoodsReceiptTable.id,
            )
            .selectAll()
            .where {
                (GoodsReceiptLineTable.tenantId eq tenantId) and
                    (GoodsReceiptLineTable.poLineId eq poLineId)
            }
            .toList()

        if (receiptLines.isEmpty()) {
            return@newSuspendedTransaction ReceiptVerification(
                receiptLineId = null,
                quantityConfidence = 0.50,
                dateValid = true,
                matchType = MatchType.TWO_WAY_NO_RECEIPT,
            )
        }

        // Sum received quantities across all receipt lines
        val totalReceived = receiptLines.fold(BigDecimal.ZERO) { acc, row ->
            acc + row[GoodsReceiptLineTable.quantity]
        }

        // Use the first receipt line ID as representative
        val representativeLineId = receiptLines.first()[GoodsReceiptLineTable.id]

        // Quantity confidence
        val quantityConfidence = computeQuantityConfidence(
            totalReceived,
            invoicedQuantity,
        )

        // Date validation: latest receipt date must be <= invoice date
        val latestReceiptDate = receiptLines.maxOf { row ->
            row[GoodsReceiptTable.receivedDate]
        }
        val dateValid = latestReceiptDate <= invoiceDate

        ReceiptVerification(
            receiptLineId = representativeLineId,
            quantityConfidence = quantityConfidence,
            dateValid = dateValid,
            matchType = MatchType.THREE_WAY,
        )
    }

    /**
     * Computes confidence based on quantity comparison.
     * Exact match: 1.0, within tolerance: 0.90, outside: 0.70
     */
    private fun computeQuantityConfidence(
        received: BigDecimal,
        invoiced: BigDecimal,
    ): Double {
        if (received.compareTo(invoiced) == 0) return 1.0

        val diff = (received - invoiced).abs()
        val reference = if (invoiced.compareTo(BigDecimal.ZERO) != 0) {
            invoiced.abs()
        } else {
            received.abs()
        }

        if (reference.compareTo(BigDecimal.ZERO) == 0) return 1.0

        val percentDiff = diff.toDouble() / reference.toDouble()
        return when {
            percentDiff <= quantityTolerancePercent -> 0.90
            else -> 0.70
        }
    }

    companion object {
        private const val DEFAULT_QTY_TOLERANCE = 0.05 // 5%
    }
}

/**
 * Result of receipt verification for a PO line.
 */
data class ReceiptVerification(
    val receiptLineId: UUID?,
    val quantityConfidence: Double,
    val dateValid: Boolean,
    val matchType: String,
)
