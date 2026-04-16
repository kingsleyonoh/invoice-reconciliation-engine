package com.klevar.invoicerecon.matching

import java.math.BigDecimal

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Tests for LineMatcher — Phase 2 line-level matching.
 * Strategy chain: item code exact → description fuzzy → amount fallback → unmatched
 */
class LineMatcherTest {

    private lateinit var matcher: LineMatcher

    @BeforeEach
    fun setup() {
        matcher = LineMatcher()
    }

    /** Helper to create a MatchableInvoiceLine. */
    private fun invoiceLine(
        id: String = "inv-line-1",
        itemCode: String? = null,
        description: String = "Widget A",
        quantity: BigDecimal = BigDecimal("10.0000"),
        unitPrice: Long = 10000L,
        lineTotal: Long = 100000L,
    ) = MatchableInvoiceLine(
        id = id,
        itemCode = itemCode,
        description = description,
        quantity = quantity,
        unitPrice = unitPrice,
        lineTotal = lineTotal,
    )

    /** Helper to create a MatchablePoLine. */
    private fun poLine(
        id: String = "po-line-1",
        itemCode: String? = null,
        description: String = "Widget A",
        quantity: BigDecimal = BigDecimal("10.0000"),
        unitPrice: Long = 10000L,
        lineTotal: Long = 100000L,
        invoicedQty: BigDecimal = BigDecimal.ZERO,
    ) = MatchablePoLine(
        id = id,
        itemCode = itemCode,
        description = description,
        quantity = quantity,
        unitPrice = unitPrice,
        lineTotal = lineTotal,
        invoicedQty = invoicedQty,
    )

    @Nested
    inner class ItemCodeExactMatch {

        @Test
        fun `exact item code match returns confidence 1_0`() {
            val invLine = invoiceLine(itemCode = "WIDGET-A")
            val poLines = listOf(poLine(itemCode = "WIDGET-A"))

            val results = matcher.matchLines(listOf(invLine), poLines)

            assertEquals(1, results.size)
            assertNotNull(results[0].poLine)
            assertEquals(1.0, results[0].confidence)
            assertEquals("item_code", results[0].method)
        }

        @Test
        fun `item code match is case insensitive`() {
            val invLine = invoiceLine(itemCode = "widget-a")
            val poLines = listOf(poLine(itemCode = "WIDGET-A"))

            val results = matcher.matchLines(listOf(invLine), poLines)

            assertEquals(1, results.size)
            assertNotNull(results[0].poLine)
            assertEquals(1.0, results[0].confidence)
            assertEquals("item_code", results[0].method)
        }

        @Test
        fun `no match when item codes differ`() {
            val invLine = invoiceLine(
                itemCode = "ITEM-X",
                description = "Totally unique thing ZZZZZ",
                unitPrice = 99999L,
            )
            val poLines = listOf(
                poLine(
                    itemCode = "ITEM-Y",
                    description = "Another unique thing QQQQQ",
                    unitPrice = 11111L,
                ),
            )

            val results = matcher.matchLines(listOf(invLine), poLines)

            assertEquals(1, results.size)
            // Should not match on item code; description and price are different too
            assertNull(results[0].poLine)
        }
    }

    @Nested
    inner class DescriptionFuzzyMatch {

        @Test
        fun `description fuzzy match above 0_85 returns score times 0_9`() {
            val invLine = invoiceLine(
                itemCode = null,
                description = "Standard Widget Type A",
            )
            val poLines = listOf(
                poLine(
                    itemCode = null,
                    description = "Standard Widget Type A",
                ),
            )

            val results = matcher.matchLines(listOf(invLine), poLines)

            assertEquals(1, results.size)
            assertNotNull(results[0].poLine)
            // Identical descriptions => JW = 1.0, confidence = 1.0 * 0.9 = 0.9
            assertEquals(0.9, results[0].confidence, 0.01)
            assertEquals("description", results[0].method)
        }

        @Test
        fun `description match below threshold returns no match`() {
            val invLine = invoiceLine(
                itemCode = null,
                description = "ABC",
                unitPrice = 99999L,
            )
            val poLines = listOf(
                poLine(
                    itemCode = null,
                    description = "XYZ",
                    unitPrice = 11111L,
                ),
            )

            val results = matcher.matchLines(listOf(invLine), poLines)

            assertEquals(1, results.size)
            assertNull(results[0].poLine)
        }
    }

    @Nested
    inner class AmountFallback {

        @Test
        fun `unit price within tolerance returns confidence 0_70`() {
            val invLine = invoiceLine(
                itemCode = null,
                description = "AAAA unique desc 12345",
                unitPrice = 10000L,
            )
            val poLines = listOf(
                poLine(
                    itemCode = null,
                    description = "BBBB different desc 67890",
                    unitPrice = 10000L,
                ),
            )

            val results = matcher.matchLines(listOf(invLine), poLines)

            assertEquals(1, results.size)
            assertNotNull(results[0].poLine)
            assertEquals(0.70, results[0].confidence, 0.01)
            assertEquals("amount", results[0].method)
        }

        @Test
        fun `unit price outside tolerance does not match`() {
            val invLine = invoiceLine(
                itemCode = null,
                description = "CCCC unique 111",
                unitPrice = 10000L,
            )
            val poLines = listOf(
                poLine(
                    itemCode = null,
                    description = "DDDD unique 222",
                    unitPrice = 20000L, // 100% different
                ),
            )

            val results = matcher.matchLines(listOf(invLine), poLines)

            assertEquals(1, results.size)
            assertNull(results[0].poLine)
        }
    }

    @Nested
    inner class PartiallyInvoiced {

        @Test
        fun `partially invoiced PO line only matches uninvoiced remainder`() {
            val invLine = invoiceLine(
                itemCode = "PART-001",
                quantity = BigDecimal("5.0000"),
                unitPrice = 10000L,
                lineTotal = 50000L,
            )
            val poLines = listOf(
                poLine(
                    itemCode = "PART-001",
                    quantity = BigDecimal("10.0000"),
                    invoicedQty = BigDecimal("7.0000"), // only 3 available
                ),
            )

            val results = matcher.matchLines(listOf(invLine), poLines)

            assertEquals(1, results.size)
            // Should still match (available qty = 3, invoice qty = 5 > 3 but we still match the line)
            assertNotNull(results[0].poLine)
        }

        @Test
        fun `fully invoiced PO line is not available for matching`() {
            val invLine = invoiceLine(
                itemCode = "FULL-001",
                quantity = BigDecimal("5.0000"),
            )
            val poLines = listOf(
                poLine(
                    itemCode = "FULL-001",
                    quantity = BigDecimal("10.0000"),
                    invoicedQty = BigDecimal("10.0000"), // fully invoiced
                ),
            )

            val results = matcher.matchLines(listOf(invLine), poLines)

            assertEquals(1, results.size)
            assertNull(results[0].poLine)
            assertEquals("unmatched", results[0].method)
        }
    }

    @Nested
    inner class MultipleLines {

        @Test
        fun `matches multiple invoice lines to best-fit PO lines`() {
            val invLines = listOf(
                invoiceLine(id = "inv-1", itemCode = "A", description = "Item A"),
                invoiceLine(id = "inv-2", itemCode = "B", description = "Item B"),
            )
            val poLines = listOf(
                poLine(id = "po-1", itemCode = "A", description = "Item A"),
                poLine(id = "po-2", itemCode = "B", description = "Item B"),
            )

            val results = matcher.matchLines(invLines, poLines)

            assertEquals(2, results.size)
            assertNotNull(results[0].poLine)
            assertNotNull(results[1].poLine)
            // Each invoice line should match a different PO line
            assertTrue(results[0].poLine!!.id != results[1].poLine!!.id)
        }

        @Test
        fun `unmatched invoice lines have null poLine`() {
            val invLines = listOf(
                invoiceLine(id = "inv-1", itemCode = "A"),
                invoiceLine(
                    id = "inv-2",
                    itemCode = "Z-NONEXIST",
                    description = "XXXX uniq 999",
                    unitPrice = 99999L,
                ),
            )
            val poLines = listOf(
                poLine(id = "po-1", itemCode = "A"),
            )

            val results = matcher.matchLines(invLines, poLines)

            assertEquals(2, results.size)
            val matched = results.filter { it.poLine != null }
            val unmatched = results.filter { it.poLine == null }
            assertEquals(1, matched.size)
            assertEquals(1, unmatched.size)
            assertEquals(0.0, unmatched[0].confidence)
            assertEquals("unmatched", unmatched[0].method)
        }

        @Test
        fun `PO line already matched is not reused for another invoice line`() {
            // Two invoice lines with same item code, only one PO line
            val invLines = listOf(
                invoiceLine(id = "inv-1", itemCode = "SAME"),
                invoiceLine(id = "inv-2", itemCode = "SAME"),
            )
            val poLines = listOf(
                poLine(id = "po-1", itemCode = "SAME"),
            )

            val results = matcher.matchLines(invLines, poLines)

            assertEquals(2, results.size)
            val matched = results.filter { it.poLine != null }
            assertEquals(1, matched.size, "Only one invoice line should match the single PO line")
        }
    }

    @Nested
    inner class EmptyInputs {

        @Test
        fun `empty invoice lines returns empty results`() {
            val results = matcher.matchLines(emptyList(), listOf(poLine()))
            assertTrue(results.isEmpty())
        }

        @Test
        fun `empty PO lines returns all unmatched`() {
            val invLines = listOf(invoiceLine(id = "inv-1"))

            val results = matcher.matchLines(invLines, emptyList())

            assertEquals(1, results.size)
            assertNull(results[0].poLine)
            assertEquals(0.0, results[0].confidence)
        }
    }
}
