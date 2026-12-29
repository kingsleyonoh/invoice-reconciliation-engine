package com.klevar.invoicerecon.invoice

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.auth.clearRateLimitState
import com.klevar.invoicerecon.auth.hashApiKey
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.testAppConfig
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.config.*
import io.ktor.server.testing.*
import com.klevar.invoicerecon.module

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Tests for WebhookHandler -- POST /api/webhook-handler/{tenantId}.
 * HMAC-SHA256 signature validation, tenant resolution, source detection,
 * payload normalization, and invoice persistence.
 */
class WebhookHandlerTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val apiKey = "ire_live_webhook_${UUID.randomUUID()}"
    private val webhookSecret = "test-webhook-secret-12345"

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
                it[TenantTable.name] = "Webhook Test Tenant"
                it[TenantTable.apiKeyHash] = hashApiKey(apiKey)
                it[TenantTable.apiKeyPrefix] = apiKey.take(8)
                it[TenantTable.isActive] = true
            }
            exec(
                "INSERT INTO vendors (id, tenant_id, name, code, created_at, updated_at) VALUES " +
                    "('$vendorId', '$tenantId', 'Webhook Vendor', '$vendorId', now(), now())"
            )
        }
    }

    private fun webhookTest(
        block: suspend (io.ktor.client.HttpClient) -> Unit,
    ) {
        clearRateLimitState()
        val config = testAppConfig().copy(webhookHandlerSecret = webhookSecret)
        testApplication {
            environment {
                this.config = MapApplicationConfig()
            }
            application {
                module(config, initInfrastructure = false)
            }
            val client = createClient {
                install(ContentNegotiation) {
                    json()
                }
            }
            block(client)
        }
    }

    private fun computeHmac(payload: String, secret: String = webhookSecret): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        return mac.doFinal(payload.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    @Nested
    inner class SignatureValidation {

        @Test
        fun `returns 401 when no signature header provided`() =
            webhookTest { client ->
                val response = client.post("/api/webhook-handler/$tenantId") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"test": "data"}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }

        @Test
        fun `returns 401 when signature is invalid`() =
            webhookTest { client ->
                val payload = """{"test": "data"}"""
                val response = client.post("/api/webhook-handler/$tenantId") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", "invalid-signature")
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }

        @Test
        fun `accepts valid HMAC-SHA256 signature using global fallback secret`() =
            webhookTest { client ->
                val payload = quickBooksPayload()
                val signature = computeHmac(payload)
                val response = client.post("/api/webhook-handler/$tenantId") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    setBody(payload)
                }
                // Should not be 401 -- either 201 (created) or 400 (processing)
                assertTrue(response.status != HttpStatusCode.Unauthorized)
            }
    }

    @Nested
    inner class TenantResolution {

        @Test
        fun `returns 404 when tenantId in URL is invalid UUID`() =
            webhookTest { client ->
                val payload = """{"test": "data"}"""
                val signature = computeHmac(payload)
                val response = client.post("/api/webhook-handler/not-a-uuid") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
            }

        @Test
        fun `returns 404 when tenantId does not exist`() =
            webhookTest { client ->
                val nonExistent = UUID.randomUUID()
                val payload = """{"test": "data"}"""
                val signature = computeHmac(payload)
                val response = client.post("/api/webhook-handler/$nonExistent") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
            }

        @Test
        fun `returns 404 when tenant is inactive (hides existence)`() =
            webhookTest { client ->
                val inactiveId = UUID.randomUUID()
                transaction {
                    TenantTable.insert {
                        it[id] = inactiveId
                        it[name] = "Inactive Tenant"
                        it[apiKeyHash] = hashApiKey("inactive-key-${UUID.randomUUID()}")
                        it[apiKeyPrefix] = "inactive"
                        it[isActive] = false
                    }
                }
                val payload = """{"test": "data"}"""
                val signature = computeHmac(payload)
                val response = client.post("/api/webhook-handler/$inactiveId") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.NotFound, response.status)
            }
    }

    @Nested
    inner class PerTenantSecret {

        @Test
        fun `uses per-tenant secret from settings when configured`() =
            webhookTest { client ->
                val perTenantSecret = "per-tenant-secret-xyz"
                transaction {
                    TenantTable.update(
                        where = { TenantTable.id eq tenantId }
                    ) {
                        it[settings] = """{"webhook_secret":"$perTenantSecret"}"""
                    }
                }

                val payload = quickBooksPayload()
                // Sign with the per-tenant secret, NOT the global fallback
                val signature = computeHmac(payload, perTenantSecret)

                val response = client.post("/api/webhook-handler/$tenantId") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    setBody(payload)
                }
                assertTrue(
                    response.status != HttpStatusCode.Unauthorized,
                    "Per-tenant secret should authenticate. Got ${response.status}: ${response.bodyAsText()}",
                )
            }

        @Test
        fun `rejects signature computed with wrong secret when per-tenant secret is set`() =
            webhookTest { client ->
                val perTenantSecret = "per-tenant-secret-abc"
                transaction {
                    TenantTable.update(
                        where = { TenantTable.id eq tenantId }
                    ) {
                        it[settings] = """{"webhook_secret":"$perTenantSecret"}"""
                    }
                }

                val payload = quickBooksPayload()
                // Sign with the GLOBAL secret — should NOT work since per-tenant overrides
                val signature = computeHmac(payload, webhookSecret)

                val response = client.post("/api/webhook-handler/$tenantId") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }

        @Test
        fun `tenant A signature cannot authenticate against tenant B`() =
            webhookTest { client ->
                val tenantBId = UUID.randomUUID()
                val tenantASecret = "tenant-a-secret"
                val tenantBSecret = "tenant-b-secret"

                transaction {
                    TenantTable.update(
                        where = { TenantTable.id eq tenantId }
                    ) {
                        it[settings] = """{"webhook_secret":"$tenantASecret"}"""
                    }

                    TenantTable.insert {
                        it[id] = tenantBId
                        it[name] = "Tenant B"
                        it[apiKeyHash] = hashApiKey("tenant-b-key-${UUID.randomUUID()}")
                        it[apiKeyPrefix] = "tenantb"
                        it[isActive] = true
                        it[settings] = """{"webhook_secret":"$tenantBSecret"}"""
                    }
                }

                val payload = quickBooksPayload()
                // Sign with tenant A's secret, deliver to tenant B's URL
                val signature = computeHmac(payload, tenantASecret)

                val response = client.post("/api/webhook-handler/$tenantBId") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }
    }

    @Nested
    inner class InvoicePersistence {

        @Test
        fun `persists invoice and returns 201 with invoice_id`() =
            webhookTest { client ->
                val payload = quickBooksPayload()
                val signature = computeHmac(payload)

                val response = client.post("/api/webhook-handler/$tenantId") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.Created, response.status)

                val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                assertEquals("created", body["status"]?.jsonPrimitive?.content)
                assertEquals("quickbooks", body["source"]?.jsonPrimitive?.content)
                val invoiceId = body["invoice_id"]?.jsonPrimitive?.content
                assertNotNull(invoiceId, "Response must include invoice_id")

                // Verify invoice landed in the DB under the correct tenant
                val count = transaction {
                    exec(
                        "SELECT COUNT(*) FROM invoices WHERE tenant_id = '$tenantId' " +
                            "AND id = '$invoiceId'"
                    ) { rs ->
                        rs.next(); rs.getInt(1)
                    } ?: 0
                }
                assertEquals(1, count, "Invoice must be persisted for the target tenant")
            }

        @Test
        fun `auto-creates vendor when payload vendor ref is unknown`() =
            webhookTest { client ->
                // Remove the vendor so the resolver has to auto-create one
                transaction {
                    VendorTable.deleteAll()
                }

                val payload = quickBooksPayload()
                val signature = computeHmac(payload)

                val response = client.post("/api/webhook-handler/$tenantId") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.Created, response.status)

                val vendorCount = transaction {
                    VendorTable.selectAll()
                        .where { VendorTable.tenantId eq tenantId }
                        .count()
                }
                assertTrue(vendorCount >= 1L, "Vendor should be auto-created by resolver")
            }
    }

    @Nested
    inner class SourceDetection {

        @Test
        fun `returns 400 for unrecognized payload structure`() =
            webhookTest { client ->
                val payload = """{"unknown_field": "value"}"""
                val signature = computeHmac(payload)
                val response = client.post("/api/webhook-handler/$tenantId") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }

    @Nested
    inner class WebhookProcessing {

        @Test
        fun `does not require X-API-Key header -- uses HMAC instead`() =
            webhookTest { client ->
                val payload = """{"unknown": "data"}"""
                val signature = computeHmac(payload)
                val response = client.post("/api/webhook-handler/$tenantId") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    setBody(payload)
                }
                // Should get 400 (bad payload), not 401 (no auth)
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }

        @Test
        fun `returns 413 when webhook payload exceeds limit`() =
            webhookTest { client ->
                val oversized = "x".repeat((2 * 1024 * 1024) + 1)
                val response = client.post("/api/webhook-handler/$tenantId") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", "ignored")
                    setBody(oversized)
                }
                assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
            }
    }

    private fun quickBooksPayload(): String = """
    {
        "TxnDate": "2026-04-01",
        "DueDate": "2026-05-01",
        "TotalAmt": 500.00,
        "DocNumber": "QB-WH-${UUID.randomUUID()}",
        "CurrencyRef": { "value": "USD" },
        "VendorRef": { "value": "$vendorId" },
        "Line": [
            {
                "DetailType": "ItemBasedExpenseLineDetail",
                "Amount": 500.00,
                "Description": "Widget A",
                "ItemBasedExpenseLineDetail": {
                    "ItemRef": { "name": "ITEM-A" },
                    "Qty": 10,
                    "UnitPrice": 50.00
                }
            }
        ]
    }
    """.trimIndent()
}
