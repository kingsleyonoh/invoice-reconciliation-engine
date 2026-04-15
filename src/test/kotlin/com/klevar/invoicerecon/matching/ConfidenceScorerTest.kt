package com.klevar.invoicerecon.matching

import java.math.BigDecimal

import kotlin.test.assertEquals
import kotlin.test.assertTrue

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Tests for ConfidenceScorer — Phase 4 weighted confidence calculation.
 * Formula: confidence = (po_match * 0.30) + (line_match * 0.30) + (receipt_match * 0.20) + (price_match * 0.20)
 */
class ConfidenceScorerTest {

    private lateinit var scorer: ConfidenceScorer

    @BeforeEach
    fun setup() {
        scorer = ConfidenceScorer(amountTolerancePercent = 0.005) // 0.5%
    }

    @Nested
    inner class WeightedFormula {

        @Test
        fun `perfect scores produce overall 1_0`() {
            val result = scorer.score(
                poResolution = PoResolution(
                    poId = java.util.UUID.randomUUID(),
                    confidence = 1.0,
                    method = "exact",
                ),
                lineMatches = listOf(
                    lineMatch(confidence = 1.0, method = "item_code"),
                ),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
            )

            assertEquals(1.0, result.overall, 0.001)
        }

        @Test
        fun `weighted formula applies correct weights`() {
            // po_match=0.80, line_match=0.60, receipt_match=0.50, price_match=1.0
            // expected = (0.80*0.30) + (0.60*0.30) + (0.50*0.20) + (1.0*0.20)
            //          = 0.24 + 0.18 + 0.10 + 0.20 = 0.72
            val result = scorer.score(
                poResolution = PoResolution(
                    poId = java.util.UUID.randomUUID(),
                    confidence = 0.80,
                    method = "fuzzy",
                ),
                lineMatches = listOf(
                    lineMatch(
                        confidence = 0.60,
                        method = "description",
                        invoiceUnitPrice = 10000L,
                        poUnitPrice = 10000L, // exact price match => 1.0
                    ),
                ),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 0.50,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
            )

            assertEquals(0.72, result.overall, 0.01)
        }

        @Test
        fun `zero scores produce overall 0_0`() {
            val result = scorer.score(
                poResolution = PoResolution(poId = null, confidence = 0.0, method = "none"),
                lineMatches = listOf(
                    lineMatch(confidence = 0.0, method = "unmatched", hasPo = false),
                ),
                receiptVerifications = emptyList(),
            )

            assertEquals(0.0, result.overall, 0.001)
        }
    }

    @Nested
    inner class PriceMatchScoring {

        @Test
        fun `exact price match returns 1_0`() {
            val result = scorer.score(
                poResolution = PoResolution(
                    poId = java.util.UUID.randomUUID(),
                    confidence = 1.0,
                    method = "exact",
                ),
                lineMatches = listOf(
                    lineMatch(
                        confidence = 1.0,
                        method = "item_code",
                        invoiceUnitPrice = 10000L,
                        poUnitPrice = 10000L,
                    ),
                ),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
            )

            // price_match component should be 1.0
            val priceScore = result.breakdown["price_match"]
            assertEquals(1.0, priceScore!!, 0.001)
        }

        @Test
        fun `price within tolerance returns 0_90`() {
            // 0.5% tolerance; 10000 vs 10040 = 0.4% difference
            val result = scorer.score(
                poResolution = PoResolution(
                    poId = java.util.UUID.randomUUID(),
                    confidence = 1.0,
                    method = "exact",
                ),
                lineMatches = listOf(
                    lineMatch(
                        confidence = 1.0,
                        method = "item_code",
                        invoiceUnitPrice = 10040L,
                        poUnitPrice = 10000L,
                    ),
                ),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
            )

            val priceScore = result.breakdown["price_match"]
            assertEquals(0.90, priceScore!!, 0.001)
        }

        @Test
        fun `price outside tolerance returns degraded score`() {
            // 10000 vs 12000 = 20% difference => price_match = 1.0 - 0.20 = 0.80
            val result = scorer.score(
                poResolution = PoResolution(
                    poId = java.util.UUID.randomUUID(),
                    confidence = 1.0,
                    method = "exact",
                ),
                lineMatches = listOf(
                    lineMatch(
                        confidence = 1.0,
                        method = "item_code",
                        invoiceUnitPrice = 12000L,
                        poUnitPrice = 10000L,
                    ),
                ),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
            )

            val priceScore = result.breakdown["price_match"]
            assertEquals(0.80, priceScore!!, 0.01)
        }

        @Test
        fun `price match with no PO line returns 0_0`() {
            val result = scorer.score(
                poResolution = PoResolution(poId = null, confidence = 0.0, method = "none"),
                lineMatches = listOf(
                    lineMatch(confidence = 0.0, method = "unmatched", hasPo = false),
                ),
                receiptVerifications = emptyList(),
            )

            val priceScore = result.breakdown["price_match"]
            assertEquals(0.0, priceScore!!, 0.001)
        }
    }

    @Nested
    inner class BreakdownContents {

        @Test
        fun `breakdown contains all four components plus overall`() {
            val result = scorer.score(
                poResolution = PoResolution(
                    poId = java.util.UUID.randomUUID(),
                    confidence = 0.95,
                    method = "normalized",
                ),
                lineMatches = listOf(
                    lineMatch(confidence = 0.9, method = "description"),
                ),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
            )

            assertTrue(result.breakdown.containsKey("po_match"))
            assertTrue(result.breakdown.containsKey("line_match"))
            assertTrue(result.breakdown.containsKey("receipt_match"))
            assertTrue(result.breakdown.containsKey("price_match"))
            assertTrue(result.breakdown.containsKey("overall"))
            assertEquals(result.overall, result.breakdown["overall"]!!, 0.001)
        }
    }

    @Nested
    inner class MultipleLines {

        @Test
        fun `averages line match confidence across multiple lines`() {
            // Two lines: 1.0 and 0.5 => avg line_match = 0.75
            val result = scorer.score(
                poResolution = PoResolution(
                    poId = java.util.UUID.randomUUID(),
                    confidence = 1.0,
                    method = "exact",
                ),
                lineMatches = listOf(
                    lineMatch(id = "1", confidence = 1.0, method = "item_code"),
                    lineMatch(id = "2", confidence = 0.5, method = "description"),
                ),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
            )

            assertEquals(0.75, result.breakdown["line_match"]!!, 0.01)
        }

        @Test
        fun `averages receipt confidence across multiple verifications`() {
            val result = scorer.score(
                poResolution = PoResolution(
                    poId = java.util.UUID.randomUUID(),
                    confidence = 1.0,
                    method = "exact",
                ),
                lineMatches = listOf(
                    lineMatch(confidence = 1.0, method = "item_code"),
                ),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 0.5,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
            )

            assertEquals(0.75, result.breakdown["receipt_match"]!!, 0.01)
        }

        @Test
        fun `empty receipt verifications yield 0_0 receipt confidence`() {
            val result = scorer.score(
                poResolution = PoResolution(
                    poId = java.util.UUID.randomUUID(),
                    confidence = 1.0,
                    method = "exact",
                ),
                lineMatches = listOf(
                    lineMatch(confidence = 1.0, method = "item_code"),
                ),
                receiptVerifications = emptyList(),
            )

            assertEquals(0.0, result.breakdown["receipt_match"]!!, 0.001)
        }
    }

    @Nested
    inner class Alternatives {

        @Test
        fun `alternatives list is stored in result`() {
            val alt1 = PoAlternative(
                poId = java.util.UUID.randomUUID().toString(),
                confidence = 0.72,
            )
            val alt2 = PoAlternative(
                poId = java.util.UUID.randomUUID().toString(),
                confidence = 0.55,
            )

            val result = scorer.score(
                poResolution = PoResolution(
                    poId = java.util.UUID.randomUUID(),
                    confidence = 1.0,
                    method = "exact",
                ),
                lineMatches = listOf(
                    lineMatch(confidence = 1.0, method = "item_code"),
                ),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                alternatives = listOf(alt1, alt2),
            )

            assertEquals(2, result.alternatives.size)
            assertEquals(alt1.poId, result.alternatives[0].poId)
            assertEquals(0.72, result.alternatives[0].confidence)
        }

        @Test
        fun `empty alternatives defaults to empty list`() {
            val result = scorer.score(
                poResolution = PoResolution(
                    poId = java.util.UUID.randomUUID(),
                    confidence = 1.0,
                    method = "exact",
                ),
                lineMatches = listOf(
                    lineMatch(confidence = 1.0, method = "item_code"),
                ),
                receiptVerifications = emptyList(),
            )

            assertTrue(result.alternatives.isEmpty())
        }
    }

    @Nested
    inner class EdgeCases {

        @Test
        fun `empty line matches produce line_match 0_0`() {
            val result = scorer.score(
                poResolution = PoResolution(
                    poId = java.util.UUID.randomUUID(),
                    confidence = 1.0,
                    method = "exact",
                ),
                lineMatches = emptyList(),
                receiptVerifications = emptyList(),
            )

            assertEquals(0.0, result.breakdown["line_match"]!!, 0.001)
            assertEquals(0.0, result.breakdown["price_match"]!!, 0.001)
        }

        @Test
        fun `overall never exceeds 1_0`() {
            val result = scorer.score(
                poResolution = PoResolution(
                    poId = java.util.UUID.randomUUID(),
                    confidence = 1.0,
                    method = "exact",
                ),
                lineMatches = listOf(
                    lineMatch(confidence = 1.0, method = "item_code"),
                ),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
            )

            assertTrue(result.overall <= 1.0)
        }

        @Test
        fun `overall never goes below 0_0`() {
            val result = scorer.score(
                poResolution = PoResolution(poId = null, confidence = 0.0, method = "none"),
                lineMatches = emptyList(),
                receiptVerifications = emptyList(),
            )

            assertTrue(result.overall >= 0.0)
        }
    }

    // -- Helpers --

    private fun lineMatch(
        id: String = "inv-line-1",
        confidence: Double = 1.0,
        method: String = "item_code",
        invoiceUnitPrice: Long = 10000L,
        poUnitPrice: Long = 10000L,
        hasPo: Boolean = true,
    ): LineMatch = LineMatch(
        invoiceLine = MatchableInvoiceLine(
            id = id,
            itemCode = "ITEM-A",
            description = "Widget A",
            quantity = BigDecimal("10.0000"),
            unitPrice = invoiceUnitPrice,
            lineTotal = invoiceUnitPrice * 10,
        ),
        poLine = if (hasPo) MatchablePoLine(
            id = "po-line-$id",
            itemCode = "ITEM-A",
            description = "Widget A",
            quantity = BigDecimal("10.0000"),
            unitPrice = poUnitPrice,
            lineTotal = poUnitPrice * 10,
        ) else null,
        confidence = confidence,
        method = method,
    )
}
