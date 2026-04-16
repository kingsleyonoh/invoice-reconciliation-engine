package com.klevar.invoicerecon.matching

import kotlin.math.abs

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Phase 4: Weighted confidence calculation.
 *
 * Formula:
 *   confidence = (po_match * 0.30) + (line_match * 0.30)
 *                + (receipt_match * 0.20) + (price_match * 0.20)
 *
 * Price match scoring:
 *   - Exact match: 1.0
 *   - Within tolerance: 0.90
 *   - Outside tolerance: max(0.0, 1.0 - abs_diff_percent)
 *
 * Stores breakdown in score_breakdown JSONB:
 *   {"po_match": 0.95, "line_match": 0.92, "receipt_match": 1.0,
 *    "price_match": 0.88, "overall": 0.94, "alternatives": [...]}
 */
class ConfidenceScorer(
    private val amountTolerancePercent: Double = DEFAULT_TOLERANCE,
) {

    /**
     * Calculates weighted confidence score from all matching phases.
     *
     * @param poResolution Phase 1 result
     * @param lineMatches Phase 2 results (one per invoice line)
     * @param receiptVerifications Phase 3 results
     * @param alternatives Other POs considered during resolution
     * @return ConfidenceScore with overall, breakdown map, and alternatives
     */
    fun score(
        poResolution: PoResolution,
        lineMatches: List<LineMatch>,
        receiptVerifications: List<ReceiptVerification>,
        alternatives: List<PoAlternative> = emptyList(),
    ): ConfidenceScore {
        val poMatch = poResolution.confidence

        val lineMatch = if (lineMatches.isNotEmpty()) {
            lineMatches.sumOf { it.confidence } / lineMatches.size
        } else {
            0.0
        }

        val receiptMatch = if (receiptVerifications.isNotEmpty()) {
            receiptVerifications.sumOf { it.quantityConfidence } / receiptVerifications.size
        } else {
            0.0
        }

        val priceMatch = computeAveragePriceMatch(lineMatches)

        val overall = (poMatch * PO_WEIGHT) +
            (lineMatch * LINE_WEIGHT) +
            (receiptMatch * RECEIPT_WEIGHT) +
            (priceMatch * PRICE_WEIGHT)

        val clampedOverall = overall.coerceIn(0.0, 1.0)

        val breakdown = mapOf(
            "po_match" to poMatch,
            "line_match" to lineMatch,
            "receipt_match" to receiptMatch,
            "price_match" to priceMatch,
            "overall" to clampedOverall,
        )

        return ConfidenceScore(
            overall = clampedOverall,
            breakdown = breakdown,
            alternatives = alternatives,
        )
    }

    /**
     * Computes average price match score across all matched invoice lines.
     * For each line with a matched PO line, compares unit prices.
     */
    private fun computeAveragePriceMatch(lineMatches: List<LineMatch>): Double {
        val matchedLines = lineMatches.filter { it.poLine != null }
        if (matchedLines.isEmpty()) return 0.0

        val total = matchedLines.sumOf { lm ->
            computePriceMatch(lm.invoiceLine.unitPrice, lm.poLine!!.unitPrice)
        }
        return total / matchedLines.size
    }

    /**
     * Computes price match confidence for a single line.
     * Exact = 1.0, within tolerance = 0.90, outside = max(0, 1 - diff%)
     */
    private fun computePriceMatch(invoicePrice: Long, poPrice: Long): Double {
        if (invoicePrice == poPrice) return 1.0
        if (poPrice == 0L) return 0.0

        val diffPercent = abs(invoicePrice - poPrice).toDouble() / abs(poPrice).toDouble()

        return when {
            diffPercent <= amountTolerancePercent -> 0.90
            else -> (1.0 - diffPercent).coerceAtLeast(0.0)
        }
    }

    companion object {
        private const val PO_WEIGHT = 0.30
        private const val LINE_WEIGHT = 0.30
        private const val RECEIPT_WEIGHT = 0.20
        private const val PRICE_WEIGHT = 0.20
        private const val DEFAULT_TOLERANCE = 0.005 // 0.5%
    }
}

/**
 * Result of confidence scoring with breakdown and alternatives.
 */
data class ConfidenceScore(
    val overall: Double,
    val breakdown: Map<String, Double>,
    val alternatives: List<PoAlternative> = emptyList(),
)

/**
 * Alternative PO candidate considered during resolution.
 */
@Serializable
data class PoAlternative(
    @SerialName("po_id") val poId: String,
    val confidence: Double,
)
