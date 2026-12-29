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
 * Tests for WorkflowClient -- feature flag behavior, HTTP request
 * construction, execution_id extraction, and error handling.
 */
class WorkflowClientTest {

    private val baseUrl = "http://workflow-engine.test"
    private val apiKey = "test-workflow-api-key"

    private fun createMockClient(
        statusCode: HttpStatusCode = HttpStatusCode.OK,
        responseBody: String = """{"execution_id":"exec-123"}""",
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
        fun `triggerWorkflow returns null when disabled`() = runTest {
            val client = WorkflowClient(
                enabled = false,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = null,
            )

            val result = client.triggerWorkflow(
                workflowId = "wf-approval",
                payload = buildJsonObject { put("invoice_id", "inv-1") },
            )

            assertNull(result)
        }

        @Test
        fun `triggerWorkflow with null httpClient returns null`() = runTest {
            val client = WorkflowClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = null,
            )

            val result = client.triggerWorkflow(
                workflowId = "wf-escalation",
                payload = buildJsonObject { put("invoice_id", "inv-2") },
            )

            assertNull(result)
        }
    }

    @Nested
    inner class FeatureFlagEnabled {

        @Test
        fun `triggerWorkflow posts to correct URL with workflow id`() = runTest {
            var capturedRequest: HttpRequestData? = null
            val httpClient = createMockClient { request ->
                capturedRequest = request
            }

            val client = WorkflowClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.triggerWorkflow(
                workflowId = "wf-standard-approval",
                payload = buildJsonObject { put("invoice_id", "inv-1") },
            )

            assertEquals("exec-123", result)
            assertEquals(
                "$baseUrl/api/workflows/wf-standard-approval/execute",
                capturedRequest?.url.toString(),
            )
            assertEquals(apiKey, capturedRequest?.headers?.get("X-API-Key"))
        }

        @Test
        fun `triggerWorkflow returns execution_id from response`() = runTest {
            val httpClient = createMockClient(
                responseBody = """{"execution_id":"exec-456","status":"running"}""",
            )

            val client = WorkflowClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.triggerWorkflow(
                workflowId = "wf-escalation",
                payload = buildJsonObject { put("invoice_id", "inv-3") },
            )

            assertEquals("exec-456", result)
        }

        @Test
        fun `triggerWorkflow returns null on HTTP error`() = runTest {
            val httpClient = createMockClient(
                statusCode = HttpStatusCode.ServiceUnavailable,
                responseBody = """{"error":"service down"}""",
            )

            val client = WorkflowClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.triggerWorkflow(
                workflowId = "wf-approval",
                payload = buildJsonObject { put("invoice_id", "inv-4") },
            )

            assertNull(result)
        }

        @Test
        fun `triggerWorkflow returns null on exception`() = runTest {
            val httpClient = HttpClient(MockEngine) {
                engine {
                    addHandler { throw Exception("Network timeout") }
                }
                install(ContentNegotiation) { json() }
            }

            val client = WorkflowClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.triggerWorkflow(
                workflowId = "wf-approval",
                payload = buildJsonObject { put("invoice_id", "inv-5") },
            )

            assertNull(result)
        }

        @Test
        fun `triggerWorkflow includes payload in request body`() = runTest {
            var capturedBody: String? = null
            val httpClient = HttpClient(MockEngine) {
                engine {
                    addHandler { request ->
                        capturedBody = String(request.body.toByteArray())
                        respond(
                            content = """{"execution_id":"exec-789"}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                }
                install(ContentNegotiation) { json() }
            }

            val client = WorkflowClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            client.triggerWorkflow(
                workflowId = "wf-approval",
                payload = buildJsonObject {
                    put("invoice_id", "inv-special")
                    put("tenant_id", "tenant-1")
                },
            )

            assertTrue(capturedBody!!.contains("inv-special"))
            assertTrue(capturedBody!!.contains("tenant-1"))
        }

        @Test
        fun `triggerWorkflow rejects unsafe workflowId values`() = runTest {
            var requestCount = 0
            val httpClient = createMockClient { requestCount++ }
            val client = WorkflowClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )
            val payload = buildJsonObject { put("invoice_id", "inv-1") }
            val unsafeIds = listOf(
                "",
                "   ",
                ".",
                "..",
                "../other",
                "foo..bar",
                "wf/sub",
                "wf\\sub",
                "wf with space",
                "wf\nnewline",
                "wf\u0000null",
                "-leading-dash",
                "a".repeat(129),
            )

            for (badId in unsafeIds) {
                assertNull(
                    client.triggerWorkflow(badId, payload),
                    "Expected workflowId '$badId' to be rejected",
                )
            }
            assertEquals(0, requestCount, "No HTTP requests should be sent for invalid workflowId values")
        }

        @Test
        fun `triggerWorkflow returns null when execution_id is JSON null`() = runTest {
            val httpClient = createMockClient(
                responseBody = """{"execution_id":null,"status":"running"}""",
            )
            val client = WorkflowClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.triggerWorkflow(
                workflowId = "wf-null-id",
                payload = buildJsonObject { put("invoice_id", "inv-null") },
            )

            assertNull(result)
        }

        @Test
        fun `triggerWorkflow treats 3xx redirect response as error`() = runTest {
            val httpClient = createMockClient(
                statusCode = HttpStatusCode.Found,
                responseBody = "",
            )
            val client = WorkflowClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.triggerWorkflow(
                workflowId = "wf-redirect",
                payload = buildJsonObject { put("invoice_id", "inv-302") },
            )

            assertNull(result)
        }

        @Test
        fun `triggerWorkflow rejects invalid and credentialed baseUrl`() = runTest {
            var requestCount = 0
            val httpClient = createMockClient { requestCount++ }
            val payload = buildJsonObject { put("invoice_id", "inv-url") }
            val badUrls = listOf(
                "",
                "   ",
                "ftp://workflow.test",
                "http://user:secret@workflow.test",
                "https://@workflow.test",
                "http:///no-host",
            )

            for (badUrl in badUrls) {
                val client = WorkflowClient(
                    enabled = true,
                    baseUrl = badUrl,
                    apiKey = apiKey,
                    httpClient = httpClient,
                )
                assertNull(client.triggerWorkflow("wf-ok", payload), "Expected baseUrl '$badUrl' to fail")
            }
            assertEquals(0, requestCount)
        }
    }
}
