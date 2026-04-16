package com.klevar.invoicerecon.matching

import java.math.BigDecimal

import kotlin.test.assertEquals
import kotlin.test.assertTrue

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Tests for DiscrepancyDetector — Phase 5 discrepancy classification.
 *
 * Detects: quantity_mismatch, price_mismatch, amount_mismatch, overcharge,
 *          no_receipt, no_po, duplicate_invoice, tax_mismatch
 * Severity: low, medium, high, critical
 */
class DiscrepancyDetectorTest {

    private lateinit var detector: DiscrepancyDetector

    @BeforeEach
    fun setup() {
        detector = DiscrepancyDetector(amountTolerancePercent = 0.005)
    }

    // -- Helpers --

    private fun invoiceLine(
        id: String = "inv-line-1",
        quantity: BigDecimal = BigDecimal("10.0000"),
        unitPrice: Long = 10000L,
        lineTotal: Long = 100000L,
    ) = MatchableInvoiceLine(
        id = id,
        itemCode = "ITEM-A",
        description = "Widget A",
        quantity = quantity,
        unitPrice = unitPrice,
        lineTotal = lineTotal,
    )

    private fun poLine(
        quantity: BigDecimal = BigDecimal("10.0000"),
        unitPrice: Long = 10000L,
        lineTotal: Long = 100000L,
    ) = MatchablePoLine(
        id = "po-line-1",
        itemCode = "ITEM-A",
        description = "Widget A",
        quantity = quantity,
        unitPrice = unitPrice,
        lineTotal = lineTotal,
    )

    private fun lineMatch(
        invLine: MatchableInvoiceLine = invoiceLine(),
        pl: MatchablePoLine? = poLine(),
        confidence: Double = 1.0,
        method: String = "item_code",
    ) = LineMatch(
        invoiceLine = invLine,
        poLine = pl,
        confidence = confidence,
        method = method,
    )

    @Nested
    inner class QuantityMismatch {

        @Test
        fun `detects quantity mismatch when invoice qty differs from PO qty beyond tolerance`() {
            val invLine = invoiceLine(quantity = BigDecimal("12.0000"))
            val pl = poLine(quantity = BigDecimal("10.0000"))

            val result = detector.detect(
                lineMatches = listOf(lineMatch(invLine = invLine, pl = pl)),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 0.70,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 120000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val qtyDisc = result.filter { it.type == "quantity_mismatch" }
            assertEquals(1, qtyDisc.size)
        }

        @Test
        fun `no quantity mismatch when quantities match exactly`() {
            val invLine = invoiceLine(quantity = BigDecimal("10.0000"))
            val pl = poLine(quantity = BigDecimal("10.0000"))

            val result = detector.detect(
                lineMatches = listOf(lineMatch(invLine = invLine, pl = pl)),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 100000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val qtyDisc = result.filter { it.type == "quantity_mismatch" }
            assertTrue(qtyDisc.isEmpty())
        }
    }

    @Nested
    inner class PriceMismatch {

        @Test
        fun `detects price mismatch when invoice price differs from PO price`() {
            val invLine = invoiceLine(unitPrice = 12000L, lineTotal = 120000L)
            val pl = poLine(unitPrice = 10000L)

            val result = detector.detect(
                lineMatches = listOf(lineMatch(invLine = invLine, pl = pl)),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 120000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val priceDisc = result.filter { it.type == "price_mismatch" }
            assertEquals(1, priceDisc.size)
        }

        @Test
        fun `no price mismatch when prices match exactly`() {
            val result = detector.detect(
                lineMatches = listOf(lineMatch()),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 100000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val priceDisc = result.filter { it.type == "price_mismatch" }
            assertTrue(priceDisc.isEmpty())
        }
    }

    @Nested
    inner class Overcharge {

        @Test
        fun `detects overcharge when invoice price exceeds PO price`() {
            val invLine = invoiceLine(unitPrice = 12000L, lineTotal = 120000L)
            val pl = poLine(unitPrice = 10000L)

            val result = detector.detect(
                lineMatches = listOf(lineMatch(invLine = invLine, pl = pl)),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 120000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val overchargeDisc = result.filter { it.type == "overcharge" }
            assertEquals(1, overchargeDisc.size)
        }

        @Test
        fun `no overcharge when invoice price is lower than PO price`() {
            val invLine = invoiceLine(unitPrice = 9000L, lineTotal = 90000L)
            val pl = poLine(unitPrice = 10000L)

            val result = detector.detect(
                lineMatches = listOf(lineMatch(invLine = invLine, pl = pl)),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 90000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val overchargeDisc = result.filter { it.type == "overcharge" }
            assertTrue(overchargeDisc.isEmpty())
        }
    }

    @Nested
    inner class AmountMismatch {

        @Test
        fun `detects amount mismatch when invoice line total differs from PO line total`() {
            val invLine = invoiceLine(lineTotal = 120000L)
            val pl = poLine(lineTotal = 100000L)

            val result = detector.detect(
                lineMatches = listOf(lineMatch(invLine = invLine, pl = pl)),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 120000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val amtDisc = result.filter { it.type == "amount_mismatch" }
            assertEquals(1, amtDisc.size)
        }
    }

    @Nested
    inner class NoReceipt {

        @Test
        fun `detects no_receipt when match type is two_way_no_receipt`() {
            val result = detector.detect(
                lineMatches = listOf(lineMatch()),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = null,
                        quantityConfidence = 0.50,
                        dateValid = true,
                        matchType = MatchType.TWO_WAY_NO_RECEIPT,
                    ),
                ),
                invoiceTotalCents = 100000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val noReceiptDisc = result.filter { it.type == "no_receipt" }
            assertEquals(1, noReceiptDisc.size)
        }

        @Test
        fun `no no_receipt discrepancy for three_way match`() {
            val result = detector.detect(
                lineMatches = listOf(lineMatch()),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 100000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val noReceiptDisc = result.filter { it.type == "no_receipt" }
            assertTrue(noReceiptDisc.isEmpty())
        }
    }

    @Nested
    inner class NoPo {

        @Test
        fun `detects no_po when line match has no PO line`() {
            val result = detector.detect(
                lineMatches = listOf(
                    lineMatch(pl = null, confidence = 0.0, method = "unmatched"),
                ),
                receiptVerifications = emptyList(),
                invoiceTotalCents = 100000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val noPoDisc = result.filter { it.type == "no_po" }
            assertEquals(1, noPoDisc.size)
        }
    }

    @Nested
    inner class DuplicateInvoice {

        @Test
        fun `detects duplicate_invoice from metadata flag`() {
            val metadata = """{"flags":["potential_duplicate"]}"""

            val result = detector.detect(
                lineMatches = listOf(lineMatch()),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 100000L,
                currency = "EUR",
                invoiceMetadata = metadata,
            )

            val dupDisc = result.filter { it.type == "duplicate_invoice" }
            assertEquals(1, dupDisc.size)
        }

        @Test
        fun `no duplicate discrepancy when no flag in metadata`() {
            val result = detector.detect(
                lineMatches = listOf(lineMatch()),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 100000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val dupDisc = result.filter { it.type == "duplicate_invoice" }
            assertTrue(dupDisc.isEmpty())
        }
    }

    @Nested
    inner class TaxMismatch {

        @Test
        fun `detects tax_mismatch from metadata flag`() {
            val metadata = """{"flags":["tax_mismatch"]}"""

            val result = detector.detect(
                lineMatches = listOf(lineMatch()),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 100000L,
                currency = "EUR",
                invoiceMetadata = metadata,
            )

            val taxDisc = result.filter { it.type == "tax_mismatch" }
            assertEquals(1, taxDisc.size)
        }
    }

    @Nested
    inner class SeverityAssignment {

        @Test
        fun `low severity for discrepancy below 1 pct and below 10000 cents`() {
            // 100000 total, 100 cents/unit diff = 1% (just above 0.5% tolerance)
            // 100 * 10 qty = 1000 cents total diff (below 10000 low threshold)
            val invLine = invoiceLine(unitPrice = 10100L, lineTotal = 101000L)
            val pl = poLine(unitPrice = 10000L, lineTotal = 100000L)

            val result = detector.detect(
                lineMatches = listOf(lineMatch(invLine = invLine, pl = pl)),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 100500L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val priceDisc = result.filter { it.type == "price_mismatch" }
            assertTrue(priceDisc.isNotEmpty())
            assertEquals("low", priceDisc[0].severity)
        }

        @Test
        fun `medium severity for discrepancy between 1 and 5 pct`() {
            // 100000 total, 3000 cents diff = 3%
            val invLine = invoiceLine(unitPrice = 10300L, lineTotal = 103000L)
            val pl = poLine(unitPrice = 10000L, lineTotal = 100000L)

            val result = detector.detect(
                lineMatches = listOf(lineMatch(invLine = invLine, pl = pl)),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 103000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val priceDisc = result.filter { it.type == "price_mismatch" }
            assertTrue(priceDisc.isNotEmpty())
            assertEquals("medium", priceDisc[0].severity)
        }

        @Test
        fun `high severity for discrepancy between 5 and 10 pct`() {
            // 1000000 total (10,000 EUR), 70000 cents diff = 7%
            val invLine = invoiceLine(
                unitPrice = 107000L,
                lineTotal = 1070000L,
                quantity = BigDecimal("10.0000"),
            )
            val pl = poLine(
                unitPrice = 100000L,
                lineTotal = 1000000L,
                quantity = BigDecimal("10.0000"),
            )

            val result = detector.detect(
                lineMatches = listOf(lineMatch(invLine = invLine, pl = pl)),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 1070000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val priceDisc = result.filter { it.type == "price_mismatch" }
            assertTrue(priceDisc.isNotEmpty())
            assertEquals("high", priceDisc[0].severity)
        }

        @Test
        fun `critical severity for discrepancy above 10 pct`() {
            // 1000000 total, 150000 cents diff = 15%
            val invLine = invoiceLine(
                unitPrice = 115000L,
                lineTotal = 1150000L,
                quantity = BigDecimal("10.0000"),
            )
            val pl = poLine(
                unitPrice = 100000L,
                lineTotal = 1000000L,
                quantity = BigDecimal("10.0000"),
            )

            val result = detector.detect(
                lineMatches = listOf(lineMatch(invLine = invLine, pl = pl)),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 1150000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val priceDisc = result.filter { it.type == "price_mismatch" }
            assertTrue(priceDisc.isNotEmpty())
            assertEquals("critical", priceDisc[0].severity)
        }

        @Test
        fun `medium severity by absolute amount threshold 10000 to 100000 cents`() {
            // 5000000 total (50,000 EUR), 50000 cents diff = 1% but 50000 > 10000
            val invLine = invoiceLine(
                unitPrice = 505000L,
                lineTotal = 5050000L,
                quantity = BigDecimal("10.0000"),
            )
            val pl = poLine(
                unitPrice = 500000L,
                lineTotal = 5000000L,
                quantity = BigDecimal("10.0000"),
            )

            val result = detector.detect(
                lineMatches = listOf(lineMatch(invLine = invLine, pl = pl)),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 5050000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            val priceDisc = result.filter { it.type == "price_mismatch" }
            assertTrue(priceDisc.isNotEmpty())
            // 1% and 50000 cents -> medium (by amount threshold)
            assertEquals("medium", priceDisc[0].severity)
        }
    }

    @Nested
    inner class DiscrepancyFields {

        @Test
        fun `discrepancy contains currency and description`() {
            val invLine = invoiceLine(unitPrice = 15000L, lineTotal = 150000L)
            val pl = poLine(unitPrice = 10000L)

            val result = detector.detect(
                lineMatches = listOf(lineMatch(invLine = invLine, pl = pl)),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 150000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            assertTrue(result.isNotEmpty())
            assertEquals("EUR", result[0].currency)
            assertTrue(result[0].description.isNotBlank())
        }

        @Test
        fun `discrepancy amount_cents is positive`() {
            val invLine = invoiceLine(unitPrice = 15000L, lineTotal = 150000L)
            val pl = poLine(unitPrice = 10000L)

            val result = detector.detect(
                lineMatches = listOf(lineMatch(invLine = invLine, pl = pl)),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 150000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            result.forEach { disc ->
                assertTrue(disc.amountCents >= 0, "Amount should be non-negative")
            }
        }
    }

    @Nested
    inner class NoDiscrepancies {

        @Test
        fun `no discrepancies when everything matches perfectly`() {
            val result = detector.detect(
                lineMatches = listOf(lineMatch()),
                receiptVerifications = listOf(
                    ReceiptVerification(
                        receiptLineId = java.util.UUID.randomUUID(),
                        quantityConfidence = 1.0,
                        dateValid = true,
                        matchType = MatchType.THREE_WAY,
                    ),
                ),
                invoiceTotalCents = 100000L,
                currency = "EUR",
                invoiceMetadata = "{}",
            )

            assertTrue(result.isEmpty())
        }
    }
}
