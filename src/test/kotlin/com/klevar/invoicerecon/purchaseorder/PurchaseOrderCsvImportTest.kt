package com.klevar.invoicerecon.purchaseorder

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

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
 * Tests for PO CSV import -- POST /api/purchase-orders/import.
 * Atomic import: all rows succeed or entire file is rejected.
 */
class PurchaseOrderCsvImportTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val apiKey = "ire_live_csv_import_${UUID.randomUUID()}"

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
                it[TenantTable.name] = "CSV Import Test Tenant"
                it[TenantTable.apiKeyHash] = hashApiKey(apiKey)
                it[TenantTable.apiKeyPrefix] = apiKey.take(8)
                it[TenantTable.isActive] = true
            }
            exec(
                "INSERT INTO vendors (id, tenant_id, name, code, created_at, updated_at) VALUES " +
                    "('$vendorId', '$tenantId', 'CSV Vendor', 'VEND-001', now(), now())"
            )
        }
    }

    private fun validCsv(): String = """
po_number,vendor_code,issued_date,expected_date,currency,item_code,description,quantity,unit_price
PO-CSV-001,VEND-001,2026-04-01,2026-05-01,USD,ITEM-A,Widget A,10,5000
PO-CSV-001,VEND-001,2026-04-01,2026-05-01,USD,ITEM-B,Widget B,5,8000
PO-CSV-002,VEND-001,2026-04-02,,EUR,ITEM-C,Widget C,20,3000
    """.trimIndent()

    @Nested
    inner class SuccessfulImport {

        @Test
        fun `imports valid CSV with multiple POs and lines`() =
            authIntegrationTest { client ->
                val response = client.post("/api/purchase-orders/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", validCsv().toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"pos.csv\"")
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
        fun `groups lines by po_number into single PO`() =
            authIntegrationTest { client ->
                val csv = """
po_number,vendor_code,issued_date,expected_date,currency,item_code,description,quantity,unit_price
PO-GRP-001,VEND-001,2026-04-01,,USD,ITEM-A,Widget A,10,5000
PO-GRP-001,VEND-001,2026-04-01,,USD,ITEM-B,Widget B,5,8000
                """.trimIndent()

                client.post("/api/purchase-orders/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"pos.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                // Verify the PO was created with 2 lines
                val listResponse = client.get("/api/purchase-orders?status=open") {
                    header("X-API-Key", apiKey)
                }
                val body = Json.parseToJsonElement(listResponse.bodyAsText()).jsonObject
                val items = body["items"]?.jsonArray
                assertNotNull(items)
                assertEquals(1, items.size)

                // Get detail to check lines
                val poId = items[0].jsonObject["id"]?.jsonPrimitive?.content
                val detailResponse = client.get("/api/purchase-orders/$poId") {
                    header("X-API-Key", apiKey)
                }
                val detail = Json.parseToJsonElement(detailResponse.bodyAsText()).jsonObject
                val lines = detail["lines"]?.jsonArray
                assertNotNull(lines)
                assertEquals(2, lines.size)
            }

        @Test
        fun `import with optional expected_date empty`() =
            authIntegrationTest { client ->
                val csv = """
po_number,vendor_code,issued_date,expected_date,currency,item_code,description,quantity,unit_price
PO-OPT-001,VEND-001,2026-04-01,,USD,ITEM-A,Widget A,10,5000
                """.trimIndent()

                val response = client.post("/api/purchase-orders/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"pos.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.OK, response.status)
                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals(1, body["imported"]?.jsonPrimitive?.int)
            }
    }

    @Nested
    inner class AtomicRejection {

        @Test
        fun `rejects entire file if any row has invalid vendor_code`() =
            authIntegrationTest { client ->
                val csv = """
po_number,vendor_code,issued_date,expected_date,currency,item_code,description,quantity,unit_price
PO-BAD-001,VEND-001,2026-04-01,,USD,ITEM-A,Widget A,10,5000
PO-BAD-002,NONEXIST,2026-04-02,,USD,ITEM-B,Widget B,5,8000
                """.trimIndent()

                val response = client.post("/api/purchase-orders/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"pos.csv\"")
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

                // Verify NO POs were created (atomic rejection)
                val listResponse = client.get("/api/purchase-orders") {
                    header("X-API-Key", apiKey)
                }
                val listBody = Json.parseToJsonElement(listResponse.bodyAsText()).jsonObject
                assertEquals(0, listBody["items"]?.jsonArray?.size)
            }

        @Test
        fun `rejects entire file if any row has missing required field`() =
            authIntegrationTest { client ->
                val csv = """
po_number,vendor_code,issued_date,expected_date,currency,item_code,description,quantity,unit_price
PO-MISS-001,VEND-001,2026-04-01,,USD,ITEM-A,Widget A,10,5000
,VEND-001,2026-04-02,,USD,ITEM-B,Widget B,5,8000
                """.trimIndent()

                val response = client.post("/api/purchase-orders/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"pos.csv\"")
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
            }

        @Test
        fun `rejects entire file if any row has invalid quantity`() =
            authIntegrationTest { client ->
                val csv = """
po_number,vendor_code,issued_date,expected_date,currency,item_code,description,quantity,unit_price
PO-INVQ-001,VEND-001,2026-04-01,,USD,ITEM-A,Widget A,abc,5000
                """.trimIndent()

                val response = client.post("/api/purchase-orders/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"pos.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `rejects entire file if any row has invalid unit_price`() =
            authIntegrationTest { client ->
                val csv = """
po_number,vendor_code,issued_date,expected_date,currency,item_code,description,quantity,unit_price
PO-INVP-001,VEND-001,2026-04-01,,USD,ITEM-A,Widget A,10,not_a_number
                """.trimIndent()

                val response = client.post("/api/purchase-orders/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"pos.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `returns validation errors for all bad rows`() =
            authIntegrationTest { client ->
                val csv = """
po_number,vendor_code,issued_date,expected_date,currency,item_code,description,quantity,unit_price
,VEND-001,2026-04-01,,USD,ITEM-A,Widget A,10,5000
PO-ERR-002,NONEXIST,2026-04-02,,USD,ITEM-B,Widget B,5,8000
                """.trimIndent()

                val response = client.post("/api/purchase-orders/import") {
                    header("X-API-Key", apiKey)
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", csv.toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"pos.csv\"")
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
                // Should contain details about both errors
                val details = error["details"]
                assertNotNull(details)
            }
    }

    @Nested
    inner class EdgeCases {

        @Test
        fun `rejects empty CSV file`() =
            authIntegrationTest { client ->
                val response = client.post("/api/purchase-orders/import") {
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
                val csv = "po_number,vendor_code,issued_date,expected_date,currency,item_code,description,quantity,unit_price"

                val response = client.post("/api/purchase-orders/import") {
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
                val response = client.post("/api/purchase-orders/import") {
                    setBody(
                        MultiPartFormDataContent(
                            formData {
                                append("file", validCsv().toByteArray(), Headers.build {
                                    append(HttpHeaders.ContentDisposition, "filename=\"pos.csv\"")
                                    append(HttpHeaders.ContentType, "text/csv")
                                })
                            }
                        )
                    )
                }

                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }
}
