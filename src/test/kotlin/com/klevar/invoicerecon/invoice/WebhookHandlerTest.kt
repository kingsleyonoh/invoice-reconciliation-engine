package com.klevar.invoicerecon.invoice

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull

import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*

import kotlinx.serialization.json.Json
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
 * Tests for WebhookHandler -- POST /api/webhook-handler.
 * HMAC-SHA256 signature validation, source detection, payload normalization.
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
                    "('$vendorId', '$tenantId', 'Webhook Vendor', 'VEND-WH-001', now(), now())"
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
                val response = client.post("/api/webhook-handler") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"test": "data"}""")
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }

        @Test
        fun `returns 401 when signature is invalid`() =
            webhookTest { client ->
                val payload = """{"test": "data"}"""
                val response = client.post("/api/webhook-handler") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", "invalid-signature")
                    setBody(payload)
                }
                assertEquals(HttpStatusCode.Unauthorized, response.status)
            }

        @Test
        fun `accepts valid HMAC-SHA256 signature`() =
            webhookTest { client ->
                val payload = quickBooksPayload()
                val signature = computeHmac(payload)
                val response = client.post("/api/webhook-handler") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    header("X-API-Key", apiKey)
                    setBody(payload)
                }
                // Should not be 401 -- either 200 or 400 (processing)
                assertTrue(response.status != HttpStatusCode.Unauthorized)
            }
    }

    @Nested
    inner class SourceDetection {

        @Test
        fun `returns 400 for unrecognized payload structure`() =
            webhookTest { client ->
                val payload = """{"unknown_field": "value"}"""
                val signature = computeHmac(payload)
                val response = client.post("/api/webhook-handler") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    header("X-API-Key", apiKey)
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
                // Webhook endpoint should be accessible without X-API-Key
                // It authenticates via HMAC signature, not tenant API key
                val payload = """{"unknown": "data"}"""
                val signature = computeHmac(payload)
                val response = client.post("/api/webhook-handler") {
                    contentType(ContentType.Application.Json)
                    header("X-Webhook-Signature", signature)
                    setBody(payload)
                }
                // Should get 400 (bad payload), not 401 (no auth)
                assertEquals(HttpStatusCode.BadRequest, response.status)
            }
    }

    private fun quickBooksPayload(): String = """
    {
        "TxnDate": "2026-04-01",
        "DueDate": "2026-05-01",
        "TotalAmt": 500.00,
        "DocNumber": "QB-WH-001",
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

    private fun assertTrue(condition: Boolean) {
        kotlin.test.assertTrue(condition)
    }
}
