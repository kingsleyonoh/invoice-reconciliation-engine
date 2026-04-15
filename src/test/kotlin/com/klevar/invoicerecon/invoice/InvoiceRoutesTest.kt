package com.klevar.invoicerecon.invoice

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*

import kotlinx.serialization.json.Json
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
 * Tests for InvoiceRoutes -- REST API endpoints for invoice CRUD.
 * Verifies HTTP status codes, request/response formats, auth, duplicate detection.
 */
class InvoiceRoutesTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val apiKey = "ire_live_inv_routes_${UUID.randomUUID()}"

    @BeforeEach
    fun setup() {
        ensureDatabase()
        clearRateLimitState()
        transaction {
            SchemaUtils.create(TenantTable, VendorTable, AuditLogTable)
            createInvoiceTables()
            exec("DELETE FROM audit_log")
            exec("DELETE FROM invoice_lines")
            exec("DELETE FROM invoices")
            VendorTable.deleteAll()
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "Invoice Routes Test Tenant"
                it[TenantTable.apiKeyHash] = hashApiKey(apiKey)
                it[TenantTable.apiKeyPrefix] = apiKey.take(8)
                it[TenantTable.isActive] = true
            }
            exec(
                "INSERT INTO vendors (id, tenant_id, name, created_at, updated_at) VALUES " +
                    "('$vendorId', '$tenantId', 'Invoice Routes Test Vendor', now(), now())"
            )
        }
    }

    private fun createInvoiceBody(
        vendorId: UUID = this.vendorId,
        invoiceNumber: String = "INV-RT-${UUID.randomUUID().toString().take(8)}",
        subtotal: Long = 90000L,
        taxAmount: Long = 9000L,
        totalAmount: Long = 99000L,
    ): String = """{
        "vendor_id": "$vendorId",
        "invoice_number": "$invoiceNumber",
        "invoice_date": "2026-04-01",
        "due_date": "2026-05-01",
        "currency": "USD",
        "subtotal": $subtotal,
        "tax_amount": $taxAmount,
        "total_amount": $totalAmount,
        "po_reference": "PO-001",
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
    inner class CreateInvoice {

        @Test
        fun `POST invoices returns 201 with created invoice`() =
            authIntegrationTest { client ->
                val response = client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(invoiceNumber = "INV-CREATE-RT"))
                }
                assertEquals(HttpStatusCode.Created, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertNotNull(body["id"])
                assertEquals("INV-CREATE-RT", body["invoice_number"]?.jsonPrimitive?.content)
                assertEquals("pending", body["status"]?.jsonPrimitive?.content)
                assertEquals("USD", body["currency"]?.jsonPrimitive?.content)
                assertEquals(vendorId.toString(), body["vendor_id"]?.jsonPrimitive?.content)
                assertEquals(90000L, body["subtotal"]?.jsonPrimitive?.long)
                assertEquals(9000L, body["tax_amount"]?.jsonPrimitive?.long)
                assertEquals(99000L, body["total_amount"]?.jsonPrimitive?.long)

                val lines = body["lines"]?.jsonArray
                assertNotNull(lines)
                assertEquals(2, lines.size)
            }

        @Test
        fun `POST invoices with invalid vendor returns 400`() =
            authIntegrationTest { client ->
                val response = client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(
                        vendorId = UUID.randomUUID(),
                        invoiceNumber = "INV-BAD-VENDOR",
                    ))
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `POST invoices with bad amount totals returns 400`() =
            authIntegrationTest { client ->
                val response = client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(
                        invoiceNumber = "INV-BAD-TOTAL",
                        subtotal = 10000L,
                        taxAmount = 1000L,
                        totalAmount = 99999L, // wrong
                    ))
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `POST invoices without auth returns 401`() =
            authIntegrationTest { client ->
                val response = client.post("/api/invoices") {
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody())
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }

        @Test
        fun `POST duplicate invoice returns 409 with existing ID`() =
            authIntegrationTest { client ->
                val invNum = "INV-DUP-RT"
                val createResp = client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(invoiceNumber = invNum))
                }
                assertEquals(HttpStatusCode.Created, createResp.status)
                val createdId = Json.parseToJsonElement(createResp.bodyAsText())
                    .jsonObject["id"]?.jsonPrimitive?.content

                val dupResp = client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(invoiceNumber = invNum))
                }
                assertEquals(HttpStatusCode.Conflict, dupResp.status)

                val body = Json.parseToJsonElement(dupResp.bodyAsText()).jsonObject
                val error = body["error"]?.jsonObject
                assertNotNull(error)
                val details = error["details"]?.jsonObject
                assertNotNull(details)
                assertEquals(createdId, details["existing_id"]?.jsonPrimitive?.content)
            }
    }

    @Nested
    inner class GetInvoiceById {

        @Test
        fun `GET invoices by ID returns 200 with invoice and lines`() =
            authIntegrationTest { client ->
                val createResponse = client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(invoiceNumber = "INV-GET-RT"))
                }
                val created = Json.parseToJsonElement(createResponse.bodyAsText()).jsonObject
                val invoiceId = created["id"]?.jsonPrimitive?.content

                val response = client.get("/api/invoices/$invoiceId") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(invoiceId, body["id"]?.jsonPrimitive?.content)
                assertEquals("INV-GET-RT", body["invoice_number"]?.jsonPrimitive?.content)
                assertNotNull(body["lines"]?.jsonArray)
                assertEquals(2, body["lines"]?.jsonArray?.size)
            }

        @Test
        fun `GET invoices by non-existent ID returns 404`() =
            authIntegrationTest { client ->
                val response = client.get("/api/invoices/${UUID.randomUUID()}") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
            }

        @Test
        fun `GET invoices by invalid UUID returns 400`() =
            authIntegrationTest { client ->
                val response = client.get("/api/invoices/not-a-uuid") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }

    @Nested
    inner class ListInvoices {

        @Test
        fun `GET invoices returns 200 with paginated list`() =
            authIntegrationTest { client ->
                client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(invoiceNumber = "INV-LIST-A"))
                }
                client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(invoiceNumber = "INV-LIST-B"))
                }

                val response = client.get("/api/invoices") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val items = body["items"]?.jsonArray
                assertNotNull(items)
                assertEquals(2, items.size)
            }

        @Test
        fun `GET invoices with vendor_id filter`() =
            authIntegrationTest { client ->
                val vendorId2 = UUID.randomUUID()
                transaction {
                    exec(
                        "INSERT INTO vendors (id, tenant_id, name, created_at, updated_at) VALUES " +
                            "('$vendorId2', '$tenantId', 'Second Vendor', now(), now())"
                    )
                }

                client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(vendorId = vendorId, invoiceNumber = "INV-FILT-V1"))
                }
                client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(vendorId = vendorId2, invoiceNumber = "INV-FILT-V2"))
                }

                val response = client.get("/api/invoices?vendor_id=$vendorId") {
                    header("X-API-Key", apiKey)
                }
                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val items = body["items"]?.jsonArray
                assertNotNull(items)
                assertEquals(1, items.size)
                assertEquals(
                    "INV-FILT-V1",
                    items[0].jsonObject["invoice_number"]?.jsonPrimitive?.content,
                )
            }

        @Test
        fun `GET invoices with status filter`() =
            authIntegrationTest { client ->
                client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(invoiceNumber = "INV-STAT-PENDING"))
                }
                val createResp2 = client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(invoiceNumber = "INV-STAT-PROCESSING"))
                }
                val invId = Json.parseToJsonElement(createResp2.bodyAsText())
                    .jsonObject["id"]?.jsonPrimitive?.content

                client.patch("/api/invoices/$invId/status") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"status": "processing"}""")
                }

                val response = client.get("/api/invoices?status=pending") {
                    header("X-API-Key", apiKey)
                }
                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val items = body["items"]?.jsonArray
                assertNotNull(items)
                assertEquals(1, items.size)
                assertEquals(
                    "INV-STAT-PENDING",
                    items[0].jsonObject["invoice_number"]?.jsonPrimitive?.content,
                )
            }

        @Test
        fun `GET invoices with pagination`() =
            authIntegrationTest { client ->
                repeat(5) { i ->
                    client.post("/api/invoices") {
                        header("X-API-Key", apiKey)
                        contentType(ContentType.Application.Json)
                        setBody(createInvoiceBody(invoiceNumber = "INV-PAG-$i"))
                    }
                }

                val page1 = client.get("/api/invoices?page_size=3") {
                    header("X-API-Key", apiKey)
                }
                val body1 = Json.parseToJsonElement(page1.bodyAsText()).jsonObject
                assertEquals(3, body1["items"]?.jsonArray?.size)
                assertTrue(body1["hasMore"]?.jsonPrimitive?.content?.toBoolean() == true)
                val nextCursor = body1["nextCursor"]?.jsonPrimitive?.content
                assertNotNull(nextCursor)

                val page2 = client.get("/api/invoices?page_size=3&cursor=$nextCursor") {
                    header("X-API-Key", apiKey)
                }
                val body2 = Json.parseToJsonElement(page2.bodyAsText()).jsonObject
                assertEquals(2, body2["items"]?.jsonArray?.size)
            }
    }

    @Nested
    inner class UpdateInvoiceStatus {

        @Test
        fun `PATCH invoices status returns 200 with updated invoice`() =
            authIntegrationTest { client ->
                val createResp = client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(invoiceNumber = "INV-PATCH-RT"))
                }
                val invId = Json.parseToJsonElement(createResp.bodyAsText())
                    .jsonObject["id"]?.jsonPrimitive?.content

                val response = client.patch("/api/invoices/$invId/status") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"status": "processing"}""")
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals("processing", body["status"]?.jsonPrimitive?.content)
            }

        @Test
        fun `PATCH invoices status with invalid transition returns 409`() =
            authIntegrationTest { client ->
                val createResp = client.post("/api/invoices") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createInvoiceBody(invoiceNumber = "INV-BAD-TRANS"))
                }
                val invId = Json.parseToJsonElement(createResp.bodyAsText())
                    .jsonObject["id"]?.jsonPrimitive?.content

                val response = client.patch("/api/invoices/$invId/status") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"status": "paid"}""")
                }
                assertEquals(HttpStatusCode.Conflict, response.status)
            }

        @Test
        fun `PATCH non-existent invoice returns 404`() =
            authIntegrationTest { client ->
                val response = client.patch("/api/invoices/${UUID.randomUUID()}/status") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"status": "processing"}""")
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
            }

        @Test
        fun `PATCH invoices status without auth returns 401`() =
            authIntegrationTest { client ->
                val response = client.patch("/api/invoices/${UUID.randomUUID()}/status") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"status": "processing"}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }
}
