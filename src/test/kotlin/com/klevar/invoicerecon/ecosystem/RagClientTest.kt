package com.klevar.invoicerecon.ecosystem

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.serialization.kotlinx.json.*

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Tests for RagClient -- feature flag behavior, multipart/form-data upload
 * contract matching multi-agent-rag-platform (`POST /api/documents`),
 * response parsing (`id` with legacy `document_id` fallback), and error handling.
 */
class RagClientTest {

    private val baseUrl = "http://rag-platform.test"
    private val apiKey = "test-rag-api-key"

    private fun createMockClient(
        statusCode: HttpStatusCode = HttpStatusCode.Created,
        responseBody: String = """{"id":"doc-123","title":"Invoice INV-003","filename":"invoice-inv-003.md","size":42,"status":"embedded"}""",
        requestValidator: ((HttpRequestData) -> Unit)? = null,
    ): HttpClient {
        return HttpClient(MockEngine) {
            engine {
                addHandler { request ->
                    requestValidator?.invoke(request)
                    respond(
                        content = responseBody,
                        status = statusCode,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
                    )
                }
            }
            install(ContentNegotiation) { json() }
        }
    }

    @Nested
    inner class FeatureFlagDisabled {

        @Test
        fun `uploadDocument returns null when disabled`() = runTest {
            val client = RagClient(
                enabled = false,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = null,
            )

            val result = client.uploadDocument(
                tenantId = UUID.randomUUID(),
                title = "Invoice INV-001",
                content = "# Invoice Summary",
                metadata = buildJsonObject { put("invoice_id", "inv-1") },
            )

            assertNull(result)
        }

        @Test
        fun `uploadDocument with null httpClient returns null`() = runTest {
            val client = RagClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = null,
            )

            val result = client.uploadDocument(
                tenantId = UUID.randomUUID(),
                title = "Invoice INV-002",
                content = "# Invoice Summary",
                metadata = buildJsonObject { put("invoice_id", "inv-2") },
            )

            assertNull(result)
        }

        @Test
        fun `uploadDocument with blank baseUrl returns null`() = runTest {
            val httpClient = createMockClient()
            val client = RagClient(
                enabled = true,
                baseUrl = "   ",
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.uploadDocument(
                tenantId = UUID.randomUUID(),
                title = "Invoice INV-BLANK",
                content = "# Summary",
                metadata = buildJsonObject {},
            )

            assertNull(result)
        }
    }

    @Nested
    inner class FeatureFlagEnabled {

        @Test
        fun `uploadDocument posts multipart form with title query param and auth headers`() = runTest {
            var capturedRequest: HttpRequestData? = null
            val httpClient = createMockClient { request ->
                capturedRequest = request
            }

            val tenantId = UUID.randomUUID()
            val client = RagClient(
                enabled = true,
                baseUrl = "$baseUrl/",
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.uploadDocument(
                tenantId = tenantId,
                title = "Invoice INV-003",
                content = "# Invoice Summary\n\nAmount: $199.99",
                metadata = buildJsonObject { put("invoice_id", "inv-3") },
            )

            assertEquals("doc-123", result)
            assertEquals("$baseUrl/api/documents", capturedRequest?.url?.encodedPath?.let { "${capturedRequest!!.url.protocol.name}://${capturedRequest!!.url.host}$it" })
            assertEquals("Invoice INV-003", capturedRequest?.url?.parameters?.get("title"))
            assertEquals(apiKey, capturedRequest?.headers?.get("X-API-Key"))
            assertEquals(tenantId.toString(), capturedRequest?.headers?.get("X-User-Id"))
            assertEquals(
                ContentType.MultiPart.FormData.contentType,
                capturedRequest?.body?.contentType?.contentType,
            )
        }

        @Test
        fun `uploadDocument sends markdown file part with sanitized md filename`() = runTest {
            var capturedBody = ""
            val httpClient = HttpClient(MockEngine) {
                engine {
                    addHandler { request ->
                        capturedBody = String(request.body.toByteArray(), Charsets.UTF_8)
                        respond(
                            content = """{"id":"doc-456","status":"embedded"}""",
                            status = HttpStatusCode.Created,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                }
                install(ContentNegotiation) { json() }
            }

            val tenantId = UUID.randomUUID()
            val client = RagClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.uploadDocument(
                tenantId = tenantId,
                title = "Invoice INV-004 / Summary!",
                content = "# Markdown content",
                metadata = buildJsonObject { put("vendor", "ACME Corp") },
            )

            assertEquals("doc-456", result)
            assertTrue(
                capturedBody.contains("name=\"file\"") || capturedBody.contains("name=file"),
                "Multipart body should include file field, got:\n$capturedBody",
            )
            assertTrue(
                capturedBody.contains("filename=\"invoice-inv-004-summary.md\""),
                "Filename should be sanitized .md, got:\n$capturedBody",
            )
            assertTrue(
                capturedBody.contains("text/markdown"),
                "File part should use text/markdown content type, got:\n$capturedBody",
            )
            assertTrue(
                capturedBody.contains("# Markdown content"),
                "File part should contain markdown body, got:\n$capturedBody",
            )
        }

        @Test
        fun `uploadDocument returns null on HTTP error`() = runTest {
            val httpClient = createMockClient(
                statusCode = HttpStatusCode.InternalServerError,
                responseBody = """{"error":"upload failed"}""",
            )

            val client = RagClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.uploadDocument(
                tenantId = UUID.randomUUID(),
                title = "Invoice INV-005",
                content = "# Content",
                metadata = buildJsonObject {},
            )

            assertNull(result)
        }

        @Test
        fun `uploadDocument returns null on exception`() = runTest {
            val httpClient = HttpClient(MockEngine) {
                engine {
                    addHandler { throw Exception("Connection reset") }
                }
                install(ContentNegotiation) { json() }
            }

            val client = RagClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.uploadDocument(
                tenantId = UUID.randomUUID(),
                title = "Invoice INV-006",
                content = "# Content",
                metadata = buildJsonObject {},
            )

            assertNull(result)
        }

        @Test
        fun `uploadDocument extracts id from RAG Platform response`() = runTest {
            val httpClient = createMockClient(
                statusCode = HttpStatusCode.Created,
                responseBody = """{"id":"doc-unique-789","status":"embedded"}""",
            )

            val client = RagClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.uploadDocument(
                tenantId = UUID.randomUUID(),
                title = "Invoice INV-007",
                content = "# Summary",
                metadata = buildJsonObject {},
            )

            assertEquals("doc-unique-789", result)
        }

        @Test
        fun `uploadDocument falls back to legacy document_id when id absent`() = runTest {
            val httpClient = createMockClient(
                statusCode = HttpStatusCode.Created,
                responseBody = """{"document_id":"doc-legacy-001","status":"indexed"}""",
            )

            val client = RagClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.uploadDocument(
                tenantId = UUID.randomUUID(),
                title = "Invoice INV-008",
                content = "# Summary",
                metadata = buildJsonObject {},
            )

            assertEquals("doc-legacy-001", result)
        }

        @Test
        fun `toMarkdownFilename handles blank and special-char titles`() {
            assertEquals("document.md", RagClient.toMarkdownFilename("!!!"))
            assertEquals("invoice-2026-01.md", RagClient.toMarkdownFilename("  Invoice #2026/01  "))
        }
    }
}
