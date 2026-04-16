package com.klevar.invoicerecon.auth

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.auth.clearRateLimitState
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.authIntegrationTest

/**
 * Tests for TenantRoutes — tenant management API endpoints.
 * Verifies registration, profile, settings, and error cases.
 */
class TenantRoutesTest : DatabaseTest() {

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
    inner class Register {

        @Test
        fun `POST register creates tenant and returns 201 with apiKey`() =
            authIntegrationTest(selfRegistrationEnabled = true) { client ->
                val response = client.post("/api/tenants/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "New Org"}""")
                }
                assertEquals(HttpStatusCode.Created, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertNotNull(body["id"])
                assertEquals("New Org", body["name"]?.jsonPrimitive?.content)

                val apiKey = body["apiKey"]?.jsonPrimitive?.content
                assertNotNull(apiKey, "Response must include apiKey")
                assertTrue(apiKey.startsWith("ire_live_"), "API key must start with ire_live_")
            }

        @Test
        fun `POST register returns 403 when self-registration is disabled`() =
            authIntegrationTest(selfRegistrationEnabled = false) { client ->
                val response = client.post("/api/tenants/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "Blocked Org"}""")
                }
                assertEquals(HttpStatusCode.Forbidden, response.status)
            }

        @Test
        fun `POST register returns 400 for missing name`() =
            authIntegrationTest(selfRegistrationEnabled = true) { client ->
                val response = client.post("/api/tenants/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{}""")
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `POST register returns 400 for blank name`() =
            authIntegrationTest(selfRegistrationEnabled = true) { client ->
                val response = client.post("/api/tenants/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "  "}""")
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `POST register generates unique API keys for each registration`() =
            authIntegrationTest(selfRegistrationEnabled = true) { client ->
                val response1 = client.post("/api/tenants/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "Org 1"}""")
                }
                val response2 = client.post("/api/tenants/register") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "Org 2"}""")
                }

                val key1 = Json.parseToJsonElement(response1.bodyAsText())
                    .jsonObject["apiKey"]?.jsonPrimitive?.content
                val key2 = Json.parseToJsonElement(response2.bodyAsText())
                    .jsonObject["apiKey"]?.jsonPrimitive?.content

                assertNotNull(key1)
                assertNotNull(key2)
                assertTrue(key1 != key2, "Each registration should generate a unique API key")
            }
    }

    @Nested
    inner class TenantProfile {

        @Test
        fun `GET me returns tenant profile with valid API key`() {
            val apiKey = "ire_live_profile_test_${UUID.randomUUID()}"
            val hash = hashApiKey(apiKey)
            val tenantId = UUID.randomUUID()

            transaction {
                TenantTable.insert {
                    it[id] = tenantId
                    it[name] = "Profile Org"
                    it[apiKeyHash] = hash
                    it[apiKeyPrefix] = apiKey.take(8)
                    it[isActive] = true
                    it[settings] = """{"currency": "USD"}"""
                }
            }

            authIntegrationTest { client ->
                val response = client.get("/api/tenants/me") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(tenantId.toString(), body["id"]?.jsonPrimitive?.content)
                assertEquals("Profile Org", body["name"]?.jsonPrimitive?.content)
                assertEquals(apiKey.take(8), body["apiKeyPrefix"]?.jsonPrimitive?.content)
                assertNotNull(body["createdAt"])
            }
        }

        @Test
        fun `GET me returns 401 without API key`() = authIntegrationTest { client ->
            val response = client.get("/api/tenants/me")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }
    }

    @Nested
    inner class TenantSettings {

        @Test
        fun `PUT settings updates tenant settings`() {
            val apiKey = "ire_live_settings_test_${UUID.randomUUID()}"
            val hash = hashApiKey(apiKey)
            val tenantId = UUID.randomUUID()

            transaction {
                TenantTable.insert {
                    it[id] = tenantId
                    it[name] = "Settings Org"
                    it[apiKeyHash] = hash
                    it[apiKeyPrefix] = apiKey.take(8)
                    it[isActive] = true
                    it[settings] = """{"currency": "USD"}"""
                }
            }

            authIntegrationTest { client ->
                val response = client.put("/api/tenants/me/settings") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"settings": {"currency": "EUR", "timezone": "UTC"}}""")
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(tenantId.toString(), body["id"]?.jsonPrimitive?.content)

                val settings = body["settings"]?.jsonObject
                assertNotNull(settings)
                assertEquals("EUR", settings["currency"]?.jsonPrimitive?.content)
                assertEquals("UTC", settings["timezone"]?.jsonPrimitive?.content)
            }
        }

        @Test
        fun `PUT settings merges with existing settings`() {
            val apiKey = "ire_live_merge_test_${UUID.randomUUID()}"
            val hash = hashApiKey(apiKey)
            val tenantId = UUID.randomUUID()

            transaction {
                TenantTable.insert {
                    it[id] = tenantId
                    it[name] = "Merge Org"
                    it[apiKeyHash] = hash
                    it[apiKeyPrefix] = apiKey.take(8)
                    it[isActive] = true
                    it[settings] = """{"currency": "USD", "locale": "en-US"}"""
                }
            }

            authIntegrationTest { client ->
                // Update only currency, locale should remain
                val response = client.put("/api/tenants/me/settings") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"settings": {"currency": "GBP", "newField": "value"}}""")
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val settings = body["settings"]?.jsonObject
                assertNotNull(settings)
                assertEquals("GBP", settings["currency"]?.jsonPrimitive?.content)
                assertEquals("en-US", settings["locale"]?.jsonPrimitive?.content)
                assertEquals("value", settings["newField"]?.jsonPrimitive?.content)
            }
        }

        @Test
        fun `PUT settings returns 400 for missing settings field`() {
            val apiKey = "ire_live_settings_missing_${UUID.randomUUID()}"
            val hash = hashApiKey(apiKey)

            transaction {
                TenantTable.insert {
                    it[name] = "Missing Settings Org"
                    it[apiKeyHash] = hash
                    it[apiKeyPrefix] = apiKey.take(8)
                    it[isActive] = true
                }
            }

            authIntegrationTest { client ->
                val response = client.put("/api/tenants/me/settings") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{}""")
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
        }

        @Test
        fun `PUT settings returns 401 without API key`() = authIntegrationTest { client ->
            val response = client.put("/api/tenants/me/settings") {
                contentType(ContentType.Application.Json)
                setBody("""{"settings": {"key": "value"}}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }
    }
}
