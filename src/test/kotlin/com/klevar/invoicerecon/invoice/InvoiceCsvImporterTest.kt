package com.klevar.invoicerecon.invoice

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull

import io.ktor.client.request.*
import io.ktor.client.request.forms.*
import io.ktor.client.statement.*
import io.ktor.http.*

import kotlinx.serialization.json.Json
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
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for Invoice CSV import -- POST /api/invoices/import.
 * Atomic import: all rows succeed or entire file is rejected.
 * Groups lines by invoice_number, auto-calculates totals,
 * validates vendors, amounts, and runs duplicate detection.
 */
class InvoiceCsvImporterTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val apiKey = "ire_live_inv_csv_${UUID.randomUUID()}"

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
                it[TenantTable.name] = "Invoice CSV Test Tenant"
                it[TenantTable.apiKeyHash] = hashApiKey(apiKey)
                it[TenantTable.apiKeyPrefix] = apiKey.take(8)
                it[TenantTable.isActive] = true
            }
            exec(
                "INSERT INTO vendors (id, tenant_id, name, code, created_at, updated_at) VALUES " +
                    "('$vendorId', '$tenantId', 'CSV Test Vendor', 'VEND-001', now(), now())"
            )
        }
    }

    private fun validCsv(): String = """
invoice_number,vendor_code,invoice_date,due_date,currency,po_reference,item_code,description,quantity,unit_price,tax_rate
INV-CSV-001,VEND-001,2026-04-01,2026-05-01,USD,PO-001,ITEM-A,Widget A,10,5000,0.10
INV-CSV-001,VEND-001,2026-04-01,2026-05-01,USD,PO-001,ITEM-B,Widget B,5,8000,0.10
INV-CSV-002,VEND-001,2026-04-02,,EUR,,ITEM-C,Widget C,20,3000,0.00
    """.trimIndent()

    @Nested
    inner class SuccessfulImport {

        @Test
        fun `imports valid CSV with multiple invoices`() =
            authIntegrationTest { client ->
                val response = client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", validCsv().toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"invoices.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.OK, response.status)
                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(2, body["imported"]?.jsonPrimitive?.int)
            }

        @Test
        fun `groups lines by invoice_number into single invoice`() =
            authIntegrationTest { client ->
                val csv = """
invoice_number,vendor_code,invoice_date,due_date,currency,po_reference,item_code,description,quantity,unit_price,tax_rate
INV-GRP-001,VEND-001,2026-04-01,,USD,,ITEM-A,Widget A,10,5000,0.10
INV-GRP-001,VEND-001,2026-04-01,,USD,,ITEM-B,Widget B,5,8000,0.10
                """.trimIndent()

                client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"inv.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                // Verify 1 invoice created with 2 lines
                val listResponse = client.get("/api/invoices") {
                    header("X-API-Key", apiKey)
                }
                val body = Json.parseToJsonElement(listResponse.bodyAsText()).jsonObject
                val items = body["items"]?.jsonArray
                assertNotNull(items)
                assertEquals(1, items.size)

                // Get detail to check lines
                val invId = items[0].jsonObject["id"]?.jsonPrimitive?.content
                val detailResponse = client.get("/api/invoices/$invId") {
                    header("X-API-Key", apiKey)
                }
                val detail = Json.parseToJsonElement(detailResponse.bodyAsText()).jsonObject
                val lines = detail["lines"]?.jsonArray
                assertNotNull(lines)
                assertEquals(2, lines.size)
            }

        @Test
        fun `auto-calculates line totals and invoice totals`() =
            authIntegrationTest { client ->
                val csv = """
invoice_number,vendor_code,invoice_date,due_date,currency,po_reference,item_code,description,quantity,unit_price,tax_rate
INV-CALC-001,VEND-001,2026-04-01,,USD,,ITEM-A,Widget A,10,5000,0.10
                """.trimIndent()
                // line_total = 10 * 5000 = 50000
                // subtotal = 50000
                // tax_amount = 50000 * 0.10 = 5000
                // total_amount = 55000

                client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"inv.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                val listResponse = client.get("/api/invoices") {
                    header("X-API-Key", apiKey)
                }
                val items = Json.parseToJsonElement(listResponse.bodyAsText())
                    .jsonObject["items"]?.jsonArray
                assertNotNull(items)
                assertEquals(1, items.size)
                val inv = items[0].jsonObject
                assertEquals(50000L, inv["subtotal"]?.jsonPrimitive?.content?.toLong())
                assertEquals(5000L, inv["tax_amount"]?.jsonPrimitive?.content?.toLong())
                assertEquals(55000L, inv["total_amount"]?.jsonPrimitive?.content?.toLong())
            }

        @Test
        fun `sets source to csv`() =
            authIntegrationTest { client ->
                val csv = """
invoice_number,vendor_code,invoice_date,due_date,currency,po_reference,item_code,description,quantity,unit_price,tax_rate
INV-SRC-001,VEND-001,2026-04-01,,USD,,ITEM-A,Widget A,10,5000,0.00
                """.trimIndent()

                client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"inv.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                val listResponse = client.get("/api/invoices") {
                    header("X-API-Key", apiKey)
                }
                val items = Json.parseToJsonElement(listResponse.bodyAsText())
                    .jsonObject["items"]?.jsonArray
                assertNotNull(items)
                assertEquals("csv", items[0].jsonObject["source"]?.jsonPrimitive?.content)
            }

        @Test
        fun `extracts PO reference from descriptions when absent`() =
            authIntegrationTest { client ->
                val csv = """
invoice_number,vendor_code,invoice_date,due_date,currency,po_reference,item_code,description,quantity,unit_price,tax_rate
INV-POEX-001,VEND-001,2026-04-01,,USD,,ITEM-A,Widget for PO-12345 order,10,5000,0.00
                """.trimIndent()

                client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"inv.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                val listResponse = client.get("/api/invoices") {
                    header("X-API-Key", apiKey)
                }
                val items = Json.parseToJsonElement(listResponse.bodyAsText())
                    .jsonObject["items"]?.jsonArray
                assertNotNull(items)
                assertEquals("PO-12345", items[0].jsonObject["po_reference"]?.jsonPrimitive?.content)
            }
    }

    @Nested
    inner class AtomicRejection {

        @Test
        fun `rejects entire file if any row has invalid vendor_code`() =
            authIntegrationTest { client ->
                val csv = """
invoice_number,vendor_code,invoice_date,due_date,currency,po_reference,item_code,description,quantity,unit_price,tax_rate
INV-BAD-001,VEND-001,2026-04-01,,USD,,ITEM-A,Widget A,10,5000,0.00
INV-BAD-002,NONEXIST,2026-04-02,,USD,,ITEM-B,Widget B,5,8000,0.00
                """.trimIndent()

                val response = client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"inv.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.BadRequest, response.status)
                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val error = body["error"]?.jsonObject
                assertNotNull(error)
                assertEquals("IMPORT_FAILED", error["code"]?.jsonPrimitive?.content)

                // Verify NO invoices were created (atomic rejection)
                val listResponse = client.get("/api/invoices") {
                    header("X-API-Key", apiKey)
                }
                val listBody = Json.parseToJsonElement(listResponse.bodyAsText()).jsonObject
                assertEquals(0, listBody["items"]?.jsonArray?.size)
            }

        @Test
        fun `rejects entire file if required field missing`() =
            authIntegrationTest { client ->
                val csv = """
invoice_number,vendor_code,invoice_date,due_date,currency,po_reference,item_code,description,quantity,unit_price,tax_rate
,VEND-001,2026-04-01,,USD,,ITEM-A,Widget A,10,5000,0.00
                """.trimIndent()

                val response = client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"inv.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `rejects entire file with invalid quantity`() =
            authIntegrationTest { client ->
                val csv = """
invoice_number,vendor_code,invoice_date,due_date,currency,po_reference,item_code,description,quantity,unit_price,tax_rate
INV-INVQ-001,VEND-001,2026-04-01,,USD,,ITEM-A,Widget A,abc,5000,0.00
                """.trimIndent()

                val response = client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"inv.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `rejects entire file with invalid unit_price`() =
            authIntegrationTest { client ->
                val csv = """
invoice_number,vendor_code,invoice_date,due_date,currency,po_reference,item_code,description,quantity,unit_price,tax_rate
INV-INVP-001,VEND-001,2026-04-01,,USD,,ITEM-A,Widget A,10,not_a_price,0.00
                """.trimIndent()

                val response = client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"inv.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `returns all validation errors`() =
            authIntegrationTest { client ->
                val csv = """
invoice_number,vendor_code,invoice_date,due_date,currency,po_reference,item_code,description,quantity,unit_price,tax_rate
,VEND-001,2026-04-01,,USD,,ITEM-A,Widget A,10,5000,0.00
INV-ERR-002,NONEXIST,2026-04-02,,USD,,ITEM-B,Widget B,5,8000,0.00
                """.trimIndent()

                val response = client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"inv.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.BadRequest, response.status)
                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                val error = body["error"]?.jsonObject
                assertNotNull(error)
                val details = error["details"]
                assertNotNull(details)
            }
    }

    @Nested
    inner class EdgeCases {

        @Test
        fun `rejects empty CSV file`() =
            authIntegrationTest { client ->
                val response = client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", "".toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"empty.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `rejects CSV with only header row`() =
            authIntegrationTest { client ->
                val csv = "invoice_number,vendor_code,invoice_date,due_date,currency,po_reference,item_code,description,quantity,unit_price,tax_rate"

                val response = client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"header.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `requires authentication`() =
            authIntegrationTest { client ->
                val response = client.post("/api/invoices/import") {
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", validCsv().toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"inv.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }

        @Test
        fun `rejects duplicate invoice within same file`() =
            authIntegrationTest { client ->
                // First import
                val csv1 = """
invoice_number,vendor_code,invoice_date,due_date,currency,po_reference,item_code,description,quantity,unit_price,tax_rate
INV-DUP-001,VEND-001,2026-04-01,,USD,,ITEM-A,Widget A,10,5000,0.00
                """.trimIndent()

                client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv1.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"inv.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                // Second import with same invoice number
                val csv2 = """
invoice_number,vendor_code,invoice_date,due_date,currency,po_reference,item_code,description,quantity,unit_price,tax_rate
INV-DUP-001,VEND-001,2026-04-01,,USD,,ITEM-B,Widget B,5,8000,0.00
                """.trimIndent()

                val response = client.post("/api/invoices/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv2.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"inv.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }
}
