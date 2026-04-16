package com.klevar.invoicerecon.ecosystem

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Tests for NotificationClient -- feature flag behavior, HTTP request
 * construction, error handling, and event payloads.
 */
class NotificationClientTest {

    private val baseUrl = "http://notification-hub.test"
    private val apiKey = "test-notification-api-key"

    private fun createMockClient(
        statusCode: HttpStatusCode = HttpStatusCode.OK,
        responseBody: String = """{"status":"ok"}""",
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
        fun `sendEvent returns false when disabled`() = runTest {
            val client = NotificationClient(
                enabled = false,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = null,
            )

            val result = client.sendEvent(
                eventType = "invoice.auto_approved",
                tenantId = UUID.randomUUID(),
                payload = buildJsonObject { put("invoice_id", "abc") },
            )

            assertFalse(result)
        }

        @Test
        fun `sendEvent with null httpClient returns false`() = runTest {
            val client = NotificationClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = null,
            )

            val result = client.sendEvent(
                eventType = "invoice.overdue",
                tenantId = UUID.randomUUID(),
                payload = buildJsonObject { put("test", "data") },
            )

            assertFalse(result)
        }
    }

    @Nested
    inner class FeatureFlagEnabled {

        @Test
        fun `sendEvent posts to correct URL with correct headers`() = runTest {
            var capturedRequest: HttpRequestData? = null
            val httpClient = createMockClient { request ->
                capturedRequest = request
            }

            val client = NotificationClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.sendEvent(
                eventType = "invoice.approval_requested",
                tenantId = UUID.randomUUID(),
                payload = buildJsonObject { put("invoice_id", "test-123") },
            )

            assertTrue(result)
            assertEquals("$baseUrl/api/events", capturedRequest?.url.toString())
            assertEquals(apiKey, capturedRequest?.headers?.get("X-API-Key"))
            assertTrue(
                capturedRequest?.body?.contentType?.toString()?.contains("application/json") == true
                    || capturedRequest?.headers?.get(HttpHeaders.ContentType)?.contains("application/json") == true,
                "Content-Type should include application/json",
            )
        }

        @Test
        fun `sendEvent includes eventType and tenantId in body`() = runTest {
            var capturedBody: String? = null
            val httpClient = HttpClient(MockEngine) {
                engine {
                    addHandler { request ->
                        capturedBody = String(request.body.toByteArray())
                        respond(
                            content = """{"status":"ok"}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                }
                install(ContentNegotiation) { json() }
            }

            val tenantId = UUID.randomUUID()
            val client = NotificationClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            client.sendEvent(
                eventType = "invoice.discrepancy.detected",
                tenantId = tenantId,
                payload = buildJsonObject { put("severity", "critical") },
            )

            assertTrue(capturedBody!!.contains("invoice.discrepancy.detected"))
            assertTrue(capturedBody!!.contains(tenantId.toString()))
        }

        @Test
        fun `sendEvent returns false on HTTP error`() = runTest {
            val httpClient = createMockClient(
                statusCode = HttpStatusCode.InternalServerError,
                responseBody = """{"error":"server error"}""",
            )

            val client = NotificationClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.sendEvent(
                eventType = "invoice.overdue",
                tenantId = UUID.randomUUID(),
                payload = buildJsonObject { put("test", "data") },
            )

            assertFalse(result)
        }

        @Test
        fun `sendEvent returns false on exception`() = runTest {
            val httpClient = HttpClient(MockEngine) {
                engine {
                    addHandler { throw Exception("Connection refused") }
                }
                install(ContentNegotiation) { json() }
            }

            val client = NotificationClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.sendEvent(
                eventType = "invoice.match_run_failed",
                tenantId = UUID.randomUUID(),
                payload = buildJsonObject { put("run_id", "run-1") },
            )

            assertFalse(result)
        }

        @Test
        fun `sendEvent returns true on 2xx success`() = runTest {
            val httpClient = createMockClient(
                statusCode = HttpStatusCode.Created,
                responseBody = """{"id":"event-1"}""",
            )

            val client = NotificationClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.sendEvent(
                eventType = "invoice.high_discrepancy_rate",
                tenantId = UUID.randomUUID(),
                payload = buildJsonObject { put("rate", "0.45") },
            )

            assertTrue(result)
        }
    }
}
