package com.klevar.invoicerecon.shared

import kotlin.math.max
import kotlin.math.min

/**
 * String similarity algorithms for vendor name matching and PO description comparison.
 *
 * - Jaro-Winkler distance: 0.0 (no match) to 1.0 (exact match), with prefix boost
 * - Levenshtein distance: edit distance count (insertions, deletions, substitutions)
 * - Normalized Levenshtein: 0.0 (completely different) to 1.0 (identical)
 *
 * All comparisons are case-insensitive.
 */
object FuzzyText {

    /**
     * Computes the Jaro-Winkler similarity between two strings.
     * Returns a score between 0.0 (no similarity) and 1.0 (identical).
     *
     * Case-insensitive. Empty strings: both empty = 1.0, one empty = 0.0.
     *
     * The Winkler modification boosts the score for strings that share a
     * common prefix (up to 4 characters), making it well-suited for comparing
     * names where the beginning tends to match.
     */
    fun jaroWinkler(s1: String, s2: String): Double {
        val a = s1.lowercase()
        val b = s2.lowercase()

        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0

        val jaro = jaroDistance(a, b)

        // Winkler prefix boost: up to 4 matching prefix characters
        val prefixLength = min(4, min(a.length, b.length))
        var commonPrefix = 0
        for (i in 0 until prefixLength) {
            if (a[i] == b[i]) commonPrefix++ else break
        }

        // Standard Winkler scaling factor p = 0.1
        return jaro + (commonPrefix * 0.1 * (1.0 - jaro))
    }

    /**
     * Computes the Levenshtein (edit) distance between two strings.
     * Returns the minimum number of single-character insertions, deletions,
     * or substitutions needed to transform one string into the other.
     *
     * Case-insensitive. Empty strings: both empty = 0, one empty = length of other.
     */
    fun levenshtein(s1: String, s2: String): Int {
        val a = s1.lowercase()
        val b = s2.lowercase()

        if (a == b) return 0
        if (a.isEmpty()) return b.length
        if (b.isEmpty()) return a.length

        // Use two-row DP for space efficiency
        var prev = IntArray(b.length + 1) { it }
        var curr = IntArray(b.length + 1)

        for (i in 1..a.length) {
            curr[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                curr[j] = minOf(
                    prev[j] + 1,       // deletion
                    curr[j - 1] + 1,   // insertion
                    prev[j - 1] + cost  // substitution
                )
            }
            val tmp = prev
            prev = curr
            curr = tmp
        }

        return prev[b.length]
    }

    /**
     * Computes the normalized Levenshtein similarity between two strings.
     * Returns a score between 0.0 (completely different) and 1.0 (identical).
     *
     * Calculated as: 1.0 - (levenshteinDistance / maxLength)
     * Case-insensitive. Both empty = 1.0, one empty = 0.0.
     */
    fun normalizedLevenshtein(s1: String, s2: String): Double {
        if (s1.isEmpty() && s2.isEmpty()) return 1.0
        val maxLen = max(s1.length, s2.length)
        if (maxLen == 0) return 1.0
        return 1.0 - (levenshtein(s1, s2).toDouble() / maxLen)
    }

    /**
     * Computes the Jaro distance (without Winkler modification).
     * Internal helper for jaroWinkler().
     */
    private fun jaroDistance(a: String, b: String): Double {
        val matchWindow = max(a.length, b.length) / 2 - 1

        val aMatched = BooleanArray(a.length)
        val bMatched = BooleanArray(b.length)

        var matches = 0
        var transpositions = 0

        // Find matching characters
        for (i in a.indices) {
            val start = max(0, i - matchWindow)
            val end = min(i + matchWindow + 1, b.length)
            for (j in start until end) {
                if (bMatched[j] || a[i] != b[j]) continue
                aMatched[i] = true
                bMatched[j] = true
                matches++
                break
            }
        }

        if (matches == 0) return 0.0

        // Count transpositions
        var k = 0
        for (i in a.indices) {
            if (!aMatched[i]) continue
            while (!bMatched[k]) k++
            if (a[i] != b[k]) transpositions++
            k++
        }

        return (matches.toDouble() / a.length +
            matches.toDouble() / b.length +
            (matches - transpositions / 2.0) / matches) / 3.0
    }
}
