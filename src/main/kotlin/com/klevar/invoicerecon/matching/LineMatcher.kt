package com.klevar.invoicerecon.matching

import java.math.BigDecimal

import com.klevar.invoicerecon.shared.FuzzyText

/**
 * Phase 2: Line-level matching.
 *
 * Takes invoice lines + PO lines and finds best line-to-line matches.
 * Strategy chain per invoice line (stop at first match):
 *   1. Item code exact match (confidence 1.0)
 *   2. Description similarity via Jaro-Winkler > 0.85 (confidence = score * 0.9)
 *   3. Amount match fallback: unit_price within tolerance (confidence 0.70)
 *   4. Unmatched (confidence 0.0)
 *
 * Partially invoiced PO lines: only match if available_qty > 0
 * (available_qty = quantity - invoiced_qty).
 * Each PO line can only be matched to one invoice line per run.
 */
class LineMatcher(
    private val amountTolerancePercent: Double = DEFAULT_AMOUNT_TOLERANCE,
) {

    /**
     * Matches invoice lines to PO lines using the strategy chain.
     *
     * @param invoiceLines Invoice lines to match
     * @param poLines Available PO lines
     * @return List of LineMatch results, one per invoice line
     */
    fun matchLines(
        invoiceLines: List<MatchableInvoiceLine>,
        poLines: List<MatchablePoLine>,
    ): List<LineMatch> {
        if (invoiceLines.isEmpty()) return emptyList()

        // Track which PO lines have been claimed
        val claimed = mutableSetOf<String>()

        return invoiceLines.map { invLine ->
            val available = poLines.filter { pl ->
                pl.id !in claimed && hasAvailableQuantity(pl)
            }
            val match = findBestMatch(invLine, available)
            if (match.poLine != null) {
                claimed.add(match.poLine.id)
            }
            match
        }
    }

    /**
     * Finds the best matching PO line for a single invoice line.
     */
    private fun findBestMatch(
        invLine: MatchableInvoiceLine,
        poLines: List<MatchablePoLine>,
    ): LineMatch {
        if (poLines.isEmpty()) {
            return LineMatch(invLine, null, 0.0, "unmatched")
        }

        // Strategy 1: Item code exact match (case-insensitive)
        if (invLine.itemCode != null) {
            val codeMatch = poLines.firstOrNull { pl ->
                pl.itemCode != null &&
                    pl.itemCode.equals(invLine.itemCode, ignoreCase = true)
            }
            if (codeMatch != null) {
                return LineMatch(invLine, codeMatch, 1.0, "item_code")
            }
        }

        // Strategy 2: Description similarity > 0.85
        var bestDescScore = 0.0
        var bestDescLine: MatchablePoLine? = null
        for (pl in poLines) {
            val score = FuzzyText.jaroWinkler(invLine.description, pl.description)
            if (score > DESCRIPTION_THRESHOLD && score > bestDescScore) {
                bestDescScore = score
                bestDescLine = pl
            }
        }
        if (bestDescLine != null) {
            return LineMatch(
                invLine, bestDescLine,
                bestDescScore * DESCRIPTION_CONFIDENCE_FACTOR,
                "description",
            )
        }

        // Strategy 3: Unit price within tolerance
        val priceMatch = poLines.firstOrNull { pl ->
            isWithinTolerance(invLine.unitPrice, pl.unitPrice)
        }
        if (priceMatch != null) {
            return LineMatch(invLine, priceMatch, 0.70, "amount")
        }

        // No match
        return LineMatch(invLine, null, 0.0, "unmatched")
    }

    /**
     * Returns true if the PO line has uninvoiced quantity available.
     */
    private fun hasAvailableQuantity(poLine: MatchablePoLine): Boolean {
        val available = poLine.quantity - poLine.invoicedQty
        return available > BigDecimal.ZERO
    }

    /**
     * Returns true if two unit prices are within the configured tolerance.
     */
    private fun isWithinTolerance(a: Long, b: Long): Boolean {
        if (b == 0L && a == 0L) return true
        if (b == 0L) return false
        val diff = kotlin.math.abs(a - b).toDouble()
        val threshold = kotlin.math.abs(b) * amountTolerancePercent
        return diff <= threshold
    }

    companion object {
        private const val DESCRIPTION_THRESHOLD = 0.85
        private const val DESCRIPTION_CONFIDENCE_FACTOR = 0.9
        private const val DEFAULT_AMOUNT_TOLERANCE = 0.05 // 5%
    }
}

/** Lightweight data class for an invoice line during matching. */
data class MatchableInvoiceLine(
    val id: String,
    val itemCode: String?,
    val description: String,
    val quantity: BigDecimal,
    val unitPrice: Long,
    val lineTotal: Long,
)

/** Lightweight data class for a PO line during matching. */
data class MatchablePoLine(
    val id: String,
    val itemCode: String?,
    val description: String,
    val quantity: BigDecimal,
    val unitPrice: Long,
    val lineTotal: Long,
    val invoicedQty: BigDecimal = BigDecimal.ZERO,
)

/**
 * Result of line-level matching for a single invoice line.
 */
data class LineMatch(
    val invoiceLine: MatchableInvoiceLine,
    val poLine: MatchablePoLine?,
    val confidence: Double,
    val method: String,
)
