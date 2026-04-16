package com.klevar.invoicerecon.auth

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.authIntegrationTest
import com.klevar.invoicerecon.shared.AuditLogTable

/**
 * Tests for tenant lifecycle routes: set webhook secret, rotate API key,
 * deactivate tenant.
 */
class TenantLifecycleRoutesTest : DatabaseTest() {

    @BeforeEach
    fun setup() {
        ensureDatabase()
        clearRateLimitState()
        transaction {
            SchemaUtils.create(TenantTable, AuditLogTable)
            TenantTable.deleteAll()
            exec("DELETE FROM audit_log")
        }
    }

    private fun seedTenant(
        apiKey: String = "ire_live_lifecycle_${UUID.randomUUID()}",
        tenantId: UUID = UUID.randomUUID(),
        isActive: Boolean = true,
        settings: String = "{}",
    ): Pair<UUID, String> {
        transaction {
            TenantTable.insert {
                it[id] = tenantId
                it[name] = "Lifecycle Tenant"
                it[apiKeyHash] = hashApiKey(apiKey)
                it[apiKeyPrefix] = apiKey.take(8)
                it[TenantTable.isActive] = isActive
                it[TenantTable.settings] = settings
            }
        }
        return tenantId to apiKey
    }

    @Nested
    inner class WebhookSecret {

        @Test
        fun `PUT webhook-secret stores secret in tenant settings`() {
            val (tenantId, apiKey) = seedTenant()

            authIntegrationTest { client ->
                val response = client.put("/api/tenants/me/webhook-secret") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"secret":"my-super-secret-value"}""")
                }
                assertEquals(HttpStatusCode.OK, response.status)
            }

            val stored = transaction {
                TenantTable.selectAll()
                    .where { TenantTable.id eq tenantId }
                    .single()[TenantTable.settings]
            }
            assertTrue(
                stored.contains("my-super-secret-value"),
                "Settings should contain new webhook_secret. Got: $stored",
            )
        }

        @Test
        fun `PUT webhook-secret returns 401 without API key`() = authIntegrationTest { client ->
            val response = client.put("/api/tenants/me/webhook-secret") {
                contentType(ContentType.Application.Json)
                setBody("""{"secret":"x"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

        @Test
        fun `PUT webhook-secret returns 400 for blank secret`() {
            val (_, apiKey) = seedTenant()

            authIntegrationTest { client ->
                val response = client.put("/api/tenants/me/webhook-secret") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"secret":""}""")
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
        }

        @Test
        fun `PUT webhook-secret preserves other settings fields`() {
            val (tenantId, apiKey) = seedTenant(
                settings = """{"currency":"USD","locale":"en-US"}""",
            )

            authIntegrationTest { client ->
                val response = client.put("/api/tenants/me/webhook-secret") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"secret":"new-secret"}""")
                }
                assertEquals(HttpStatusCode.OK, response.status)
            }

            val stored = transaction {
                TenantTable.selectAll()
                    .where { TenantTable.id eq tenantId }
                    .single()[TenantTable.settings]
            }
            val parsed = Json.parseToJsonElement(stored).jsonObject
            assertEquals("USD", parsed["currency"]?.jsonPrimitive?.content)
            assertEquals("en-US", parsed["locale"]?.jsonPrimitive?.content)
            assertEquals("new-secret", parsed["webhook_secret"]?.jsonPrimitive?.content)
        }
    }

    @Nested
    inner class RotateKey {

        @Test
        fun `POST rotate-key returns new api key and invalidates old one`() {
            val (tenantId, oldKey) = seedTenant()
            val oldPrefix = oldKey.take(8)

            var newKey: String? = null

            authIntegrationTest { client ->
                val response = client.post("/api/tenants/me/rotate-key") {
                    header("X-API-Key", oldKey)
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                newKey = body["apiKey"]?.jsonPrimitive?.content
                assertNotNull(newKey, "Response must include new apiKey")
                assertTrue(newKey!!.startsWith("ire_live_"))
                assertNotEquals(oldKey, newKey)

                // Old key should no longer work
                clearRateLimitState()
                val oldKeyCheck = client.get("/api/tenants/me") {
                    header("X-API-Key", oldKey)
                }
                assertEquals(HttpStatusCode.Unauthorized, oldKeyCheck.status)

                // New key should work
                val newKeyCheck = client.get("/api/tenants/me") {
                    header("X-API-Key", newKey)
                }
                assertEquals(HttpStatusCode.OK, newKeyCheck.status)
            }

            // Verify audit log entry
            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where {
                        (AuditLogTable.tenantId eq tenantId) and
                            (AuditLogTable.action eq "api_key_rotated")
                    }
                    .count()
            }
            assertEquals(1L, auditCount, "Rotation must be audit-logged")
        }

        @Test
        fun `POST rotate-key returns 401 without API key`() = authIntegrationTest { client ->
            val response = client.post("/api/tenants/me/rotate-key")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }
    }

    @Nested
    inner class Deactivate {

        @Test
        fun `POST deactivate sets tenant is_active=false and invalidates API key`() {
            val (tenantId, apiKey) = seedTenant()

            authIntegrationTest { client ->
                val response = client.post("/api/tenants/me/deactivate") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals("deactivated", body["status"]?.jsonPrimitive?.content)

                // API key should no longer authenticate
                clearRateLimitState()
                val postDeactivate = client.get("/api/tenants/me") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.Unauthorized, postDeactivate.status)
            }

            // Verify tenant is_active = false in DB
            val isActive = transaction {
                TenantTable.selectAll()
                    .where { TenantTable.id eq tenantId }
                    .single()[TenantTable.isActive]
            }
            assertEquals(false, isActive)

            // Verify audit log entry
            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where {
                        (AuditLogTable.tenantId eq tenantId) and
                            (AuditLogTable.action eq "tenant_deactivated")
                    }
                    .count()
            }
            assertEquals(1L, auditCount, "Deactivation must be audit-logged")
        }

        @Test
        fun `POST deactivate returns 401 without API key`() = authIntegrationTest { client ->
            val response = client.post("/api/tenants/me/deactivate")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }
    }
}

