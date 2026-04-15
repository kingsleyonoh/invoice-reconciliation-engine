package com.klevar.invoicerecon.matching

import kotlin.math.abs

import com.klevar.invoicerecon.shared.AmountUtils

/**
 * Phase 5: Discrepancy classification.
 *
 * Detects discrepancy types:
 *   quantity_mismatch, price_mismatch, amount_mismatch, overcharge,
 *   no_receipt, no_po, duplicate_invoice, tax_mismatch
 *
 * Severity assignment (per PRD Section 4.11):
 *   low:      <1% of invoice total AND <10000 cents (EUR100)
 *   medium:   1-5% OR 10000-100000 cents (EUR100-EUR1000)
 *   high:     5-10% OR 100000-1000000 cents (EUR1000-EUR10000)
 *   critical: >10% OR >1000000 cents (EUR10000)
 */
class DiscrepancyDetector(
    private val amountTolerancePercent: Double = DEFAULT_TOLERANCE,
) {

    fun detect(
        lineMatches: List<LineMatch>,
        receiptVerifications: List<ReceiptVerification>,
        invoiceTotalCents: Long,
        currency: String,
        invoiceMetadata: String,
    ): List<DetectedDiscrepancy> {
        val discrepancies = mutableListOf<DetectedDiscrepancy>()

        for (lm in lineMatches) {
            if (lm.poLine == null) {
                discrepancies.add(buildDisc("no_po", lm.invoiceLine.lineTotal,
                    invoiceTotalCents, currency,
                    "No PO match found for invoice line ${lm.invoiceLine.id}"))
                continue
            }
            detectQuantityMismatch(lm, invoiceTotalCents, currency)?.let { discrepancies.add(it) }
            detectPriceMismatch(lm, invoiceTotalCents, currency)?.let { discrepancies.add(it) }
            detectAmountMismatch(lm, invoiceTotalCents, currency)?.let { discrepancies.add(it) }
            detectOvercharge(lm, invoiceTotalCents, currency)?.let { discrepancies.add(it) }
        }

        for (rv in receiptVerifications) {
            if (rv.matchType == MatchType.TWO_WAY_NO_RECEIPT) {
                discrepancies.add(buildDisc("no_receipt", invoiceTotalCents,
                    invoiceTotalCents, currency,
                    "No goods receipt found for matched PO line"))
            }
        }

        detectMetadataFlags(invoiceMetadata, invoiceTotalCents, currency)
            .let { discrepancies.addAll(it) }

        return discrepancies
    }

    private fun detectQuantityMismatch(
        lm: LineMatch, totalCents: Long, currency: String,
    ): DetectedDiscrepancy? {
        val poLine = lm.poLine ?: return null
        val diff = lm.invoiceLine.quantity - poLine.quantity
        if (diff.abs().compareTo(java.math.BigDecimal.ZERO) == 0) return null

        val pctDiff = if (poLine.quantity.compareTo(java.math.BigDecimal.ZERO) != 0) {
            diff.abs().toDouble() / poLine.quantity.abs().toDouble()
        } else 1.0

        if (pctDiff <= amountTolerancePercent) return null
        val cents = (diff.abs().toDouble() * poLine.unitPrice).toLong()

        return buildDisc("quantity_mismatch", cents, totalCents, currency,
            "Quantity mismatch: invoice=${lm.invoiceLine.quantity}" +
                " vs PO=${poLine.quantity} (diff=${diff.abs()})")
    }

    private fun detectPriceMismatch(
        lm: LineMatch, totalCents: Long, currency: String,
    ): DetectedDiscrepancy? {
        val poLine = lm.poLine ?: return null
        val diff = abs(lm.invoiceLine.unitPrice - poLine.unitPrice)
        if (diff == 0L) return null

        val pctDiff = if (poLine.unitPrice != 0L) {
            diff.toDouble() / abs(poLine.unitPrice).toDouble()
        } else 1.0

        if (pctDiff <= amountTolerancePercent) return null
        val cents = diff * lm.invoiceLine.quantity.toLong()

        return buildDisc("price_mismatch", cents, totalCents, currency,
            "Price mismatch: invoice=${AmountUtils.fromCents(lm.invoiceLine.unitPrice)}" +
                " vs PO=${AmountUtils.fromCents(poLine.unitPrice)}" +
                " (${String.format("%.1f", pctDiff * 100)}% difference)")
    }

    private fun detectAmountMismatch(
        lm: LineMatch, totalCents: Long, currency: String,
    ): DetectedDiscrepancy? {
        val poLine = lm.poLine ?: return null
        val diff = abs(lm.invoiceLine.lineTotal - poLine.lineTotal)
        if (diff == 0L) return null

        val pctDiff = if (poLine.lineTotal != 0L) {
            diff.toDouble() / abs(poLine.lineTotal).toDouble()
        } else 1.0

        if (pctDiff <= amountTolerancePercent) return null

        return buildDisc("amount_mismatch", diff, totalCents, currency,
            "Amount mismatch: invoice line total=" +
                "${AmountUtils.fromCents(lm.invoiceLine.lineTotal)}" +
                " vs PO line total=${AmountUtils.fromCents(poLine.lineTotal)}" +
                " (diff=${AmountUtils.fromCents(diff)})")
    }

    private fun detectOvercharge(
        lm: LineMatch, totalCents: Long, currency: String,
    ): DetectedDiscrepancy? {
        val poLine = lm.poLine ?: return null
        if (lm.invoiceLine.unitPrice <= poLine.unitPrice) return null

        val diff = lm.invoiceLine.unitPrice - poLine.unitPrice
        val pctDiff = if (poLine.unitPrice != 0L) {
            diff.toDouble() / abs(poLine.unitPrice).toDouble()
        } else 1.0

        if (pctDiff <= amountTolerancePercent) return null
        val cents = diff * lm.invoiceLine.quantity.toLong()

        return buildDisc("overcharge", cents, totalCents, currency,
            "Overcharge: invoice price ${AmountUtils.fromCents(lm.invoiceLine.unitPrice)} " +
                "exceeds PO price ${AmountUtils.fromCents(poLine.unitPrice)}")
    }

    private fun detectMetadataFlags(
        metadata: String, totalCents: Long, currency: String,
    ): List<DetectedDiscrepancy> {
        val results = mutableListOf<DetectedDiscrepancy>()
        if (metadata.contains("potential_duplicate")) {
            results.add(buildDisc("duplicate_invoice", totalCents, totalCents,
                currency, "Invoice flagged as potential duplicate"))
        }
        if (metadata.contains("tax_mismatch")) {
            results.add(buildDisc("tax_mismatch", totalCents, totalCents,
                currency, "Invoice subtotal + tax does not equal total"))
        }
        return results
    }

    private fun buildDisc(
        type: String, amountCents: Long, invoiceTotalCents: Long,
        currency: String, description: String,
    ): DetectedDiscrepancy {
        val absCents = abs(amountCents)
        return DetectedDiscrepancy(type, assignSeverity(absCents, invoiceTotalCents),
            absCents, currency, description)
    }

    companion object {
        private const val DEFAULT_TOLERANCE = 0.005
        private const val LOW_PERCENT = 0.01
        private const val MEDIUM_PERCENT = 0.05
        private const val HIGH_PERCENT = 0.10
        private const val LOW_CENTS = 10_000L
        private const val MEDIUM_CENTS = 100_000L
        private const val HIGH_CENTS = 1_000_000L

        fun assignSeverity(discrepancyCents: Long, invoiceTotalCents: Long): String {
            val pct = if (invoiceTotalCents > 0) {
                discrepancyCents.toDouble() / invoiceTotalCents.toDouble()
            } else 1.0

            val byPct = when {
                pct > HIGH_PERCENT -> "critical"
                pct > MEDIUM_PERCENT -> "high"
                pct >= LOW_PERCENT -> "medium"
                else -> "low"
            }
            val byAmt = when {
                discrepancyCents > HIGH_CENTS -> "critical"
                discrepancyCents > MEDIUM_CENTS -> "high"
                discrepancyCents >= LOW_CENTS -> "medium"
                else -> "low"
            }
            val order = listOf("low", "medium", "high", "critical")
            return order[maxOf(order.indexOf(byPct), order.indexOf(byAmt))]
        }
    }
}

/** A detected discrepancy before persistence. */
data class DetectedDiscrepancy(
    val type: String,
    val severity: String,
    val amountCents: Long,
    val currency: String,
    val description: String,
)
