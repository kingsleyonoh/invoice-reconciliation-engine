package com.klevar.invoicerecon.auth

import java.util.UUID

import kotlin.test.assertEquals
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
 * Tests for RateLimiter — in-memory per-tenant rate limiting.
 * Verifies rate limit enforcement, 429 responses with Retry-After header,
 * and per-tenant isolation.
 */
class RateLimiterTest : DatabaseTest() {

    @BeforeEach
    fun setup() {
        ensureDatabase()
        clearRateLimitState()
        transaction {
            SchemaUtils.create(TenantTable)
            TenantTable.deleteAll()
        }
    }

    private fun createTestTenant(apiKey: String): UUID {
        val tenantId = UUID.randomUUID()
        transaction {
            TenantTable.insert {
                it[id] = tenantId
                it[name] = "Rate Limit Test Org"
                it[apiKeyHash] = hashApiKey(apiKey)
                it[apiKeyPrefix] = apiKey.take(8)
                it[isActive] = true
            }
        }
        return tenantId
    }

    @Nested
    inner class RegisterRateLimit {

        @Test
        fun `register endpoint returns 429 after 5 requests per minute`() {
            authIntegrationTest(selfRegistrationEnabled = true) { client ->
                // First 5 should succeed (201 or other non-429)
                repeat(5) {
                    val response = client.post("/api/tenants/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"name": "Org $it"}""")
                    }
                    assertTrue(
                        response.status != HttpStatusCode.TooManyRequests,
                        "Request ${it + 1} should not be rate limited"
                    )
                }

                // 6th should be rate limited
                val response = client.post("/api/tenants/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "Org Excess"}""")
                }
                assertEquals(HttpStatusCode.TooManyRequests, response.status)
            }
        }

        @Test
        fun `429 response includes Retry-After header`() {
            authIntegrationTest(selfRegistrationEnabled = true) { client ->
                repeat(5) {
                    client.post("/api/tenants/register") {
                        contentType(ContentType.Application.Json)
                        setBody("""{"name": "Org $it"}""")
                    }
                }

                val response = client.post("/api/tenants/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "Org Excess"}""")
                }
                assertEquals(HttpStatusCode.TooManyRequests, response.status)
                val retryAfter = response.headers["Retry-After"]
                assertTrue(retryAfter != null, "Should include Retry-After header")
                assertTrue(retryAfter!!.toInt() > 0, "Retry-After should be positive seconds")
            }
        }
    }

    @Nested
    inner class AuthenticatedRateLimits {

        @Test
        fun `GET endpoints return 429 after 100 requests per minute`() {
            val apiKey = "ire_live_ratelimit_get_${UUID.randomUUID()}"
            createTestTenant(apiKey)

            authIntegrationTest { client ->
                // Send 100 GET requests
                repeat(100) {
                    val response = client.get("/api/tenants/me") {
                        header("X-API-Key", apiKey)
                    }
                    assertTrue(
                        response.status != HttpStatusCode.TooManyRequests,
                        "Request ${it + 1} should not be rate limited"
                    )
                }

                // 101st should be rate limited
                val response = client.get("/api/tenants/me") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.TooManyRequests, response.status)
            }
        }

        @Test
        fun `settings endpoint returns 429 after 20 requests per minute`() {
            val apiKey = "ire_live_ratelimit_settings_${UUID.randomUUID()}"
            createTestTenant(apiKey)

            authIntegrationTest { client ->
                repeat(20) {
                    val response = client.put("/api/tenants/me/settings") {
                        header("X-API-Key", apiKey)
                        contentType(ContentType.Application.Json)
                        setBody("""{"settings": {"key": "value$it"}}""")
                    }
                    assertTrue(
                        response.status != HttpStatusCode.TooManyRequests,
                        "Request ${it + 1} should not be rate limited"
                    )
                }

                val response = client.put("/api/tenants/me/settings") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"settings": {"key": "overflow"}}""")
                }
                assertEquals(HttpStatusCode.TooManyRequests, response.status)
            }
        }
    }

    @Nested
    inner class TenantIsolation {

        @Test
        fun `rate limits are per-tenant — one tenant hitting limit does not affect another`() {
            val apiKeyA = "ire_live_tenant_a_${UUID.randomUUID()}"
            val apiKeyB = "ire_live_tenant_b_${UUID.randomUUID()}"
            createTestTenant(apiKeyA)
            createTestTenant(apiKeyB)

            authIntegrationTest { client ->
                // Exhaust tenant A's settings limit (20)
                repeat(20) {
                    client.put("/api/tenants/me/settings") {
                        header("X-API-Key", apiKeyA)
                        contentType(ContentType.Application.Json)
                        setBody("""{"settings": {"k": "$it"}}""")
                    }
                }

                // Tenant A should be rate limited
                val responseA = client.put("/api/tenants/me/settings") {
                    header("X-API-Key", apiKeyA)
                    contentType(ContentType.Application.Json)
                    setBody("""{"settings": {"k": "overflow"}}""")
                }
                assertEquals(HttpStatusCode.TooManyRequests, responseA.status)

                // Tenant B should NOT be rate limited
                val responseB = client.put("/api/tenants/me/settings") {
                    header("X-API-Key", apiKeyB)
                    contentType(ContentType.Application.Json)
                    setBody("""{"settings": {"k": "ok"}}""")
                }
                assertTrue(
                    responseB.status != HttpStatusCode.TooManyRequests,
                    "Tenant B should not be affected by Tenant A's rate limit"
                )
            }
        }
    }
}
