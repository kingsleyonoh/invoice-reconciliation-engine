package com.klevar.invoicerecon.shared

import java.io.ByteArrayInputStream

import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull

import org.junit.jupiter.api.Test

/**
 * Tests for streaming upload limit helper [readBytesLimited].
 */
class UploadLimitsTest {

    @Test
    fun `readBytesLimited returns bytes when within limit`() {
        val data = "hello,invoice".toByteArray(Charsets.UTF_8)
        val result = ByteArrayInputStream(data).readBytesLimited(data.size.toLong())
        assertContentEquals(data, result)
    }

    @Test
    fun `readBytesLimited returns empty array for empty stream`() {
        val result = ByteArrayInputStream(ByteArray(0)).readBytesLimited(10L)
        assertEquals(0, result?.size)
    }

    @Test
    fun `readBytesLimited returns null when stream exceeds limit`() {
        val data = ByteArray(1024) { 'a'.code.toByte() }
        val result = ByteArrayInputStream(data).readBytesLimited(1023L)
        assertNull(result)
    }
}
