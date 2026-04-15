package com.klevar.invoicerecon.reporting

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

/**
 * Tests for ReportRoutes — REST endpoints for aging, vendor performance,
 * and match summary reports.
 */
class ReportRoutesTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val apiKey = "ire_live_test_reports_${UUID.randomUUID()}"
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
                it[TenantTable.name] = "Report Routes Tenant"
                it[TenantTable.apiKeyHash] = hashApiKey(apiKey)
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            exec(
                "INSERT INTO vendors (id, tenant_id, name, code) VALUES " +
                    "('$vendorId', '$tenantId', 'Test Vendor', 'V-001')"
            )
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "status, invoice_date, due_date, subtotal, tax_amount, total_amount, " +
                    "match_confidence, created_at, updated_at) VALUES " +
                    "('${UUID.randomUUID()}', '$tenantId', '$vendorId', 'INV-RPT-001', " +
                    "'matched', '2026-04-01', '2026-04-30', 9000, 1000, 10000, " +
                    "0.900, now(), now())"
            )
        }
    }

    @Nested
    inner class AgingEndpoint {

        @Test
        fun `GET aging returns 200 with bucket data`() = authIntegrationTest { client ->
            val response = client.get("/api/reports/aging") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertNotNull(body["buckets"])
            assertNotNull(body["total_outstanding_cents"])
            assertNotNull(body["overdue_count"])
        }

        @Test
        fun `GET aging accepts vendor_id filter`() = authIntegrationTest { client ->
            val response = client.get("/api/reports/aging?vendor_id=$vendorId") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
        }

        @Test
        fun `GET aging accepts as_of parameter`() = authIntegrationTest { client ->
            val response = client.get("/api/reports/aging?as_of=2026-04-15") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
        }

        @Test
        fun `GET aging returns 401 without API key`() = authIntegrationTest { client ->
            val response = client.get("/api/reports/aging")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

        @Test
        fun `GET aging returns 400 for invalid as_of format`() = authIntegrationTest { client ->
            val response = client.get("/api/reports/aging?as_of=not-a-date") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.BadRequest, response.status)
        }
    }

    @Nested
    inner class VendorPerformanceEndpoint {

        @Test
        fun `GET vendor-performance returns 200`() = authIntegrationTest { client ->
            val response = client.get("/api/reports/vendor-performance") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertNotNull(body["vendors"])
        }

        @Test
        fun `GET vendor-performance accepts date range`() = authIntegrationTest { client ->
            val response = client.get(
                "/api/reports/vendor-performance?from=2026-01-01&to=2026-04-30"
            ) {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
        }

        @Test
        fun `GET vendor-performance returns 401 without API key`() = authIntegrationTest { client ->
            val response = client.get("/api/reports/vendor-performance")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }

        @Test
        fun `GET vendor-performance returns 400 for invalid date`() =
            authIntegrationTest { client ->
                val response = client.get("/api/reports/vendor-performance?from=bad-date") {
                    header("X-API-Key", apiKey)
                }

                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }

    @Nested
    inner class MatchSummaryEndpoint {

        @Test
        fun `GET match-summary returns 200`() = authIntegrationTest { client ->
            val response = client.get("/api/reports/match-summary") {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            assertNotNull(body["overall_match_rate_percent"])
            assertNotNull(body["total_invoices"])
            assertNotNull(body["confidence_distribution"])
            assertNotNull(body["discrepancy_breakdown"])
        }

        @Test
        fun `GET match-summary accepts date range`() = authIntegrationTest { client ->
            val response = client.get(
                "/api/reports/match-summary?from=2026-01-01&to=2026-04-30"
            ) {
                header("X-API-Key", apiKey)
            }

            assertEquals(HttpStatusCode.OK, response.status)
        }

        @Test
        fun `GET match-summary returns 401 without API key`() = authIntegrationTest { client ->
            val response = client.get("/api/reports/match-summary")
            assertEquals(HttpStatusCode.Unauthorized, response.status)
        }
    }
}
