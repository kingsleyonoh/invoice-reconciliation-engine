package com.klevar.invoicerecon.matching

import java.math.BigDecimal
import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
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

import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import com.klevar.invoicerecon.approval.ApprovalTable
import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.auth.hashApiKey
import com.klevar.invoicerecon.discrepancy.DiscrepancyTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.authIntegrationTest
import com.klevar.invoicerecon.invoice.InvoiceLineTable
import com.klevar.invoicerecon.invoice.InvoiceStatus
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.receipt.GoodsReceiptLineTable
import com.klevar.invoicerecon.receipt.GoodsReceiptTable
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for MatchingRoutes — REST endpoints for triggering and querying match runs.
 *
 * POST /api/match/run
 * GET /api/match/runs
 * GET /api/match/runs/:id
 */
class MatchingRoutesTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private val testApiKey = "ire_live_routes_test_${UUID.randomUUID()}"

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable, PurchaseOrderTable,
                PurchaseOrderLineTable, GoodsReceiptTable,
                GoodsReceiptLineTable, InvoiceTable, InvoiceLineTable,
                MatchRunTable, MatchResultTable, DiscrepancyTable,
                ApprovalTable, AuditLogTable,
            )
            AuditLogTable.deleteAll()
            ApprovalTable.deleteAll()
            DiscrepancyTable.deleteAll()
            MatchResultTable.deleteAll()
            MatchRunTable.deleteAll()
            GoodsReceiptLineTable.deleteAll()
            GoodsReceiptTable.deleteAll()
            InvoiceLineTable.deleteAll()
            InvoiceTable.deleteAll()
            PurchaseOrderLineTable.deleteAll()
            PurchaseOrderTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()

            TenantTable.insert {
                it[id] = testTenantId
                it[name] = "Routes Test Tenant"
                it[apiKeyHash] = hashApiKey(testApiKey)
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "Routes Test Vendor"
            }
        }
    }

    private fun insertTestData(): Triple<UUID, UUID, UUID> {
        val poId = UUID.randomUUID()
        val poLineId = UUID.randomUUID()
        val invId = UUID.randomUUID()
        val invLineId = UUID.randomUUID()
        val receiptId = UUID.randomUUID()
        val receiptLineId = UUID.randomUUID()

        transaction {
            PurchaseOrderTable.insert {
                it[id] = poId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[poNumber] = "PO-ROUTE-001"
                it[totalAmount] = 100000L
                it[issuedDate] = LocalDate(2026, 1, 15)
            }
            PurchaseOrderLineTable.insert {
                it[id] = poLineId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = poId
                it[lineNumber] = 1
                it[itemCode] = "ITEM-A"
                it[description] = "Widget A"
                it[quantity] = BigDecimal("10.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 100000L
            }
            GoodsReceiptTable.insert {
                it[id] = receiptId
                it[tenantId] = testTenantId
                it[purchaseOrderId] = poId
                it[receiptNumber] = "REC-ROUTE-001"
                it[receivedDate] = LocalDate(2026, 1, 20)
            }
            GoodsReceiptLineTable.insert {
                it[id] = receiptLineId
                it[tenantId] = testTenantId
                it[goodsReceiptId] = receiptId
                it[GoodsReceiptLineTable.poLineId] = poLineId
                it[quantity] = BigDecimal("10.0000")
            }
            InvoiceTable.insert {
                it[id] = invId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[invoiceNumber] = "INV-ROUTE-001"
                it[status] = InvoiceStatus.PENDING
                it[invoiceDate] = LocalDate(2026, 2, 1)
                it[currency] = "EUR"
                it[subtotal] = 100000L
                it[taxAmount] = 0L
                it[totalAmount] = 100000L
                it[poReference] = "PO-ROUTE-001"
            }
            InvoiceLineTable.insert {
                it[id] = invLineId
                it[tenantId] = testTenantId
                it[invoiceId] = invId
                it[lineNumber] = 1
                it[itemCode] = "ITEM-A"
                it[description] = "Widget A"
                it[quantity] = BigDecimal("10.0000")
                it[unitPrice] = 10000L
                it[lineTotal] = 100000L
            }
        }
        return Triple(poId, invId, invLineId)
    }

    @Nested
    inner class PostMatchRun {

        @Test
        fun `POST match run returns 200 with match_run_id`() = authIntegrationTest { client ->
            val (_, invId, _) = insertTestData()

            val response = client.post("/api/match/run") {
                header("X-API-Key", testApiKey)
                contentType(ContentType.Application.Json)
                setBody("""{"invoice_ids":["$invId"]}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertNotNull(body["match_run_id"])
        }

        @Test
        fun `POST match run with empty body matches all pending`() = authIntegrationTest { client ->
            insertTestData()

            val response = client.post("/api/match/run") {
                header("X-API-Key", testApiKey)
                contentType(ContentType.Application.Json)
                setBody("{}")
            }

            assertEquals(HttpStatusCode.OK, response.status)
        }

        @Test
        fun `POST match run returns 401 without API key`() = authIntegrationTest { client ->
            val response = client.post("/api/match/run") {
                contentType(ContentType.Application.Json)
                setBody("{}")
            }

            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }
    }

    @Nested
    inner class GetMatchRuns {

        @Test
        fun `GET match runs returns paginated list`() = authIntegrationTest { client ->
            val (_, invId, _) = insertTestData()

            // Trigger a match run first
            client.post("/api/match/run") {
                header("X-API-Key", testApiKey)
                contentType(ContentType.Application.Json)
                setBody("""{"invoice_ids":["$invId"]}""")
            }

            val response = client.get("/api/match/runs") {
                header("X-API-Key", testApiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertNotNull(body["items"])
            assertTrue(body["items"]!!.jsonArray.isNotEmpty())
        }

        @Test
        fun `GET match runs with status filter`() = authIntegrationTest { client ->
            val (_, invId, _) = insertTestData()

            client.post("/api/match/run") {
                header("X-API-Key", testApiKey)
                contentType(ContentType.Application.Json)
                setBody("""{"invoice_ids":["$invId"]}""")
            }

            val response = client.get("/api/match/runs?status=completed") {
                header("X-API-Key", testApiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val items = body["items"]!!.jsonArray
            items.forEach { item ->
                assertEquals(
                    "completed",
                    item.jsonObject["status"]!!.jsonPrimitive.content,
                )
            }
        }

        @Test
        fun `GET match runs returns 401 without API key`() = authIntegrationTest { client ->
            val response = client.get("/api/match/runs")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }
    }

    @Nested
    inner class GetMatchRunById {

        @Test
        fun `GET match run by ID returns run with match results`() = authIntegrationTest { client ->
            val (_, invId, _) = insertTestData()

            val postResponse = client.post("/api/match/run") {
                header("X-API-Key", testApiKey)
                contentType(ContentType.Application.Json)
                setBody("""{"invoice_ids":["$invId"]}""")
            }
            val postBody = Json.parseToJsonElement(postResponse.bodyAsText()).jsonObject
            val runId = postBody["match_run_id"]!!.jsonPrimitive.content

            val response = client.get("/api/match/runs/$runId") {
                header("X-API-Key", testApiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(runId, body["id"]!!.jsonPrimitive.content)
            assertNotNull(body["match_results"])
        }

        @Test
        fun `GET match run with invalid ID returns 404`() = authIntegrationTest { client ->
            val response = client.get("/api/match/runs/${UUID.randomUUID()}") {
                header("X-API-Key", testApiKey)
            }

            assertEquals(HttpStatusCode.NotFound, response.status)
        }

        @Test
        fun `GET match run with bad UUID format returns 400`() = authIntegrationTest { client ->
            val response = client.get("/api/match/runs/not-a-uuid") {
                header("X-API-Key", testApiKey)
            }

            assertEquals(HttpStatusCode.BadRequest, response.status)
        }
    }
}
