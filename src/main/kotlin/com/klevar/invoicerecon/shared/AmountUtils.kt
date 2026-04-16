package com.klevar.invoicerecon.shared

import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Currency

/**
 * Integer cents arithmetic, formatting, and currency validation.
 *
 * All monetary amounts are stored as Long (integer cents):
 *   $199.99 = 19999L
 *
 * NEVER use Double/Float for money. Use these functions for all
 * monetary calculations throughout the codebase.
 */
object AmountUtils {

    /**
     * Converts a dollar string (e.g., "199.99") to integer cents (e.g., 19999L).
     * Rounds half-up when more than 2 decimal places are provided.
     *
     * @throws IllegalArgumentException if the input is empty or not a valid number
     */
    fun toCents(dollarString: String): Long {
        require(dollarString.isNotBlank()) { "Amount string must not be empty" }
        val bd = try {
            BigDecimal(dollarString.trim())
        } catch (e: NumberFormatException) {
            throw IllegalArgumentException("Invalid amount: '$dollarString'", e)
        }
        return bd.setScale(2, RoundingMode.HALF_UP)
            .multiply(BigDecimal(100))
            .toLong()
    }

    /**
     * Converts integer cents (e.g., 19999L) to a formatted dollar string (e.g., "199.99").
     * Always returns exactly 2 decimal places.
     */
    fun fromCents(cents: Long): String {
        return BigDecimal(cents)
            .divide(BigDecimal(100), 2, RoundingMode.HALF_UP)
            .toPlainString()
    }

    /**
     * Adds two cent amounts.
     */
    fun add(a: Long, b: Long): Long = a + b

    /**
     * Subtracts [b] from [a] in cents.
     */
    fun subtract(a: Long, b: Long): Long = a - b

    /**
     * Calculates [percent] of [amountCents], rounding half-up.
     *
     * Example: percentage(10000L, 10.0) = 1000L (10% of $100.00)
     */
    fun percentage(amountCents: Long, percent: Double): Long {
        return BigDecimal(amountCents)
            .multiply(BigDecimal(percent))
            .divide(BigDecimal(100), 0, RoundingMode.HALF_UP)
            .toLong()
    }

    /**
     * Validates that the given string is a valid ISO 4217 currency code.
     * Must be exactly 3 uppercase letters and a recognized currency.
     *
     * Rejects "XXX" (no currency) and other special ISO codes.
     */
    fun isValidCurrency(code: String): Boolean {
        if (code.length != 3) return false
        if (!code.all { it.isUpperCase() && it.isLetter() }) return false
        // Reject special ISO 4217 codes that aren't real currencies
        if (code in setOf("XXX", "XTS", "XBA", "XBB", "XBC", "XBD")) return false
        return try {
            Currency.getInstance(code)
            true
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
