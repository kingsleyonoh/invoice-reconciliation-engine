package com.klevar.invoicerecon.shared

import java.util.Base64

import kotlinx.datetime.Instant
import kotlinx.serialization.Serializable

/**
 * Cursor-based pagination utilities using composite cursor (created_at + id).
 *
 * Cursor format: Base64-encoded string of "ISO8601_timestamp|id"
 * Default page size: 25, maximum: 100
 *
 * Usage with Exposed DSL:
 *   val cursor = call.parameters["cursor"]?.let { Pagination.decodeCursorOrNull(it) }
 *   val pageSize = Pagination.clampPageSize(call.parameters["limit"]?.toIntOrNull())
 *   // Apply to query: WHERE (created_at, id) < (cursor.createdAt, cursor.id)
 *   // ORDER BY created_at DESC, id DESC
 *   // LIMIT pageSize + 1 (to detect hasMore)
 */
object Pagination {

    const val DEFAULT_PAGE_SIZE = 25
    const val MAX_PAGE_SIZE = 100

    private const val CURSOR_SEPARATOR = "|"

    /**
     * Encodes a composite cursor from a timestamp and ID.
     * The cursor is Base64-encoded for URL safety.
     */
    fun encodeCursor(createdAt: Instant, id: String): String {
        val raw = "${createdAt}${CURSOR_SEPARATOR}${id}"
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw.toByteArray())
    }

    /**
     * Decodes a Base64 composite cursor into its components.
     *
     * @throws IllegalArgumentException if the cursor is invalid
     */
    fun decodeCursor(cursor: String): CursorData {
        val raw = try {
            String(Base64.getUrlDecoder().decode(cursor))
        } catch (e: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid cursor encoding: $cursor", e)
        }

        val parts = raw.split(CURSOR_SEPARATOR, limit = 2)
        require(parts.size == 2) { "Invalid cursor format: expected 'timestamp|id'" }

        val timestamp = try {
            Instant.parse(parts[0])
        } catch (e: Exception) {
            throw IllegalArgumentException("Invalid cursor timestamp: ${parts[0]}", e)
        }

        return CursorData(createdAt = timestamp, id = parts[1])
    }

    /**
     * Decodes a cursor, returning null if the input is null, blank, or invalid.
     * Useful for optional cursor parameters in route handlers.
     */
    fun decodeCursorOrNull(cursor: String?): CursorData? {
        if (cursor.isNullOrBlank()) return null
        return try {
            decodeCursor(cursor)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Clamps a requested page size to valid bounds.
     * Returns [DEFAULT_PAGE_SIZE] for null, zero, or negative values.
     * Caps at [MAX_PAGE_SIZE].
     */
    fun clampPageSize(requested: Int?): Int {
        if (requested == null || requested <= 0) return DEFAULT_PAGE_SIZE
        return requested.coerceAtMost(MAX_PAGE_SIZE)
    }
}

/**
 * Decoded cursor components for use in Exposed DSL queries.
 */
data class CursorData(
    val createdAt: Instant,
    val id: String,
)

/**
 * Paginated result container.
 *
 * @param T The type of items in the page
 * @property items The items on this page
 * @property nextCursor Base64-encoded cursor for the next page, or null if no more pages
 * @property hasMore Whether there are more items beyond this page
 */
@Serializable
data class PageResult<T>(
    val items: List<T>,
    val nextCursor: String?,
    val hasMore: Boolean,
)
