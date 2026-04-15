package com.klevar.invoicerecon.ecosystem

import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertEquals

import io.ktor.client.*
import io.ktor.client.engine.mock.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.*

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Tests for ReconClient -- feature flag behavior, batch ingestion,
 * HTTP request construction, and error handling.
 */
class ReconClientTest {

    private val baseUrl = "http://recon-engine.test"
    private val apiKey = "test-recon-api-key"

    private fun createMockClient(
        statusCode: HttpStatusCode = HttpStatusCode.OK,
        responseBody: String = """{"ingested":2}""",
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
        fun `ingestBatch returns false when disabled`() = runTest {
            val client = ReconClient(
                enabled = false,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = null,
            )

            val transactions = buildJsonArray {
                add(buildJsonObject {
                    put("type", "credit")
                    put("amount_cents", 10000)
                })
            }

            val result = client.ingestBatch(transactions)
            assertFalse(result)
        }

        @Test
        fun `ingestBatch with null httpClient returns false`() = runTest {
            val client = ReconClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = null,
            )

            val result = client.ingestBatch(buildJsonArray {})
            assertFalse(result)
        }
    }

    @Nested
    inner class FeatureFlagEnabled {

        @Test
        fun `ingestBatch posts to correct URL with correct headers`() = runTest {
            var capturedRequest: HttpRequestData? = null
            val httpClient = createMockClient { request ->
                capturedRequest = request
            }

            val client = ReconClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val transactions = buildJsonArray {
                add(buildJsonObject {
                    put("type", "credit")
                    put("amount_cents", 5000)
                })
            }

            val result = client.ingestBatch(transactions)

            assertTrue(result)
            assertEquals(
                "$baseUrl/api/v1/transactions/ingest/batch",
                capturedRequest?.url.toString(),
            )
            assertEquals(apiKey, capturedRequest?.headers?.get("X-API-Key"))
        }

        @Test
        fun `ingestBatch includes transactions in request body`() = runTest {
            var capturedBody: String? = null
            val httpClient = HttpClient(MockEngine) {
                engine {
                    addHandler { request ->
                        capturedBody = String(request.body.toByteArray())
                        respond(
                            content = """{"ingested":1}""",
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    }
                }
                install(ContentNegotiation) { json() }
            }

            val client = ReconClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val transactions = buildJsonArray {
                add(buildJsonObject {
                    put("type", "credit")
                    put("source_id", "inv-src-1")
                })
            }

            client.ingestBatch(transactions)

            assertTrue(capturedBody!!.contains("credit"))
            assertTrue(capturedBody!!.contains("inv-src-1"))
        }

        @Test
        fun `ingestBatch returns false on HTTP error`() = runTest {
            val httpClient = createMockClient(
                statusCode = HttpStatusCode.BadRequest,
                responseBody = """{"error":"invalid batch"}""",
            )

            val client = ReconClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.ingestBatch(buildJsonArray {
                add(buildJsonObject { put("bad", "data") })
            })

            assertFalse(result)
        }

        @Test
        fun `ingestBatch returns false on exception`() = runTest {
            val httpClient = HttpClient(MockEngine) {
                engine {
                    addHandler { throw Exception("DNS resolution failed") }
                }
                install(ContentNegotiation) { json() }
            }

            val client = ReconClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.ingestBatch(buildJsonArray {
                add(buildJsonObject { put("type", "debit") })
            })

            assertFalse(result)
        }

        @Test
        fun `ingestBatch returns true on 2xx success`() = runTest {
            val httpClient = createMockClient(
                statusCode = HttpStatusCode.Accepted,
                responseBody = """{"ingested":5}""",
            )

            val client = ReconClient(
                enabled = true,
                baseUrl = baseUrl,
                apiKey = apiKey,
                httpClient = httpClient,
            )

            val result = client.ingestBatch(buildJsonArray {
                add(buildJsonObject { put("type", "credit") })
                add(buildJsonObject { put("type", "debit") })
            })

            assertTrue(result)
        }
    }
}
