package com.klevar.invoicerecon.discrepancy

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import io.ktor.client.call.*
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.auth.hashApiKey
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.authIntegrationTest
import com.klevar.invoicerecon.invoice.createInvoiceTables
import com.klevar.invoicerecon.shared.AuditLogTable

/**
 * Tests for DiscrepancyRoutes -- REST endpoint integration tests.
 */
class DiscrepancyRoutesTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val apiKey = "ire_live_test_disc_routes_${UUID.randomUUID()}"
    private val invoiceId = UUID.randomUUID()

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable, AuditLogTable)
            createInvoiceTables()
            createDiscrepancyTable()
            exec("DELETE FROM discrepancies")
            exec("DELETE FROM audit_log")
            exec("DELETE FROM invoice_lines")
            exec("DELETE FROM invoices")
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "Disc Routes Tenant"
                it[TenantTable.apiKeyHash] = hashApiKey(apiKey)
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "invoice_date, subtotal, tax_amount, total_amount, created_at, updated_at) VALUES " +
                    "('$invoiceId', '$tenantId', '${UUID.randomUUID()}', 'INV-RT-001', " +
                    "'2026-04-01', 10000, 1000, 11000, now(), now())"
            )
        }
    }

    /** Insert a discrepancy via raw SQL and return its ID. */
    private fun seedDiscrepancy(
        type: String = DiscrepancyType.PRICE_MISMATCH,
        severity: String = DiscrepancySeverity.MEDIUM,
        status: String = DiscrepancyStatus.OPEN,
        amountCents: Long = 5000L,
    ): UUID {
        val id = UUID.randomUUID()
        transaction {
            exec(
                "INSERT INTO discrepancies (id, tenant_id, invoice_id, type, severity, " +
                    "status, amount_cents, currency, description, created_at, updated_at) VALUES " +
                    "('$id', '$tenantId', '$invoiceId', '$type', '$severity', " +
                    "'$status', $amountCents, 'EUR', 'Test discrepancy', now(), now())"
            )
        }
        return id
    }

    @Nested
    inner class ListEndpoint {

        @Test
        fun `GET discrepancies returns 200 with list`() = authIntegrationTest { client ->
            seedDiscrepancy()
            seedDiscrepancy(type = DiscrepancyType.NO_PO)

            val response = client.get("/api/discrepancies") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val items = body["items"]?.jsonArray
            assertNotNull(items)
            assertEquals(2, items.size)
        }

        @Test
        fun `GET discrepancies filters by status`() = authIntegrationTest { client ->
            seedDiscrepancy(status = DiscrepancyStatus.OPEN)
            seedDiscrepancy(status = DiscrepancyStatus.RESOLVED)

            val response = client.get("/api/discrepancies?status=open") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val items = body["items"]?.jsonArray
            assertNotNull(items)
            assertEquals(1, items.size)
        }

        @Test
        fun `GET discrepancies filters by severity`() = authIntegrationTest { client ->
            seedDiscrepancy(severity = DiscrepancySeverity.LOW)
            seedDiscrepancy(severity = DiscrepancySeverity.HIGH)

            val response = client.get("/api/discrepancies?severity=high") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            val items = body["items"]?.jsonArray
            assertNotNull(items)
            assertEquals(1, items.size)
        }

        @Test
        fun `GET discrepancies returns 401 without API key`() = authIntegrationTest { client ->
            val response = client.get("/api/discrepancies")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

        @Test
        fun `GET discrepancies supports pagination`() = authIntegrationTest { client ->
            repeat(5) { seedDiscrepancy() }

            val response = client.get("/api/discrepancies?page_size=3") {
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
        fun `GET discrepancies by id returns 200`() = authIntegrationTest { client ->
            val id = seedDiscrepancy()

            val response = client.get("/api/discrepancies/$id") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(id.toString(), body["id"]?.jsonPrimitive?.content)
        }

        @Test
        fun `GET discrepancies by id returns 404 for non-existent`() =
            authIntegrationTest { client ->
                val response = client.get("/api/discrepancies/${UUID.randomUUID()}") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
            }

        @Test
        fun `GET discrepancies by id returns 400 for invalid UUID`() =
            authIntegrationTest { client ->
                val response = client.get("/api/discrepancies/not-a-uuid") {
                    header("X-API-Key", apiKey)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }

    @Nested
    inner class PatchEndpoint {

        @Test
        fun `PATCH discrepancies resolves with notes`() = authIntegrationTest { client ->
            val id = seedDiscrepancy()

            val response = client.patch("/api/discrepancies/$id") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody("""{"status":"resolved","resolution_notes":"Fixed","resolved_by":"admin"}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("resolved", body["status"]?.jsonPrimitive?.content)
            assertEquals("Fixed", body["resolution_notes"]?.jsonPrimitive?.content)
        }

        @Test
        fun `PATCH discrepancies waives with justification`() = authIntegrationTest { client ->
            val id = seedDiscrepancy()

            val response = client.patch("/api/discrepancies/$id") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody(
                    """{"status":"waived","resolution_notes":"Acceptable","resolved_by":"mgr"}"""
                )
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("waived", body["status"]?.jsonPrimitive?.content)
        }

        @Test
        fun `PATCH discrepancies escalates`() = authIntegrationTest { client ->
            val id = seedDiscrepancy()

            val response = client.patch("/api/discrepancies/$id") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody("""{"status":"escalated"}""")
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals("escalated", body["status"]?.jsonPrimitive?.content)
        }

        @Test
        fun `PATCH discrepancies returns 404 for non-existent`() =
            authIntegrationTest { client ->
                val response = client.patch("/api/discrepancies/${UUID.randomUUID()}") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"status":"resolved","resolution_notes":"X","resolved_by":"a"}""")
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
            }

        @Test
        fun `PATCH discrepancies returns 400 for invalid transition`() =
            authIntegrationTest { client ->
                val id = seedDiscrepancy(status = DiscrepancyStatus.RESOLVED)

                val response = client.patch("/api/discrepancies/$id") {
                    header("X-API-Key", apiKey)
                    contentType(ContentType.Application.Json)
                    setBody("""{"status":"open"}""")
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }
}
