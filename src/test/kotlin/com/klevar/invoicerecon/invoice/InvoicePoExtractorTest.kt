package com.klevar.invoicerecon.invoice

import kotlin.test.assertEquals
import kotlin.test.assertNull

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Tests for InvoicePoExtractor -- regex-based PO reference extraction
 * from invoice line descriptions when po_reference is absent.
 */
class InvoicePoExtractorTest {

    @Nested
    inner class ExtractPoReference {

        @Test
        fun `extracts PO-digits pattern`() {
            val result = InvoicePoExtractor.extractPoReference(
                listOf("Widgets for PO-12345 delivery")
            )
            assertEquals("PO-12345", result)
        }

        @Test
        fun `extracts PO hash digits pattern`() {
            val result = InvoicePoExtractor.extractPoReference(
                listOf("Reference PO#67890 for services")
            )
            assertEquals("PO#67890", result)
        }

        @Test
        fun `extracts PO space digits pattern`() {
            val result = InvoicePoExtractor.extractPoReference(
                listOf("See PO 54321 for details")
            )
            assertEquals("PO 54321", result)
        }

        @Test
        fun `extracts PO digits no separator pattern`() {
            val result = InvoicePoExtractor.extractPoReference(
                listOf("Regarding PO99999 shipment")
            )
            assertEquals("PO99999", result)
        }

        @Test
        fun `extracts Purchase Order digits pattern`() {
            val result = InvoicePoExtractor.extractPoReference(
                listOf("Per Purchase Order 11111 agreement")
            )
            assertEquals("Purchase Order 11111", result)
        }

        @Test
        fun `case insensitive matching`() {
            val result = InvoicePoExtractor.extractPoReference(
                listOf("reference po-55555 for items")
            )
            assertEquals("po-55555", result)
        }

        @Test
        fun `case insensitive Purchase Order`() {
            val result = InvoicePoExtractor.extractPoReference(
                listOf("per purchase order 22222 services")
            )
            assertEquals("purchase order 22222", result)
        }

        @Test
        fun `returns null when no PO pattern found`() {
            val result = InvoicePoExtractor.extractPoReference(
                listOf("Widget A - standard delivery", "Widget B - express")
            )
            assertNull(result)
        }

        @Test
        fun `returns null for empty descriptions`() {
            val result = InvoicePoExtractor.extractPoReference(emptyList())
            assertNull(result)
        }

        @Test
        fun `extracts from second line if first has no match`() {
            val result = InvoicePoExtractor.extractPoReference(
                listOf("Widget A standard", "Widget B ref PO-77777")
            )
            assertEquals("PO-77777", result)
        }

        @Test
        fun `returns first match when multiple lines have PO refs`() {
            val result = InvoicePoExtractor.extractPoReference(
                listOf("See PO-11111 for Widget A", "See PO-22222 for Widget B")
            )
            assertEquals("PO-11111", result)
        }

        @Test
        fun `does not match partial words like EXPO`() {
            val result = InvoicePoExtractor.extractPoReference(
                listOf("EXPO2025 trade show supplies")
            )
            assertNull(result)
        }
    }
}
