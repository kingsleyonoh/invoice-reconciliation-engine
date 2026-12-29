package com.klevar.invoicerecon.auth

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.authIntegrationTest

/**
 * Tests for TenantAuth — X-API-Key authentication middleware.
 * Verifies header extraction, SHA-256 hash lookup, 401 responses,
 * and the call.tenant() extension function.
 */
class TenantAuthTest : DatabaseTest() {

    @BeforeEach
    fun setup() {
        ensureDatabase()
        clearRateLimitState()
        transaction {
            SchemaUtils.create(TenantTable)
            TenantTable.deleteAll()
        }
    }

    @Nested
    inner class HashApiKey {

        @Test
        fun `hashApiKey produces consistent SHA-256 hex string`() {
            val key = "ire_live_abc123"
            val hash1 = hashApiKey(key)
            val hash2 = hashApiKey(key)
            assertEquals(hash1, hash2)
            assertEquals(64, hash1.length, "SHA-256 hex string should be 64 chars")
        }

        @Test
        fun `hashApiKey produces different hashes for different keys`() {
            val hash1 = hashApiKey("ire_live_key1")
            val hash2 = hashApiKey("ire_live_key2")
            assertTrue(hash1 != hash2, "Different keys should produce different hashes")
        }

        @Test
        fun `hashApiKey handles empty string`() {
            val hash = hashApiKey("")
            assertEquals(64, hash.length)
        }
    }

    @Nested
    inner class AuthMiddleware {

        @Test
        fun `request without X-API-Key header returns 401`() = authIntegrationTest { client ->
            val response = client.get("/api/tenants/me")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            val body = response.bodyAsText()
            assertTrue(body.contains("UNAUTHORIZED"), "Response should contain error code")
        }

        @Test
        fun `request with empty X-API-Key header returns 401`() = authIntegrationTest { client ->
            val response = client.get("/api/tenants/me") {
                header("X-API-Key", "")
            }
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

        @Test
        fun `request with invalid X-API-Key returns 401`() = authIntegrationTest { client ->
            val response = client.get("/api/tenants/me") {
                header("X-API-Key", "ire_live_nonexistent_key")
            }
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

        @Test
        fun `request with valid X-API-Key returns 200`() {
            val apiKey = "ire_live_testkey123456"
            val hash = hashApiKey(apiKey)
            val tenantId = UUID.randomUUID()

            transaction {
                TenantTable.insert {
                    it[id] = tenantId
                    it[name] = "Auth Test Org"
                    it[apiKeyHash] = hash
                    it[apiKeyPrefix] = apiKey.take(8)
                    it[isActive] = true
                }
            }

            authIntegrationTest { client ->
                val response = client.get("/api/tenants/me") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.OK, response.status)
            }
        }

        @Test
        fun `request with inactive tenant returns 401`() {
            val apiKey = "ire_live_inactivekey456"
            val hash = hashApiKey(apiKey)

            transaction {
                TenantTable.insert {
                    it[name] = "Inactive Org"
                    it[apiKeyHash] = hash
                    it[apiKeyPrefix] = apiKey.take(8)
                    it[isActive] = false
                }
            }

            authIntegrationTest { client ->
                val response = client.get("/api/tenants/me") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
        }

        // Health auth bypass test moved to HealthRoutesTest — health routes are now
        // registered via healthRoutes(checker) outside the auth middleware scope.

        @Test
        fun `register endpoint is not protected by auth`() = authIntegrationTest(
            selfRegistrationEnabled = true
        ) { client ->
            val response = client.post("/api/tenants/register") {
                contentType(ContentType.Application.Json)
                setBody("""{"name": "New Org"}""")
            }
            // Should not be 401 — may be 201 or 400 or 403, but never 401
            assertTrue(response.status != HttpStatusCode.Unauthorized,
                "Register endpoint should not require auth")
        }

        @Test
        fun `double-slash api path cannot bypass auth`() = authIntegrationTest { client ->
            val response = client.get("http://localhost//api/tenants/me")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

        @Test
        fun `dot-segment traversal from webhook-handler is rejected with 400`() = authIntegrationTest { client ->
            val response = client.post("/api/webhook-handler/../invoices") {
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(response.bodyAsText().contains("INVALID_PATH"))
        }

        @Test
        fun `percent-encoded dot-segment traversal is rejected with 400`() = authIntegrationTest { client ->
            val response = client.post("/api/webhook-handler/%2e%2e/invoices") {
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
        }

        @Test
        fun `multi-segment webhook-handler path requires auth`() = authIntegrationTest { client ->
            val response = client.post("/api/webhook-handler/a/b") {
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

        @Test
        fun `GET webhook-handler path requires auth`() = authIntegrationTest { client ->
            val response = client.get("/api/webhook-handler/${UUID.randomUUID()}")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }
    }

    @Nested
    inner class PathCanonicalization {

        @Test
        fun `canonicalizeRequestPath collapses slashes and decodes safe ASCII`() {
            assertEquals("/api/tenants/register", canonicalizeRequestPath("//api///tenants/register"))
            assertEquals("/api/webhook-handler/abc", canonicalizeRequestPath("//api/webhook-handler/abc"))
            assertEquals("/api/tenants/register", canonicalizeRequestPath("/%61pi/tenants/register"))
        }

        @Test
        fun `canonicalizeRequestPath rejects traversal and ambiguous encodings`() {
            assertNull(canonicalizeRequestPath("/api/webhook-handler/../invoices"))
            assertNull(canonicalizeRequestPath("/api/webhook-handler/./invoices"))
            assertNull(canonicalizeRequestPath("/api/webhook-handler/%2e%2e/invoices"))
            assertNull(canonicalizeRequestPath("/api/webhook-handler/%2E%2E/invoices"))
            assertNull(canonicalizeRequestPath("/api/webhook-handler/..%2finvoices"))
            assertNull(canonicalizeRequestPath("/api/webhook-handler\\invoices"))
            assertNull(canonicalizeRequestPath("/api/webhook-handler/%5c"))
            assertNull(canonicalizeRequestPath("/api/webhook-handler/%00"))
            assertNull(canonicalizeRequestPath("/api/webhook-handler/%ZZ"))
        }

        @Test
        fun `isPublicPath only exempts exact single-segment POST webhook-handler`() {
            assertTrue(isPublicPath(HttpMethod.Post, "/api/webhook-handler/123e4567-e89b-12d3-a456-426614174000"))
            assertFalse(isPublicPath(HttpMethod.Get, "/api/webhook-handler/123e4567-e89b-12d3-a456-426614174000"))
            assertFalse(isPublicPath(HttpMethod.Post, "/api/webhook-handler/"))
            assertFalse(isPublicPath(HttpMethod.Post, "/api/webhook-handler/a/b"))
            assertFalse(isPublicPath(HttpMethod.Post, "/api/webhook-handler/a/"))
        }
    }
}
