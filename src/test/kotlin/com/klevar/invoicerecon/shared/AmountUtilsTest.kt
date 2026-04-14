package com.klevar.invoicerecon.shared

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Tests for AmountUtils — integer cents arithmetic, formatting, and currency validation.
 * All monetary amounts are stored as Long (integer cents). No floating-point for money.
 */
class AmountUtilsTest {

    @Nested
    inner class ToCents {

        @Test
        fun `converts dollar string to cents`() {
            assertEquals(19999L, AmountUtils.toCents("199.99"))
        }

        @Test
        fun `converts zero to zero cents`() {
            assertEquals(0L, AmountUtils.toCents("0"))
        }

        @Test
        fun `converts zero with decimals to zero cents`() {
            assertEquals(0L, AmountUtils.toCents("0.00"))
        }

        @Test
        fun `converts one cent`() {
            assertEquals(1L, AmountUtils.toCents("0.01"))
        }

        @Test
        fun `converts whole dollar amount without decimals`() {
            assertEquals(10000L, AmountUtils.toCents("100"))
        }

        @Test
        fun `converts whole dollar with one decimal place`() {
            assertEquals(1050L, AmountUtils.toCents("10.5"))
        }

        @Test
        fun `converts negative amount`() {
            assertEquals(-5099L, AmountUtils.toCents("-50.99"))
        }

        @Test
        fun `converts large amount`() {
            assertEquals(99999999L, AmountUtils.toCents("999999.99"))
        }

        @Test
        fun `throws on empty string`() {
            assertThrows<IllegalArgumentException> {
                AmountUtils.toCents("")
            }
        }

        @Test
        fun `throws on letters`() {
            assertThrows<IllegalArgumentException> {
                AmountUtils.toCents("abc")
            }
        }

        @Test
        fun `throws on multiple decimal points`() {
            assertThrows<IllegalArgumentException> {
                AmountUtils.toCents("1.2.3")
            }
        }

        @Test
        fun `rounds half-up when more than 2 decimal places`() {
            // 10.555 → should round to 10.56 → 1056 cents
            assertEquals(1056L, AmountUtils.toCents("10.555"))
        }

        @Test
        fun `rounds half-up for 10_005 fractional`() {
            // 100.005 → 100.01 → 10001 cents
            assertEquals(10001L, AmountUtils.toCents("100.005"))
        }
    }

    @Nested
    inner class FromCents {

        @Test
        fun `formats cents to dollar string`() {
            assertEquals("199.99", AmountUtils.fromCents(19999L))
        }

        @Test
        fun `formats zero cents`() {
            assertEquals("0.00", AmountUtils.fromCents(0L))
        }

        @Test
        fun `formats one cent`() {
            assertEquals("0.01", AmountUtils.fromCents(1L))
        }

        @Test
        fun `formats negative cents`() {
            assertEquals("-50.99", AmountUtils.fromCents(-5099L))
        }

        @Test
        fun `formats whole dollar`() {
            assertEquals("100.00", AmountUtils.fromCents(10000L))
        }

        @Test
        fun `formats ten cents`() {
            assertEquals("0.10", AmountUtils.fromCents(10L))
        }

        @Test
        fun `formats large amount`() {
            assertEquals("999999.99", AmountUtils.fromCents(99999999L))
        }
    }

    @Nested
    inner class AddAndSubtract {

        @Test
        fun `adds two cent amounts`() {
            assertEquals(30000L, AmountUtils.add(10000L, 20000L))
        }

        @Test
        fun `adds with negative`() {
            assertEquals(-5000L, AmountUtils.add(5000L, -10000L))
        }

        @Test
        fun `subtracts cent amounts`() {
            assertEquals(5000L, AmountUtils.subtract(15000L, 10000L))
        }

        @Test
        fun `subtract produces negative result`() {
            assertEquals(-5000L, AmountUtils.subtract(10000L, 15000L))
        }

        @Test
        fun `adds zero`() {
            assertEquals(10000L, AmountUtils.add(10000L, 0L))
        }
    }

    @Nested
    inner class Percentage {

        @Test
        fun `calculates 10 percent of amount`() {
            assertEquals(1000L, AmountUtils.percentage(10000L, 10.0))
        }

        @Test
        fun `calculates 50 percent`() {
            assertEquals(5000L, AmountUtils.percentage(10000L, 50.0))
        }

        @Test
        fun `calculates 100 percent`() {
            assertEquals(10000L, AmountUtils.percentage(10000L, 100.0))
        }

        @Test
        fun `calculates 0 percent`() {
            assertEquals(0L, AmountUtils.percentage(10000L, 0.0))
        }

        @Test
        fun `rounds half-up for fractional cents`() {
            // 33.33% of 100 cents = 33.33 → rounds to 33
            assertEquals(33L, AmountUtils.percentage(100L, 33.33))
        }

        @Test
        fun `rounds half-up at exact half`() {
            // 50% of 1 cent = 0.5 → rounds to 1
            assertEquals(1L, AmountUtils.percentage(1L, 50.0))
        }

        @Test
        fun `percentage of zero is zero`() {
            assertEquals(0L, AmountUtils.percentage(0L, 50.0))
        }

        @Test
        fun `negative percentage`() {
            assertEquals(-1000L, AmountUtils.percentage(10000L, -10.0))
        }
    }

    @Nested
    inner class CurrencyValidation {

        @Test
        fun `USD is valid`() {
            assertTrue(AmountUtils.isValidCurrency("USD"))
        }

        @Test
        fun `EUR is valid`() {
            assertTrue(AmountUtils.isValidCurrency("EUR"))
        }

        @Test
        fun `GBP is valid`() {
            assertTrue(AmountUtils.isValidCurrency("GBP"))
        }

        @Test
        fun `JPY is valid`() {
            assertTrue(AmountUtils.isValidCurrency("JPY"))
        }

        @Test
        fun `lowercase is invalid`() {
            assertFalse(AmountUtils.isValidCurrency("usd"))
        }

        @Test
        fun `two letter code is invalid`() {
            assertFalse(AmountUtils.isValidCurrency("US"))
        }

        @Test
        fun `four letter code is invalid`() {
            assertFalse(AmountUtils.isValidCurrency("USDD"))
        }

        @Test
        fun `empty string is invalid`() {
            assertFalse(AmountUtils.isValidCurrency(""))
        }

        @Test
        fun `numeric code is invalid`() {
            assertFalse(AmountUtils.isValidCurrency("123"))
        }

        @Test
        fun `XXX is invalid non-standard code`() {
            // XXX is technically ISO 4217 for "no currency" but we treat it as invalid
            // for business use
            assertFalse(AmountUtils.isValidCurrency("XXX"))
        }
    }

    @Nested
    inner class RoundTrip {

        @Test
        fun `toCents then fromCents preserves value`() {
            val original = "199.99"
            assertEquals(original, AmountUtils.fromCents(AmountUtils.toCents(original)))
        }

        @Test
        fun `zero round trip`() {
            assertEquals("0.00", AmountUtils.fromCents(AmountUtils.toCents("0")))
        }

        @Test
        fun `negative round trip`() {
            val original = "-42.50"
            assertEquals(original, AmountUtils.fromCents(AmountUtils.toCents(original)))
        }
    }
}
