package com.klevar.invoicerecon.stats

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
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.auth.hashApiKey
import com.klevar.invoicerecon.discrepancy.createDiscrepancyTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.authIntegrationTest
import com.klevar.invoicerecon.invoice.createInvoiceTables
import com.klevar.invoicerecon.reporting.createMatchRunsTable
import com.klevar.invoicerecon.reporting.createMatchResultsTable
import com.klevar.invoicerecon.reporting.createVendorsTable

/**
 * Tests for StatsRoutes — GET /api/stats endpoint returning
 * operational dashboard metrics.
 */
class StatsRoutesTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val tenantId2 = UUID.randomUUID()
    private val apiKey = "ire_live_test_stats_${UUID.randomUUID()}"
    private val vendorId = UUID.randomUUID()

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable)
            createInvoiceTables()
            createVendorsTable()
            createMatchRunsTable()
            createMatchResultsTable()
            createDiscrepancyTable()
            exec("DELETE FROM match_results")
            exec("DELETE FROM match_runs")
            exec("DELETE FROM discrepancies")
            exec("DELETE FROM invoice_lines")
            exec("DELETE FROM invoices")
            exec("DELETE FROM vendors")
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "Stats Test Tenant"
                it[TenantTable.apiKeyHash] = hashApiKey(apiKey)
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            TenantTable.insert {
                it[TenantTable.id] = tenantId2
                it[TenantTable.name] = "Other Tenant"
                it[TenantTable.apiKeyHash] = hashApiKey("ire_live_other_${UUID.randomUUID()}")
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            exec(
                "INSERT INTO vendors (id, tenant_id, name) VALUES " +
                    "('$vendorId', '$tenantId', 'Stats Vendor')"
            )
        }
    }

    private fun insertInvoice(
        tenantId: UUID = this.tenantId,
        vendorId: UUID = this.vendorId,
        status: String = "pending",
        matchConfidence: String? = null,
        dueDate: String? = null,
        invoiceDate: String = "2026-04-01",
        createdAt: String = "now()",
    ): UUID {
        val id = UUID.randomUUID()
        transaction {
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "status, invoice_date, due_date, subtotal, tax_amount, total_amount, " +
                    "match_confidence, created_at, updated_at) VALUES " +
                    "('$id', '$tenantId', '$vendorId', 'INV-${UUID.randomUUID().toString().take(8)}', " +
                    "'$status', '$invoiceDate', ${if (dueDate != null) "'$dueDate'" else "NULL"}, " +
                    "9000, 1000, 10000, " +
                    "${if (matchConfidence != null) matchConfidence else "NULL"}, $createdAt, now())"
            )
        }
        return id
    }

    private fun insertDiscrepancy(
        invoiceId: UUID,
        status: String = "open",
    ) {
        transaction {
            exec(
                "INSERT INTO discrepancies (id, tenant_id, invoice_id, type, severity, " +
                    "status, amount_cents, currency, description, created_at, updated_at) VALUES " +
                    "('${UUID.randomUUID()}', '$tenantId', '$invoiceId', 'price_mismatch', " +
                    "'medium', '$status', 500, 'EUR', 'Test', now(), now())"
            )
        }
    }

    private fun insertMatchRun(durationMs: Int = 500) {
        transaction {
            exec(
                "INSERT INTO match_runs (id, tenant_id, status, trigger_source, " +
                    "invoices_processed, lines_matched, lines_unmatched, discrepancies_found, " +
                    "duration_ms, started_at, created_at) VALUES " +
                    "('${UUID.randomUUID()}', '$tenantId', 'completed', 'manual', 1, 5, 0, 0, " +
                    "$durationMs, now(), now())"
            )
        }
    }

    @Nested
    inner class BasicStats {

        @Test
        fun `GET stats returns 200 with all fields`() = authIntegrationTest { client ->
            val response = client.get("/api/stats") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertNotNull(body["pending_invoices"])
            assertNotNull(body["match_rate_percent"])
            assertNotNull(body["open_discrepancies"])
            assertNotNull(body["avg_processing_ms"])
            assertNotNull(body["overdue_count"])
        }

        @Test
        fun `GET stats returns correct pending invoice count`() = authIntegrationTest { client ->
            insertInvoice(status = "pending")
            insertInvoice(status = "pending")
            insertInvoice(status = "matched")

            val response = client.get("/api/stats") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(2, body["pending_invoices"]?.jsonPrimitive?.long?.toInt())
        }

        @Test
        fun `GET stats returns correct open discrepancy count`() = authIntegrationTest { client ->
            val inv1 = insertInvoice(status = "matched")
            val inv2 = insertInvoice(status = "matched")
            insertDiscrepancy(inv1, status = "open")
            insertDiscrepancy(inv2, status = "open")
            insertDiscrepancy(inv2, status = "resolved")

            val response = client.get("/api/stats") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(2, body["open_discrepancies"]?.jsonPrimitive?.long?.toInt())
        }

        @Test
        fun `GET stats returns overdue count`() = authIntegrationTest { client ->
            insertInvoice(status = "pending", dueDate = "2026-01-01") // overdue
            insertInvoice(status = "pending", dueDate = "2026-12-31") // not overdue

            val response = client.get("/api/stats") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(1, body["overdue_count"]?.jsonPrimitive?.long?.toInt())
        }

        @Test
        fun `GET stats returns avg processing ms`() = authIntegrationTest { client ->
            insertMatchRun(durationMs = 400)
            insertMatchRun(durationMs = 600)

            val response = client.get("/api/stats") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertNotNull(body["avg_processing_ms"])
        }
    }

    @Nested
    inner class Auth {

        @Test
        fun `GET stats returns 401 without API key`() = authIntegrationTest { client ->
            val response = client.get("/api/stats")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }
    }

    @Nested
    inner class TenantIsolation {

        @Test
        fun `GET stats does not include data from other tenants`() = authIntegrationTest { client ->
            insertInvoice(status = "pending")
            // Other tenant data
            val otherVendor = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO vendors (id, tenant_id, name) VALUES " +
                        "('$otherVendor', '$tenantId2', 'Other')"
                )
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "created_at, updated_at) VALUES " +
                        "('${UUID.randomUUID()}', '$tenantId2', '$otherVendor', 'INV-OTHER', " +
                        "'pending', '2026-04-01', 9000, 1000, 10000, now(), now())"
                )
            }

            val response = client.get("/api/stats") {
                header("X-API-Key", apiKey)
            }

            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertEquals(1, body["pending_invoices"]?.jsonPrimitive?.long?.toInt())
        }
    }

    @Nested
    inner class Windows {

        @Test
        fun `GET stats includes 7-day and 30-day windows`() = authIntegrationTest { client ->
            insertInvoice(status = "matched", matchConfidence = "0.900")

            val response = client.get("/api/stats") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertNotNull(body["window_7d"])
            assertNotNull(body["window_30d"])
        }
    }
}
