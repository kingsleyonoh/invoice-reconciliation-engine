package com.klevar.invoicerecon.vendor

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.auth.clearRateLimitState
import com.klevar.invoicerecon.auth.hashApiKey
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.authIntegrationTest
import com.klevar.invoicerecon.shared.AuditLogTable

/**
 * Tests for VendorRoutes -- REST API endpoints for vendor CRUD.
 * Verifies HTTP status codes, request/response formats, and auth.
 */
class VendorRoutesTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val apiKey = "ire_live_vendor_routes_${UUID.randomUUID()}"

    @BeforeEach
    fun setup() {
        ensureDatabase()
        clearRateLimitState()
        transaction {
            SchemaUtils.create(TenantTable, VendorTable, AuditLogTable)
            AuditLogTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()
            TenantTable.insert {
                it[id] = tenantId
                it[name] = "Routes Test Tenant"
                it[apiKeyHash] = hashApiKey(apiKey)
                it[apiKeyPrefix] = apiKey.take(8)
                it[isActive] = true
            }
        }
    }

    @Nested
    inner class CreateVendor {

        @Test
        fun `POST vendors returns 201 with created vendor`() =
            authIntegrationTest { client ->
                val response = client.post("/api/vendors") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "ACME Corp", "code": "ACME-001", "tax_id": "US123", "default_currency": "USD", "payment_terms_days": 45}""")
                }
                assertEquals(HttpStatusCode.Created, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertNotNull(body["id"])
                assertEquals("ACME Corp", body["name"]?.jsonPrimitive?.content)
                assertEquals("ACME-001", body["code"]?.jsonPrimitive?.content)
                assertEquals("US123", body["tax_id"]?.jsonPrimitive?.content)
                assertEquals("USD", body["default_currency"]?.jsonPrimitive?.content)
                assertEquals(45, body["payment_terms_days"]?.jsonPrimitive?.int)
                assertEquals(true, body["is_active"]?.jsonPrimitive?.boolean)
            }

        @Test
        fun `POST vendors with missing name returns 400`() =
            authIntegrationTest { client ->
                val response = client.post("/api/vendors") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"code": "NO-NAME"}""")
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `POST vendors with blank name returns 400`() =
            authIntegrationTest { client ->
                val response = client.post("/api/vendors") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "  "}""")
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `POST vendors without auth returns 401`() =
            authIntegrationTest { client ->
                val response = client.post("/api/vendors") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "Unauthed Vendor"}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }

    @Nested
    inner class GetVendorById {

        @Test
        fun `GET vendor by ID returns 200 with vendor`() =
            authIntegrationTest { client ->
                // Create a vendor first
                val createResponse = client.post("/api/vendors") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "Get Test Vendor"}""")
                }
                val created = Json.parseToJsonElement(createResponse.bodyAsText()).jsonObject
                val vendorId = created["id"]?.jsonPrimitive?.content

                val response = client.get("/api/vendors/$vendorId") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(vendorId, body["id"]?.jsonPrimitive?.content)
                assertEquals("Get Test Vendor", body["name"]?.jsonPrimitive?.content)
            }

        @Test
        fun `GET vendor by non-existent ID returns 404`() =
            authIntegrationTest { client ->
                val response = client.get("/api/vendors/${UUID.randomUUID()}") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
            }

        @Test
        fun `GET vendor by invalid UUID returns 400`() =
            authIntegrationTest { client ->
                val response = client.get("/api/vendors/not-a-uuid") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }

    @Nested
    inner class ListVendors {

        @Test
        fun `GET vendors returns 200 with paginated list`() =
            authIntegrationTest { client ->
                client.post("/api/vendors") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "List Vendor A"}""")
                }
                client.post("/api/vendors") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "List Vendor B"}""")
                }

                val response = client.get("/api/vendors") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val items = body["items"]?.jsonArray
                assertNotNull(items)
                assertEquals(2, items.size)
            }

        @Test
        fun `GET vendors with search filters by name`() =
            authIntegrationTest { client ->
                client.post("/api/vendors") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "ACME Corporation"}""")
                }
                client.post("/api/vendors") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "Beta Industries"}""")
                }

                val response = client.get("/api/vendors?search=ACME") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val items = body["items"]?.jsonArray
                assertNotNull(items)
                assertEquals(1, items.size)
                assertEquals(
                    "ACME Corporation",
                    items[0].jsonObject["name"]?.jsonPrimitive?.content,
                )
            }

        @Test
        fun `GET vendors with active filter returns only active vendors`() =
            authIntegrationTest { client ->
                val createResp = client.post("/api/vendors") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "Active Vendor"}""")
                }
                val createdId = Json.parseToJsonElement(createResp.bodyAsText())
                    .jsonObject["id"]?.jsonPrimitive?.content

                client.post("/api/vendors") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "Soon Inactive"}""")
                }
                // Deactivate second vendor
                val createResp2 = client.post("/api/vendors") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "To Deactivate"}""")
                }
                val deactivateId = Json.parseToJsonElement(createResp2.bodyAsText())
                    .jsonObject["id"]?.jsonPrimitive?.content
                client.put("/api/vendors/$deactivateId") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"is_active": false}""")
                }

                val response = client.get("/api/vendors?active=true") {
                    header("X-API-Key", apiKey)
                }
                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val items = body["items"]?.jsonArray
                assertNotNull(items)
                assertTrue(items.all {
                    it.jsonObject["is_active"]?.jsonPrimitive?.boolean == true
                })
            }

        @Test
        fun `GET vendors with pagination returns correct pages`() =
            authIntegrationTest { client ->
                repeat(5) { i ->
                    client.post("/api/vendors") {
                        header("X-API-Key", apiKey)
                        contentType(ContentType.Application.Json)
                        setBody("""{"name": "Paginated $i"}""")
                    }
                }

                val page1 = client.get("/api/vendors?page_size=3") {
                    header("X-API-Key", apiKey)
                }
                val body1 = Json.parseToJsonElement(page1.bodyAsText()).jsonObject
                assertEquals(3, body1["items"]?.jsonArray?.size)
                assertEquals(true, body1["hasMore"]?.jsonPrimitive?.boolean)
                val nextCursor = body1["nextCursor"]?.jsonPrimitive?.content
                assertNotNull(nextCursor)

                val page2 = client.get("/api/vendors?page_size=3&cursor=$nextCursor") {
                    header("X-API-Key", apiKey)
                }
                val body2 = Json.parseToJsonElement(page2.bodyAsText()).jsonObject
                assertEquals(2, body2["items"]?.jsonArray?.size)
                assertEquals(false, body2["hasMore"]?.jsonPrimitive?.boolean)
            }
    }

    @Nested
    inner class UpdateVendor {

        @Test
        fun `PUT vendor returns 200 with updated vendor`() =
            authIntegrationTest { client ->
                val createResponse = client.post("/api/vendors") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "Old Name"}""")
                }
                val vendorId = Json.parseToJsonElement(createResponse.bodyAsText())
                    .jsonObject["id"]?.jsonPrimitive?.content

                val response = client.put("/api/vendors/$vendorId") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "New Name", "code": "NEW-001"}""")
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals("New Name", body["name"]?.jsonPrimitive?.content)
                assertEquals("NEW-001", body["code"]?.jsonPrimitive?.content)
            }

        @Test
        fun `PUT non-existent vendor returns 404`() =
            authIntegrationTest { client ->
                val response = client.put("/api/vendors/${UUID.randomUUID()}") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "Ghost"}""")
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
            }

        @Test
        fun `PUT vendor without auth returns 401`() =
            authIntegrationTest { client ->
                val response = client.put("/api/vendors/${UUID.randomUUID()}") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"name": "No Auth"}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }
}
