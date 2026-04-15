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
import io.ktor.serialization.kotlinx.json.*

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Tests for RagClient -- feature flag behavior, document upload,
 * HTTP request construction, and error handling.
 */
class RagClientTest {

    private val baseUrl = "http://rag-platform.test"
    private val apiKey = "test-rag-api-key"

    private fun createMockClient(
        statusCode: HttpStatusCode = HttpStatusCode.Created,
        responseBody: String = """{"document_id":"doc-123"}""",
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
    }

    @Nested
    inner class FeatureFlagEnabled {

        @Test
        fun `uploadDocument posts to correct URL with correct headers`() = runTest {
            var capturedRequest: HttpRequestData? = null
            val httpClient = createMockClient { request ->
                capturedRequest = request
            }

            val client = RagClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.uploadDocument(
                tenantId = UUID.randomUUID(),
                title = "Invoice INV-003",
                content = "# Invoice Summary\n\nAmount: $199.99",
                metadata = buildJsonObject { put("invoice_id", "inv-3") },
            )

            assertEquals("doc-123", result)
            assertEquals("$baseUrl/api/documents", capturedRequest?.url.toString())
            assertEquals(apiKey, capturedRequest?.headers?.get("X-API-Key"))
        }

        @Test
        fun `uploadDocument includes all fields in request body`() = runTest {
            var capturedBody: String? = null
            val httpClient = HttpClient(MockEngine) {
                engine {
                    addHandler { request ->
                        capturedBody = String(request.body.toByteArray())
                        respond(
                            content = """{"document_id":"doc-456"}""",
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

            client.uploadDocument(
                tenantId = tenantId,
                title = "Invoice INV-004",
                content = "# Markdown content",
                metadata = buildJsonObject { put("vendor", "ACME Corp") },
            )

            assertTrue(capturedBody!!.contains("Invoice INV-004"))
            assertTrue(capturedBody!!.contains("Markdown content"))
            assertTrue(capturedBody!!.contains(tenantId.toString()))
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
        fun `uploadDocument extracts document_id from response`() = runTest {
            val httpClient = createMockClient(
                statusCode = HttpStatusCode.Created,
                responseBody = """{"document_id":"doc-unique-789","status":"indexed"}""",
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
    }
}
