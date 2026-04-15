package com.klevar.invoicerecon.purchaseorder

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
import kotlinx.serialization.json.long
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
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for PurchaseOrderRoutes -- REST API endpoints for purchase order CRUD.
 * Verifies HTTP status codes, request/response formats, and auth.
 */
class PurchaseOrderRoutesTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val apiKey = "ire_live_po_routes_${UUID.randomUUID()}"

    @BeforeEach
    fun setup() {
        ensureDatabase()
        clearRateLimitState()
        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable,
                PurchaseOrderTable, PurchaseOrderLineTable,
                AuditLogTable,
            )
            AuditLogTable.deleteAll()
            PurchaseOrderLineTable.deleteAll()
            PurchaseOrderTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "PO Routes Test Tenant"
                it[TenantTable.apiKeyHash] = hashApiKey(apiKey)
                it[TenantTable.apiKeyPrefix] = apiKey.take(8)
                it[TenantTable.isActive] = true
            }
            exec(
                "INSERT INTO vendors (id, tenant_id, name, created_at, updated_at) VALUES " +
                    "('$vendorId', '$tenantId', 'PO Routes Test Vendor', now(), now())"
            )
        }
    }

    private fun createPoBody(
        vendorId: UUID = this.vendorId,
        poNumber: String = "PO-RT-${UUID.randomUUID().toString().take(8)}",
    ): String = """{
        "vendor_id": "$vendorId",
        "po_number": "$poNumber",
        "issued_date": "2026-04-01",
        "expected_date": "2026-05-01",
        "currency": "USD",
        "notes": "Test PO",
        "lines": [
            {
                "line_number": 1,
                "item_code": "ITEM-A",
                "description": "Widget A",
                "quantity": "10.0000",
                "unit_price": 5000
            },
            {
                "line_number": 2,
                "item_code": "ITEM-B",
                "description": "Widget B",
                "quantity": "5.0000",
                "unit_price": 8000
            }
        ]
    }"""

    @Nested
    inner class CreatePurchaseOrder {

        @Test
        fun `POST purchase-orders returns 201 with created PO`() =
            authIntegrationTest { client ->
                val response = client.post("/api/purchase-orders") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createPoBody(poNumber = "PO-CREATE-RT"))
                }
                assertEquals(HttpStatusCode.Created, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertNotNull(body["id"])
                assertEquals("PO-CREATE-RT", body["po_number"]?.jsonPrimitive?.content)
                assertEquals("open", body["status"]?.jsonPrimitive?.content)
                assertEquals("USD", body["currency"]?.jsonPrimitive?.content)
                assertEquals(vendorId.toString(), body["vendor_id"]?.jsonPrimitive?.content)
                // total = 10*5000 + 5*8000 = 90000
                assertEquals(90000L, body["total_amount"]?.jsonPrimitive?.long)

                val lines = body["lines"]?.jsonArray
                assertNotNull(lines)
                assertEquals(2, lines.size)
            }

        @Test
        fun `POST purchase-orders with invalid vendor returns 400`() =
            authIntegrationTest { client ->
                val response = client.post("/api/purchase-orders") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createPoBody(
                        vendorId = UUID.randomUUID(),
                        poNumber = "PO-BAD-VENDOR",
                    ))
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `POST purchase-orders with empty lines returns 400`() =
            authIntegrationTest { client ->
                val response = client.post("/api/purchase-orders") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{
                        "vendor_id": "$vendorId",
                        "po_number": "PO-NO-LINES-RT",
                        "issued_date": "2026-04-01",
                        "lines": []
                    }""")
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `POST purchase-orders without auth returns 401`() =
            authIntegrationTest { client ->
                val response = client.post("/api/purchase-orders") {
                    contentType(ContentType.Application.Json)
                    setBody(createPoBody())
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }

    @Nested
    inner class GetPurchaseOrderById {

        @Test
        fun `GET purchase-orders by ID returns 200 with PO and lines`() =
            authIntegrationTest { client ->
                val createResponse = client.post("/api/purchase-orders") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createPoBody(poNumber = "PO-GET-RT"))
                }
                val created = Json.parseToJsonElement(createResponse.bodyAsText()).jsonObject
                val poId = created["id"]?.jsonPrimitive?.content

                val response = client.get("/api/purchase-orders/$poId") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(poId, body["id"]?.jsonPrimitive?.content)
                assertEquals("PO-GET-RT", body["po_number"]?.jsonPrimitive?.content)
                assertNotNull(body["lines"]?.jsonArray)
                assertEquals(2, body["lines"]?.jsonArray?.size)
            }

        @Test
        fun `GET purchase-orders by non-existent ID returns 404`() =
            authIntegrationTest { client ->
                val response = client.get("/api/purchase-orders/${UUID.randomUUID()}") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
            }

        @Test
        fun `GET purchase-orders by invalid UUID returns 400`() =
            authIntegrationTest { client ->
                val response = client.get("/api/purchase-orders/not-a-uuid") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }

    @Nested
    inner class ListPurchaseOrders {

        @Test
        fun `GET purchase-orders returns 200 with paginated list`() =
            authIntegrationTest { client ->
                client.post("/api/purchase-orders") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createPoBody(poNumber = "PO-LIST-A"))
                }
                client.post("/api/purchase-orders") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createPoBody(poNumber = "PO-LIST-B"))
                }

                val response = client.get("/api/purchase-orders") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val items = body["items"]?.jsonArray
                assertNotNull(items)
                assertEquals(2, items.size)
            }

        @Test
        fun `GET purchase-orders with vendor_id filter`() =
            authIntegrationTest { client ->
                val vendorId2 = UUID.randomUUID()
                transaction {
                    exec(
                        "INSERT INTO vendors (id, tenant_id, name, created_at, updated_at) VALUES " +
                            "('$vendorId2', '$tenantId', 'Second Vendor', now(), now())"
                    )
                }

                client.post("/api/purchase-orders") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createPoBody(vendorId = vendorId, poNumber = "PO-FILT-V1"))
                }
                client.post("/api/purchase-orders") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createPoBody(vendorId = vendorId2, poNumber = "PO-FILT-V2"))
                }

                val response = client.get("/api/purchase-orders?vendor_id=$vendorId") {
                    header("X-API-Key", apiKey)
                }
                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val items = body["items"]?.jsonArray
                assertNotNull(items)
                assertEquals(1, items.size)
                assertEquals(
                    "PO-FILT-V1",
                    items[0].jsonObject["po_number"]?.jsonPrimitive?.content,
                )
            }

        @Test
        fun `GET purchase-orders with status filter`() =
            authIntegrationTest { client ->
                val createResp = client.post("/api/purchase-orders") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createPoBody(poNumber = "PO-STAT-OPEN"))
                }
                val createResp2 = client.post("/api/purchase-orders") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createPoBody(poNumber = "PO-STAT-CLOSED"))
                }
                val closedId = Json.parseToJsonElement(createResp2.bodyAsText())
                    .jsonObject["id"]?.jsonPrimitive?.content

                client.put("/api/purchase-orders/$closedId") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"status": "closed"}""")
                }

                val response = client.get("/api/purchase-orders?status=open") {
                    header("X-API-Key", apiKey)
                }
                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val items = body["items"]?.jsonArray
                assertNotNull(items)
                assertEquals(1, items.size)
                assertEquals(
                    "PO-STAT-OPEN",
                    items[0].jsonObject["po_number"]?.jsonPrimitive?.content,
                )
            }

        @Test
        fun `GET purchase-orders with pagination`() =
            authIntegrationTest { client ->
                repeat(5) { i ->
                    client.post("/api/purchase-orders") {
                        header("X-API-Key", apiKey)
                        contentType(ContentType.Application.Json)
                        setBody(createPoBody(poNumber = "PO-PAG-$i"))
                    }
                }

                val page1 = client.get("/api/purchase-orders?page_size=3") {
                    header("X-API-Key", apiKey)
                }
                val body1 = Json.parseToJsonElement(page1.bodyAsText()).jsonObject
                assertEquals(3, body1["items"]?.jsonArray?.size)
                assertEquals(true, body1["hasMore"]?.jsonPrimitive?.boolean)
                val nextCursor = body1["nextCursor"]?.jsonPrimitive?.content
                assertNotNull(nextCursor)

                val page2 = client.get("/api/purchase-orders?page_size=3&cursor=$nextCursor") {
                    header("X-API-Key", apiKey)
                }
                val body2 = Json.parseToJsonElement(page2.bodyAsText()).jsonObject
                assertEquals(2, body2["items"]?.jsonArray?.size)
                assertEquals(false, body2["hasMore"]?.jsonPrimitive?.boolean)
            }
    }

    @Nested
    inner class UpdatePurchaseOrder {

        @Test
        fun `PUT purchase-orders returns 200 with updated PO`() =
            authIntegrationTest { client ->
                val createResponse = client.post("/api/purchase-orders") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createPoBody(poNumber = "PO-UPD-RT"))
                }
                val poId = Json.parseToJsonElement(createResponse.bodyAsText())
                    .jsonObject["id"]?.jsonPrimitive?.content

                val response = client.put("/api/purchase-orders/$poId") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"status": "closed", "notes": "Closed PO"}""")
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals("closed", body["status"]?.jsonPrimitive?.content)
                assertEquals("Closed PO", body["notes"]?.jsonPrimitive?.content)
            }

        @Test
        fun `PUT non-existent purchase-order returns 404`() =
            authIntegrationTest { client ->
                val response = client.put("/api/purchase-orders/${UUID.randomUUID()}") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"status": "closed"}""")
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
            }

        @Test
        fun `PUT purchase-orders without auth returns 401`() =
            authIntegrationTest { client ->
                val response = client.put("/api/purchase-orders/${UUID.randomUUID()}") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"status": "closed"}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }
}
