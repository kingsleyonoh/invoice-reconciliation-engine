package com.klevar.invoicerecon.shared

import kotlin.test.assertEquals
import kotlin.test.assertTrue

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Tests for FuzzyText — Jaro-Winkler and Levenshtein string similarity algorithms.
 * Used by the matching engine for vendor name matching and PO description comparison.
 */
class FuzzyTextTest {

    @Nested
    inner class JaroWinkler {

        @Test
        fun `identical strings return 1_0`() {
            assertEquals(1.0, FuzzyText.jaroWinkler("hello", "hello"), 0.001)
        }

        @Test
        fun `empty strings return 1_0`() {
            assertEquals(1.0, FuzzyText.jaroWinkler("", ""), 0.001)
        }

        @Test
        fun `one empty string returns 0_0`() {
            assertEquals(0.0, FuzzyText.jaroWinkler("hello", ""), 0.001)
        }

        @Test
        fun `other empty string returns 0_0`() {
            assertEquals(0.0, FuzzyText.jaroWinkler("", "hello"), 0.001)
        }

        @Test
        fun `completely different strings return low score`() {
            val score = FuzzyText.jaroWinkler("abc", "xyz")
            assertTrue(score < 0.5, "Expected low score for different strings, got $score")
        }

        @Test
        fun `similar vendor names return high score`() {
            val score = FuzzyText.jaroWinkler("ACME Corp", "Acme Corporation")
            assertTrue(score > 0.80, "Expected high similarity for vendor names, got $score")
        }

        @Test
        fun `case insensitive comparison`() {
            val score = FuzzyText.jaroWinkler("HELLO WORLD", "hello world")
            assertEquals(1.0, score, 0.001)
        }

        @Test
        fun `slightly different strings score above 0_9`() {
            val score = FuzzyText.jaroWinkler("martha", "marhta")
            assertTrue(score > 0.9, "Expected high similarity for transposition, got $score")
        }

        @Test
        fun `score is between 0 and 1`() {
            val score = FuzzyText.jaroWinkler("test", "testing")
            assertTrue(score in 0.0..1.0, "Score should be between 0 and 1, got $score")
        }

        @Test
        fun `single character strings`() {
            assertEquals(1.0, FuzzyText.jaroWinkler("a", "a"), 0.001)
        }

        @Test
        fun `different single character strings`() {
            assertEquals(0.0, FuzzyText.jaroWinkler("a", "b"), 0.001)
        }

        @Test
        fun `prefix match gives winkler boost`() {
            // Jaro-Winkler boosts strings with matching prefixes
            val jw = FuzzyText.jaroWinkler("DWAYNE", "DUANE")
            assertTrue(jw > 0.8, "Winkler boost should produce high score, got $jw")
        }
    }

    @Nested
    inner class LevenshteinDistance {

        @Test
        fun `identical strings return distance 0`() {
            assertEquals(0, FuzzyText.levenshtein("hello", "hello"))
        }

        @Test
        fun `empty strings return distance 0`() {
            assertEquals(0, FuzzyText.levenshtein("", ""))
        }

        @Test
        fun `one empty string returns length of other`() {
            assertEquals(5, FuzzyText.levenshtein("hello", ""))
        }

        @Test
        fun `other empty string returns length of first`() {
            assertEquals(5, FuzzyText.levenshtein("", "hello"))
        }

        @Test
        fun `kitten to sitting is 3`() {
            assertEquals(3, FuzzyText.levenshtein("kitten", "sitting"))
        }

        @Test
        fun `single insertion`() {
            assertEquals(1, FuzzyText.levenshtein("cat", "cats"))
        }

        @Test
        fun `single deletion`() {
            assertEquals(1, FuzzyText.levenshtein("cats", "cat"))
        }

        @Test
        fun `single substitution`() {
            assertEquals(1, FuzzyText.levenshtein("cat", "car"))
        }

        @Test
        fun `case insensitive comparison`() {
            assertEquals(0, FuzzyText.levenshtein("Hello", "hello"))
        }

        @Test
        fun `completely different strings`() {
            assertEquals(3, FuzzyText.levenshtein("abc", "xyz"))
        }
    }

    @Nested
    inner class NormalizedLevenshtein {

        @Test
        fun `identical strings return 1_0`() {
            assertEquals(1.0, FuzzyText.normalizedLevenshtein("hello", "hello"), 0.001)
        }

        @Test
        fun `empty strings return 1_0`() {
            assertEquals(1.0, FuzzyText.normalizedLevenshtein("", ""), 0.001)
        }

        @Test
        fun `one empty string returns 0_0`() {
            assertEquals(0.0, FuzzyText.normalizedLevenshtein("hello", ""), 0.001)
        }

        @Test
        fun `completely different strings return low score`() {
            val score = FuzzyText.normalizedLevenshtein("abc", "xyz")
            assertEquals(0.0, score, 0.001)
        }

        @Test
        fun `partially similar strings return medium score`() {
            // "kitten" → "sitting": distance 3, max length 7 → 1 - 3/7 ≈ 0.571
            val score = FuzzyText.normalizedLevenshtein("kitten", "sitting")
            assertTrue(score > 0.5 && score < 0.7, "Expected ~0.57, got $score")
        }

        @Test
        fun `score is between 0 and 1`() {
            val score = FuzzyText.normalizedLevenshtein("test", "testing")
            assertTrue(score in 0.0..1.0, "Score should be 0-1, got $score")
        }

        @Test
        fun `case insensitive`() {
            assertEquals(1.0, FuzzyText.normalizedLevenshtein("HELLO", "hello"), 0.001)
        }
    }
}
