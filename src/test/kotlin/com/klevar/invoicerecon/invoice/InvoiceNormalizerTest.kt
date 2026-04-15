package com.klevar.invoicerecon.invoice

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Tests for InvoiceNormalizer -- QuickBooks and Xero payload normalization.
 * Converts external payloads to CreateInvoiceRequest.
 */
class InvoiceNormalizerTest {

    @Nested
    inner class QuickBooksNormalization {

        @Test
        fun `normalizes QuickBooks invoice payload`() {
            val payload = """
            {
                "TxnDate": "2026-04-01",
                "DueDate": "2026-05-01",
                "TotalAmt": 1250.00,
                "DocNumber": "QB-INV-001",
                "CurrencyRef": { "value": "USD" },
                "VendorRef": { "value": "VEND-QB-001" },
                "Line": [
                    {
                        "DetailType": "ItemBasedExpenseLineDetail",
                        "Amount": 500.00,
                        "Description": "Widget A",
                        "ItemBasedExpenseLineDetail": {
                            "ItemRef": { "name": "ITEM-A" },
                            "Qty": 10,
                            "UnitPrice": 50.00
                        }
                    },
                    {
                        "DetailType": "ItemBasedExpenseLineDetail",
                        "Amount": 750.00,
                        "Description": "Widget B",
                        "ItemBasedExpenseLineDetail": {
                            "ItemRef": { "name": "ITEM-B" },
                            "Qty": 5,
                            "UnitPrice": 150.00
                        }
                    },
                    {
                        "DetailType": "SubTotalLineDetail",
                        "Amount": 1250.00
                    }
                ]
            }
            """.trimIndent()

            val result = InvoiceNormalizer.normalizeQuickBooks(payload)
            assertEquals("QB-INV-001", result.invoiceNumber)
            assertEquals("2026-04-01", result.invoiceDate)
            assertEquals("2026-05-01", result.dueDate)
            assertEquals(125000L, result.totalAmount) // 1250.00 * 100
            assertEquals("USD", result.currency)
            assertEquals("VEND-QB-001", result.vendorId) // vendor ref value
            assertEquals(2, result.lines.size)
            assertEquals("Widget A", result.lines[0].description)
            assertEquals(5000L, result.lines[0].unitPrice) // 50.00 * 100
            assertEquals("10", result.lines[0].quantity)
        }

        @Test
        fun `filters out non-ItemBasedExpenseLineDetail lines`() {
            val payload = """
            {
                "TxnDate": "2026-04-01",
                "TotalAmt": 100.00,
                "DocNumber": "QB-FILT-001",
                "VendorRef": { "value": "VEND-001" },
                "Line": [
                    {
                        "DetailType": "ItemBasedExpenseLineDetail",
                        "Amount": 100.00,
                        "Description": "Widget A",
                        "ItemBasedExpenseLineDetail": {
                            "ItemRef": { "name": "ITEM-A" },
                            "Qty": 1,
                            "UnitPrice": 100.00
                        }
                    },
                    {
                        "DetailType": "SubTotalLineDetail",
                        "Amount": 100.00
                    }
                ]
            }
            """.trimIndent()

            val result = InvoiceNormalizer.normalizeQuickBooks(payload)
            assertEquals(1, result.lines.size)
        }

        @Test
        fun `sets source to quickbooks`() {
            val payload = """
            {
                "TxnDate": "2026-04-01",
                "TotalAmt": 100.00,
                "DocNumber": "QB-SRC-001",
                "VendorRef": { "value": "VEND-001" },
                "Line": [
                    {
                        "DetailType": "ItemBasedExpenseLineDetail",
                        "Amount": 100.00,
                        "Description": "Widget A",
                        "ItemBasedExpenseLineDetail": {
                            "ItemRef": { "name": "ITEM-A" },
                            "Qty": 1,
                            "UnitPrice": 100.00
                        }
                    }
                ]
            }
            """.trimIndent()

            val result = InvoiceNormalizer.normalizeQuickBooks(payload)
            assertEquals("quickbooks", result.source)
        }

        @Test
        fun `stores raw payload`() {
            val payload = """
            {
                "TxnDate": "2026-04-01",
                "TotalAmt": 100.00,
                "DocNumber": "QB-RAW-001",
                "VendorRef": { "value": "VEND-001" },
                "Line": [
                    {
                        "DetailType": "ItemBasedExpenseLineDetail",
                        "Amount": 100.00,
                        "Description": "Widget A",
                        "ItemBasedExpenseLineDetail": {
                            "ItemRef": { "name": "ITEM-A" },
                            "Qty": 1,
                            "UnitPrice": 100.00
                        }
                    }
                ]
            }
            """.trimIndent()

            val result = InvoiceNormalizer.normalizeQuickBooks(payload)
            assertNotNull(result.rawPayload)
        }

        @Test
        fun `throws on missing required fields`() {
            val payload = """{ "TxnDate": "2026-04-01" }"""
            assertThrows<IllegalArgumentException> {
                InvoiceNormalizer.normalizeQuickBooks(payload)
            }
        }
    }

    @Nested
    inner class XeroNormalization {

        @Test
        fun `normalizes Xero invoice payload`() {
            val payload = """
            {
                "Date": "2026-04-01",
                "DueDate": "2026-05-01",
                "Total": 990.00,
                "SubTotal": 900.00,
                "TotalTax": 90.00,
                "InvoiceNumber": "XERO-INV-001",
                "CurrencyCode": "GBP",
                "Contact": { "Name": "Xero Vendor Co" },
                "LineItems": [
                    {
                        "ItemCode": "XITEM-A",
                        "Description": "Gadget A",
                        "Quantity": 3,
                        "UnitAmount": 300.00,
                        "LineAmount": 900.00
                    }
                ]
            }
            """.trimIndent()

            val result = InvoiceNormalizer.normalizeXero(payload)
            assertEquals("XERO-INV-001", result.invoiceNumber)
            assertEquals("2026-04-01", result.invoiceDate)
            assertEquals("2026-05-01", result.dueDate)
            assertEquals(99000L, result.totalAmount) // 990.00 * 100
            assertEquals(90000L, result.subtotal) // 900.00 * 100
            assertEquals(9000L, result.taxAmount) // 90.00 * 100
            assertEquals("GBP", result.currency)
            assertEquals("Xero Vendor Co", result.vendorId) // contact name
            assertEquals(1, result.lines.size)
            assertEquals("XITEM-A", result.lines[0].itemCode)
            assertEquals("Gadget A", result.lines[0].description)
            assertEquals(30000L, result.lines[0].unitPrice) // 300.00 * 100
            assertEquals("3", result.lines[0].quantity)
        }

        @Test
        fun `sets source to xero`() {
            val payload = """
            {
                "Date": "2026-04-01",
                "Total": 100.00,
                "SubTotal": 100.00,
                "TotalTax": 0.00,
                "InvoiceNumber": "XERO-SRC-001",
                "Contact": { "Name": "Xero Vendor" },
                "LineItems": [
                    {
                        "Description": "Widget",
                        "Quantity": 1,
                        "UnitAmount": 100.00,
                        "LineAmount": 100.00
                    }
                ]
            }
            """.trimIndent()

            val result = InvoiceNormalizer.normalizeXero(payload)
            assertEquals("xero", result.source)
        }

        @Test
        fun `stores raw payload`() {
            val payload = """
            {
                "Date": "2026-04-01",
                "Total": 100.00,
                "SubTotal": 100.00,
                "TotalTax": 0.00,
                "InvoiceNumber": "XERO-RAW-001",
                "Contact": { "Name": "Xero Vendor" },
                "LineItems": [
                    {
                        "Description": "Widget",
                        "Quantity": 1,
                        "UnitAmount": 100.00,
                        "LineAmount": 100.00
                    }
                ]
            }
            """.trimIndent()

            val result = InvoiceNormalizer.normalizeXero(payload)
            assertNotNull(result.rawPayload)
        }

        @Test
        fun `throws on missing required fields`() {
            val payload = """{ "Date": "2026-04-01" }"""
            assertThrows<IllegalArgumentException> {
                InvoiceNormalizer.normalizeXero(payload)
            }
        }
    }

    @Nested
    inner class SourceDetection {

        @Test
        fun `detects QuickBooks from TxnDate field`() {
            val payload = """{ "TxnDate": "2026-04-01", "DocNumber": "QB-001" }"""
            assertEquals("quickbooks", InvoiceNormalizer.detectSource(payload))
        }

        @Test
        fun `detects Xero from InvoiceNumber field`() {
            val payload = """{ "InvoiceNumber": "XERO-001", "Contact": {} }"""
            assertEquals("xero", InvoiceNormalizer.detectSource(payload))
        }

        @Test
        fun `returns null for unknown source`() {
            val payload = """{ "unknown": "data" }"""
            assertNull(InvoiceNormalizer.detectSource(payload))
        }
    }
}
