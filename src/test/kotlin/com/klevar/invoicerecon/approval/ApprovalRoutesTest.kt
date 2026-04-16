package com.klevar.invoicerecon.approval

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

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.auth.hashApiKey
import com.klevar.invoicerecon.discrepancy.createDiscrepancyTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.authIntegrationTest
import com.klevar.invoicerecon.invoice.createInvoiceTables
import com.klevar.invoicerecon.shared.AuditLogTable

/**
 * Tests for ApprovalRoutes -- REST endpoint integration tests.
 */
class ApprovalRoutesTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val apiKey = "ire_live_test_appr_routes_${UUID.randomUUID()}"
    private val invoiceId = UUID.randomUUID()

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable, AuditLogTable)
            createInvoiceTables()
            createDiscrepancyTable()
            createApprovalTable()
            exec("DELETE FROM approval_requests")
            exec("DELETE FROM discrepancies")
            exec("DELETE FROM audit_log")
            exec("DELETE FROM invoice_lines")
            exec("DELETE FROM invoices")
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "Appr Routes Tenant"
                it[TenantTable.apiKeyHash] = hashApiKey(apiKey)
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "status, invoice_date, subtotal, tax_amount, total_amount, " +
                    "match_confidence, created_at, updated_at) VALUES " +
                    "('$invoiceId', '$tenantId', '$vendorId', 'INV-RT-001', " +
                    "'matched', '2026-04-01', 5000, 500, 5500, 0.980, now(), now())"
            )
        }
    }

    /** Insert a pending approval via raw SQL and return its ID. */
    private fun seedApproval(
        status: String = ApprovalStatus.PENDING,
        approvalType: String = ApprovalType.ESCALATED,
        amountCents: Long = 55000L,
    ): UUID {
        val id = UUID.randomUUID()
        val invId = UUID.randomUUID()
        transaction {
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "status, invoice_date, subtotal, tax_amount, total_amount, " +
                    "match_confidence, created_at, updated_at) VALUES " +
                    "('$invId', '$tenantId', '$vendorId', 'INV-SEED-$id', " +
                    "'matched', '2026-04-01', 50000, 5000, $amountCents, 0.600, now(), now())"
            )
            exec(
                "INSERT INTO approval_requests (id, tenant_id, invoice_id, status, " +
                    "approval_type, amount_cents, currency, requested_at, " +
                    "created_at, updated_at) VALUES " +
                    "('$id', '$tenantId', '$invId', '$status', " +
                    "'$approvalType', $amountCents, 'EUR', now(), now(), now())"
            )
        }
        return id
    }

    @Nested
    inner class ListEndpoint {

        @Test
        fun `GET approvals returns 200 with list`() = authIntegrationTest { client ->
            seedApproval()
            seedApproval()

            val response = client.get("/api/approvals") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val items = body["items"]?.jsonArray
            assertNotNull(items)
            assertEquals(2, items.size)
        }

        @Test
        fun `GET approvals filters by status`() = authIntegrationTest { client ->
            seedApproval(status = ApprovalStatus.PENDING)
            seedApproval(status = ApprovalStatus.APPROVED)

            val response = client.get("/api/approvals?status=pending") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val items = body["items"]?.jsonArray
            assertNotNull(items)
            assertEquals(1, items.size)
        }

        @Test
        fun `GET approvals returns 401 without API key`() = authIntegrationTest { client ->
            val response = client.get("/api/approvals")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

        @Test
        fun `GET approvals supports pagination`() = authIntegrationTest { client ->
            repeat(5) { seedApproval() }

            val response = client.get("/api/approvals?page_size=3") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val items = body["items"]?.jsonArray
            assertNotNull(items)
            assertEquals(3, items.size)
            assertTrue(body["hasMore"]?.jsonPrimitive?.content?.toBoolean() == true)
        }
    }

    @Nested
    inner class GetByIdEndpoint {

        @Test
        fun `GET approval by id returns 200`() = authIntegrationTest { client ->
            val id = seedApproval()

            val response = client.get("/api/approvals/$id") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(id.toString(), body["id"]?.jsonPrimitive?.content)
        }

        @Test
        fun `GET approval by id returns 404 for non-existent`() =
            authIntegrationTest { client ->
                val response = client.get("/api/approvals/${UUID.randomUUID()}") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
            }

        @Test
        fun `GET approval by id returns 400 for invalid UUID`() =
            authIntegrationTest { client ->
                val response = client.get("/api/approvals/not-a-uuid") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }

    @Nested
    inner class ApproveEndpoint {

        @Test
        fun `POST approve returns 200`() = authIntegrationTest { client ->
            val id = seedApproval()

            val response = client.post("/api/approvals/$id/approve") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody("""{"reason":"Looks good","decided_by":"admin"}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("approved", body["status"]?.jsonPrimitive?.content)
            assertEquals("Looks good", body["reason"]?.jsonPrimitive?.content)
        }

        @Test
        fun `POST approve returns 404 for non-existent`() = authIntegrationTest { client ->
            val response = client.post("/api/approvals/${UUID.randomUUID()}/approve") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody("""{"reason":"OK"}""")
            }
            assertEquals(HttpStatusCode.NotFound, response.status)
        }

        @Test
        fun `POST approve returns 400 for already approved`() = authIntegrationTest { client ->
            val id = seedApproval(status = ApprovalStatus.APPROVED)

            val response = client.post("/api/approvals/$id/approve") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody("""{"reason":"Again"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
        }

        @Test
        fun `POST approve returns 400 for invalid UUID`() = authIntegrationTest { client ->
            val response = client.post("/api/approvals/not-a-uuid/approve") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody("""{"reason":"OK"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
        }
    }

    @Nested
    inner class RejectEndpoint {

        @Test
        fun `POST reject returns 200`() = authIntegrationTest { client ->
            val id = seedApproval()

            val response = client.post("/api/approvals/$id/reject") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody("""{"reason":"Bad invoice","decided_by":"finance-mgr"}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("rejected", body["status"]?.jsonPrimitive?.content)
            assertEquals("Bad invoice", body["reason"]?.jsonPrimitive?.content)
        }

        @Test
        fun `POST reject returns 404 for non-existent`() = authIntegrationTest { client ->
            val response = client.post("/api/approvals/${UUID.randomUUID()}/reject") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody("""{"reason":"No"}""")
            }
            assertEquals(HttpStatusCode.NotFound, response.status)
        }

        @Test
        fun `POST reject returns 400 for already rejected`() = authIntegrationTest { client ->
            val id = seedApproval(status = ApprovalStatus.REJECTED)

            val response = client.post("/api/approvals/$id/reject") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody("""{"reason":"Again"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
        }
    }
}
