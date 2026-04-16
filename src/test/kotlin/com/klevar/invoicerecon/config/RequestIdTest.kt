package com.klevar.invoicerecon.config

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.helpers.authIntegrationTest
import com.klevar.invoicerecon.helpers.integrationTest

/**
 * Tests for request ID correlation (L3 fix).
 *
 * Covers:
 * - Every response carries X-Request-ID
 * - Client-supplied X-Request-ID is echoed verbatim
 * - Generated IDs are unique across calls
 * - Error responses include request_id field in body
 */
class RequestIdTest {

    @Test
    fun `response includes X-Request-ID header when none was supplied`() =
        authIntegrationTest { client ->
            val response = client.get("/api/tenants/me")
            // No API key -> 401, but header must still be present
            val requestId = response.headers["X-Request-ID"]
            assertNotNull(requestId, "Response must include X-Request-ID header")
            assertTrue(requestId.isNotBlank(), "Request ID must not be blank")
        }

    @Test
    fun `response echoes client-supplied X-Request-ID`() = authIntegrationTest { client ->
        val clientId = "client-correlation-abc-123"
        val response = client.get("/api/tenants/me") {
            header("X-Request-ID", clientId)
        }
        assertEquals(clientId, response.headers["X-Request-ID"])
    }

    @Test
    fun `generated request IDs are unique per call`() = authIntegrationTest { client ->
        val r1 = client.get("/api/tenants/me")
        val r2 = client.get("/api/tenants/me")
        val id1 = r1.headers["X-Request-ID"]
        val id2 = r2.headers["X-Request-ID"]
        assertNotNull(id1)
        assertNotNull(id2)
        assertNotEquals(id1, id2, "Each request must get a distinct ID when none supplied")
    }

    @Test
    fun `error response body includes request_id that matches header`() =
        authIntegrationTest { client ->
            val response = client.get("/api/tenants/me")
            assertEquals(HttpStatusCode.Unauthorized, response.status)

            val headerId = response.headers["X-Request-ID"]
            assertNotNull(headerId)

            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val error = body["error"]?.jsonObject
            assertNotNull(error, "Error body must be present")
            val bodyId = error["request_id"]?.jsonPrimitive?.content
            assertEquals(headerId, bodyId, "Body request_id must match response header")
        }
}
