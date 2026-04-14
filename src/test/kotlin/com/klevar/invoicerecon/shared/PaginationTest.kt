package com.klevar.invoicerecon.shared

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

import kotlinx.datetime.Instant

/**
 * Tests for Pagination — cursor-based pagination with composite cursor (created_at + id).
 * Default page size 25, max 100. Cursor encoded as Base64.
 */
class PaginationTest {

    @Nested
    inner class CursorEncodeDecode {

        @Test
        fun `encode and decode cursor roundtrip`() {
            val timestamp = Instant.parse("2026-01-15T10:30:00Z")
            val id = "550e8400-e29b-41d4-a716-446655440000"

            val encoded = Pagination.encodeCursor(timestamp, id)
            val decoded = Pagination.decodeCursor(encoded)

            assertEquals(timestamp, decoded.createdAt)
            assertEquals(id, decoded.id)
        }

        @Test
        fun `encoded cursor is non-empty string`() {
            val cursor = Pagination.encodeCursor(
                Instant.parse("2026-01-01T00:00:00Z"),
                "some-id"
            )
            assertTrue(cursor.isNotEmpty())
        }

        @Test
        fun `decode null cursor returns null`() {
            assertNull(Pagination.decodeCursorOrNull(null))
        }

        @Test
        fun `decode empty string returns null`() {
            assertNull(Pagination.decodeCursorOrNull(""))
        }

        @Test
        fun `decode invalid base64 throws`() {
            assertThrows<IllegalArgumentException> {
                Pagination.decodeCursor("not-valid-cursor!!!")
            }
        }

        @Test
        fun `decode malformed cursor content throws`() {
            // Valid base64 but not a valid cursor format
            val badCursor = java.util.Base64.getEncoder().encodeToString("garbage".toByteArray())
            assertThrows<IllegalArgumentException> {
                Pagination.decodeCursor(badCursor)
            }
        }
    }

    @Nested
    inner class PageSize {

        @Test
        fun `default page size is 25`() {
            assertEquals(25, Pagination.DEFAULT_PAGE_SIZE)
        }

        @Test
        fun `max page size is 100`() {
            assertEquals(100, Pagination.MAX_PAGE_SIZE)
        }

        @Test
        fun `clamp returns requested size when valid`() {
            assertEquals(50, Pagination.clampPageSize(50))
        }

        @Test
        fun `clamp returns default for null`() {
            assertEquals(25, Pagination.clampPageSize(null))
        }

        @Test
        fun `clamp returns default for zero`() {
            assertEquals(25, Pagination.clampPageSize(0))
        }

        @Test
        fun `clamp returns default for negative`() {
            assertEquals(25, Pagination.clampPageSize(-1))
        }

        @Test
        fun `clamp caps at max page size`() {
            assertEquals(100, Pagination.clampPageSize(200))
        }

        @Test
        fun `clamp returns exact max`() {
            assertEquals(100, Pagination.clampPageSize(100))
        }

        @Test
        fun `clamp returns 1 for size 1`() {
            assertEquals(1, Pagination.clampPageSize(1))
        }
    }

    @Nested
    inner class PageResult {

        @Test
        fun `construct page result with items`() {
            val result = PageResult(
                items = listOf("a", "b", "c"),
                nextCursor = "somecursor",
                hasMore = true
            )
            assertEquals(3, result.items.size)
            assertEquals("somecursor", result.nextCursor)
            assertTrue(result.hasMore)
        }

        @Test
        fun `construct empty page result`() {
            val result = PageResult<String>(
                items = emptyList(),
                nextCursor = null,
                hasMore = false
            )
            assertTrue(result.items.isEmpty())
            assertNull(result.nextCursor)
            assertFalse(result.hasMore)
        }

        @Test
        fun `last page has no next cursor`() {
            val result = PageResult(
                items = listOf("a"),
                nextCursor = null,
                hasMore = false
            )
            assertNull(result.nextCursor)
            assertFalse(result.hasMore)
        }
    }

    @Nested
    inner class CursorData {

        @Test
        fun `cursor data holds timestamp and id`() {
            val ts = Instant.parse("2026-06-01T12:00:00Z")
            val cursor = CursorData(createdAt = ts, id = "test-id")
            assertEquals(ts, cursor.createdAt)
            assertEquals("test-id", cursor.id)
        }
    }
}
