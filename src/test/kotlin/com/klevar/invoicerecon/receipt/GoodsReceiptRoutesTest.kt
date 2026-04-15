package com.klevar.invoicerecon.receipt

import java.math.BigDecimal
import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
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
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderStatus
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for GoodsReceiptRoutes -- REST API endpoints for goods receipt CRUD.
 * Verifies HTTP status codes, request/response formats, and auth.
 */
class GoodsReceiptRoutesTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val poId = UUID.randomUUID()
    private val poLineId1 = UUID.randomUUID()
    private val poLineId2 = UUID.randomUUID()
    private val apiKey = "ire_live_receipt_routes_${UUID.randomUUID()}"

    @BeforeEach
    fun setup() {
        ensureDatabase()
        clearRateLimitState()
        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable,
                PurchaseOrderTable, PurchaseOrderLineTable,
                GoodsReceiptTable, GoodsReceiptLineTable,
                AuditLogTable,
            )
            AuditLogTable.deleteAll()
            GoodsReceiptLineTable.deleteAll()
            GoodsReceiptTable.deleteAll()
            PurchaseOrderLineTable.deleteAll()
            PurchaseOrderTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()

            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "Receipt Routes Tenant"
                it[TenantTable.apiKeyHash] = hashApiKey(apiKey)
                it[TenantTable.apiKeyPrefix] = apiKey.take(8)
                it[TenantTable.isActive] = true
            }
            VendorTable.insert {
                it[id] = vendorId
                it[tenantId] = this@GoodsReceiptRoutesTest.tenantId
                it[name] = "Receipt Routes Vendor"
            }
            PurchaseOrderTable.insert {
                it[id] = poId
                it[tenantId] = this@GoodsReceiptRoutesTest.tenantId
                it[vendorId] = this@GoodsReceiptRoutesTest.vendorId
                it[poNumber] = "PO-RT-001"
                it[issuedDate] = LocalDate(2026, 4, 1)
                it[totalAmount] = 90000L
                it[status] = PurchaseOrderStatus.OPEN
            }
            PurchaseOrderLineTable.insert {
                it[id] = poLineId1
                it[tenantId] = this@GoodsReceiptRoutesTest.tenantId
                it[purchaseOrderId] = poId
                it[lineNumber] = 1
                it[description] = "Widget A"
                it[quantity] = BigDecimal("10.0000")
                it[unitPrice] = 5000L
                it[lineTotal] = 50000L
            }
            PurchaseOrderLineTable.insert {
                it[id] = poLineId2
                it[tenantId] = this@GoodsReceiptRoutesTest.tenantId
                it[purchaseOrderId] = poId
                it[lineNumber] = 2
                it[description] = "Widget B"
                it[quantity] = BigDecimal("5.0000")
                it[unitPrice] = 8000L
                it[lineTotal] = 40000L
            }
        }
    }

    private fun createReceiptBody(
        receiptNumber: String = "GR-RT-${UUID.randomUUID().toString().take(8)}",
    ): String = """{
        "purchase_order_id": "$poId",
        "receipt_number": "$receiptNumber",
        "received_date": "2026-04-10",
        "received_by": "John Doe",
        "lines": [
            {
                "po_line_id": "$poLineId1",
                "quantity": "5.0000"
            }
        ]
    }"""

    @Nested
    inner class CreateGoodsReceipt {

        @Test
        fun `POST goods-receipts returns 201 with created receipt`() =
            authIntegrationTest { client ->
                val response = client.post("/api/goods-receipts") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createReceiptBody(receiptNumber = "GR-CREATE-RT"))
                }
                assertEquals(HttpStatusCode.Created, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertNotNull(body["id"])
                assertEquals("GR-CREATE-RT", body["receipt_number"]?.jsonPrimitive?.content)
                assertEquals(poId.toString(), body["purchase_order_id"]?.jsonPrimitive?.content)

                val lines = body["lines"]?.jsonArray
                assertNotNull(lines)
                assertEquals(1, lines.size)
            }

        @Test
        fun `POST goods-receipts with invalid PO returns 400`() =
            authIntegrationTest { client ->
                val body = """{
                    "purchase_order_id": "${UUID.randomUUID()}",
                    "receipt_number": "GR-BAD-PO",
                    "received_date": "2026-04-10",
                    "lines": [{"po_line_id": "$poLineId1", "quantity": "5.0000"}]
                }"""
                val response = client.post("/api/goods-receipts") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `POST goods-receipts with empty lines returns 400`() =
            authIntegrationTest { client ->
                val body = """{
                    "purchase_order_id": "$poId",
                    "receipt_number": "GR-NO-LINES",
                    "received_date": "2026-04-10",
                    "lines": []
                }"""
                val response = client.post("/api/goods-receipts") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `POST goods-receipts without auth returns 401`() =
            authIntegrationTest { client ->
                val response = client.post("/api/goods-receipts") {
                    contentType(ContentType.Application.Json)
                    setBody(createReceiptBody())
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }

    @Nested
    inner class GetGoodsReceiptById {

        @Test
        fun `GET goods-receipts by ID returns 200 with receipt and lines`() =
            authIntegrationTest { client ->
                val createResponse = client.post("/api/goods-receipts") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createReceiptBody(receiptNumber = "GR-GET-RT"))
                }
                val created = Json.parseToJsonElement(createResponse.bodyAsText()).jsonObject
                val receiptId = created["id"]?.jsonPrimitive?.content

                val response = client.get("/api/goods-receipts/$receiptId") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(receiptId, body["id"]?.jsonPrimitive?.content)
                assertEquals("GR-GET-RT", body["receipt_number"]?.jsonPrimitive?.content)
                assertNotNull(body["lines"]?.jsonArray)
                assertEquals(1, body["lines"]?.jsonArray?.size)
            }

        @Test
        fun `GET goods-receipts by non-existent ID returns 404`() =
            authIntegrationTest { client ->
                val response = client.get("/api/goods-receipts/${UUID.randomUUID()}") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
            }

        @Test
        fun `GET goods-receipts by invalid UUID returns 400`() =
            authIntegrationTest { client ->
                val response = client.get("/api/goods-receipts/not-a-uuid") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }

    @Nested
    inner class ListGoodsReceipts {

        @Test
        fun `GET goods-receipts returns 200 with paginated list`() =
            authIntegrationTest { client ->
                client.post("/api/goods-receipts") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createReceiptBody(receiptNumber = "GR-LIST-A"))
                }
                client.post("/api/goods-receipts") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createReceiptBody(receiptNumber = "GR-LIST-B"))
                }

                val response = client.get("/api/goods-receipts") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.OK, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val items = body["items"]?.jsonArray
                assertNotNull(items)
                assertEquals(2, items.size)
            }

        @Test
        fun `GET goods-receipts with po_id filter`() =
            authIntegrationTest { client ->
                client.post("/api/goods-receipts") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody(createReceiptBody(receiptNumber = "GR-PO-FILT"))
                }

                val response = client.get("/api/goods-receipts?po_id=$poId") {
                    header("X-API-Key", apiKey)
                }
                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val items = body["items"]?.jsonArray
                assertNotNull(items)
                assertEquals(1, items.size)
            }

        @Test
        fun `GET goods-receipts with invalid po_id returns 400`() =
            authIntegrationTest { client ->
                val response = client.get("/api/goods-receipts?po_id=not-a-uuid") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }
}
