package com.klevar.invoicerecon.invoice

import java.security.MessageDigest
import java.util.UUID

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.contentOrNull

import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.config.AppConfig
import com.klevar.invoicerecon.config.ErrorDetail
import com.klevar.invoicerecon.config.ErrorResponse
import com.klevar.invoicerecon.shared.MAX_WEBHOOK_PAYLOAD_BYTES
import com.klevar.invoicerecon.shared.readBytesLimited
import com.klevar.invoicerecon.vendor.VendorService

private val logger = LoggerFactory.getLogger("WebhookHandler")
private val json = Json { ignoreUnknownKeys = true }

/**
 * Per-tenant webhook state resolved from the database.
 *
 * @property tenantId the tenant UUID
 * @property secret HMAC secret used to verify payloads for this tenant
 */
private data class TenantWebhookState(val tenantId: UUID, val secret: String)

/**
 * Webhook handler route for receiving external invoice payloads.
 *
 * POST /api/webhook-handler/{tenantId}
 *   - Resolves the tenant from the URL path (404 if missing, 403 if inactive)
 *   - Reads the per-tenant HMAC secret from tenants.settings.webhook_secret
 *     (falls back to WEBHOOK_HANDLER_SECRET env var for backward compat)
 *   - Validates HMAC-SHA256 signature using constant-time comparison
 *   - Detects source type (QuickBooks vs Xero) from payload structure
 *   - Normalizes the payload to CreateInvoiceRequest
 *   - Resolves the vendor (by code/tax-id/fuzzy name, auto-creates if unknown)
 *   - Persists the invoice via InvoiceService.create()
 *   - Returns {"status":"created","invoice_id":"<uuid>","source":"quickbooks|xero"}
 *
 * This route is OUTSIDE the tenant auth middleware -- it uses HMAC for auth.
 */
fun Route.webhookHandlerRoutes(
    config: AppConfig,
    invoiceService: InvoiceService,
    vendorResolver: VendorResolver,
) {
    post("/api/webhook-handler/{tenantId}") {
        val contentLength = call.request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0L
        if (contentLength > MAX_WEBHOOK_PAYLOAD_BYTES) {
            call.respond(
                HttpStatusCode.PayloadTooLarge,
                ErrorResponse(
                    ErrorDetail(
                        code = "PAYLOAD_TOO_LARGE",
                        message = "Webhook payload exceeds $MAX_WEBHOOK_PAYLOAD_BYTES bytes limit",
                    )
                )
            )
            return@post
        }

        val bodyBytes = call.receiveStream().use { stream ->
            stream.readBytesLimited(MAX_WEBHOOK_PAYLOAD_BYTES)
        }
        if (bodyBytes == null) {
            call.respond(
                HttpStatusCode.PayloadTooLarge,
                ErrorResponse(
                    ErrorDetail(
                        code = "PAYLOAD_TOO_LARGE",
                        message = "Webhook payload exceeds $MAX_WEBHOOK_PAYLOAD_BYTES bytes limit",
                    )
                )
            )
            return@post
        }
        val body = bodyBytes.toString(Charsets.UTF_8)

        // Step 0: Resolve tenant from URL path
        val tenantIdParam = call.parameters["tenantId"]
        val tenantUuid = try {
            UUID.fromString(tenantIdParam)
        } catch (_: Exception) {
            call.respond(
                HttpStatusCode.NotFound,
                ErrorResponse(
                    ErrorDetail(
                        code = "TENANT_NOT_FOUND",
                        message = "Tenant not found",
                    )
                )
            )
            return@post
        }

        val state = resolveTenantWebhookState(tenantUuid, config.webhookHandlerSecret)
            ?: run {
                call.respond(
                    HttpStatusCode.NotFound,
                    ErrorResponse(
                        ErrorDetail(
                            code = "TENANT_NOT_FOUND",
                            message = "Tenant not found",
                        )
                    )
                )
                return@post
            }

        if (state.secret.isBlank()) {
            logger.warn("Webhook rejected: tenant {} has no webhook secret configured", tenantUuid)
            call.respond(
                HttpStatusCode.Forbidden,
                ErrorResponse(
                    ErrorDetail(
                        code = "WEBHOOK_NOT_CONFIGURED",
                        message = "Tenant has not configured a webhook secret",
                    )
                )
            )
            return@post
        }

        // Step 1: Validate HMAC-SHA256 signature
        val signature = call.request.header("X-Webhook-Signature")
        if (signature.isNullOrBlank()) {
            logger.warn("Webhook request missing X-Webhook-Signature header for tenant {}", tenantUuid)
            call.respond(
                HttpStatusCode.Unauthorized,
                ErrorResponse(
                    ErrorDetail(
                        code = "UNAUTHORIZED",
                        message = "Missing X-Webhook-Signature header",
                    )
                )
            )
            return@post
        }

        if (!verifyHmac(body, signature, state.secret)) {
            logger.warn("Webhook request with invalid HMAC signature for tenant {}", tenantUuid)
            call.respond(
                HttpStatusCode.Unauthorized,
                ErrorResponse(
                    ErrorDetail(
                        code = "UNAUTHORIZED",
                        message = "Invalid webhook signature",
                    )
                )
            )
            return@post
        }

        // Step 2: Detect source type
        val source = InvoiceNormalizer.detectSource(body)
        if (source == null) {
            logger.warn("Webhook payload with unrecognized structure for tenant {}", tenantUuid)
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(
                    ErrorDetail(
                        code = "INVALID_PAYLOAD",
                        message = "Unrecognized payload structure",
                    )
                )
            )
            return@post
        }

        // Step 3: Normalize payload
        val request = try {
            when (source) {
                "quickbooks" -> InvoiceNormalizer.normalizeQuickBooks(body)
                "xero" -> InvoiceNormalizer.normalizeXero(body)
                else -> {
                    call.respond(
                        HttpStatusCode.BadRequest,
                        ErrorResponse(
                            ErrorDetail(
                                code = "UNSUPPORTED_SOURCE",
                                message = "Unsupported source: $source",
                            )
                        )
                    )
                    return@post
                }
            }
        } catch (e: IllegalArgumentException) {
            logger.warn("Failed to normalize {} payload: {}", source, e.message)
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(
                    ErrorDetail(
                        code = "NORMALIZATION_FAILED",
                        message = e.message ?: "Failed to normalize payload",
                    )
                )
            )
            return@post
        }

        // Step 4: Resolve vendor (the normalizer sets request.vendorId to a
        // vendor ref/name string, not a real UUID). Resolve it to a real vendor
        // in this tenant and rewrite request.vendorId before persisting.
        val vendor = try {
            vendorResolver.resolveVendor(
                tenantId = tenantUuid,
                code = request.vendorId,
                name = request.vendorId,
            )
        } catch (e: Exception) {
            logger.error("Vendor resolution failed for tenant {}: {}", tenantUuid, e.message)
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(
                    ErrorDetail(
                        code = "VENDOR_RESOLUTION_FAILED",
                        message = "Could not resolve vendor from payload",
                    )
                )
            )
            return@post
        }

        val persistRequest = request.copy(vendorId = vendor.id)

        // Step 5: Persist via InvoiceService
        val invoice = try {
            invoiceService.create(tenantUuid, persistRequest)
        } catch (e: DuplicateInvoiceException) {
            logger.info(
                "Webhook received duplicate invoice {} for tenant {} (existing id={})",
                persistRequest.invoiceNumber, tenantUuid, e.existingInvoiceId,
            )
            call.respond(
                HttpStatusCode.Conflict,
                ErrorResponse(
                    ErrorDetail(
                        code = "DUPLICATE_INVOICE",
                        message = e.message ?: "Duplicate invoice",
                        details = mapOf("existing_id" to e.existingInvoiceId),
                    )
                )
            )
            return@post
        } catch (e: IllegalArgumentException) {
            logger.warn("Webhook invoice validation failed for tenant {}: {}", tenantUuid, e.message)
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(
                    ErrorDetail(
                        code = "VALIDATION_ERROR",
                        message = e.message ?: "Invoice validation failed",
                    )
                )
            )
            return@post
        }

        logger.info(
            "Webhook persisted {} invoice: {} -> {} (tenant={})",
            source, persistRequest.invoiceNumber, invoice.id, tenantUuid,
        )

        call.respond(
            HttpStatusCode.Created,
            mapOf(
                "status" to "created",
                "invoice_id" to invoice.id,
                "source" to source,
            )
        )
    }
}

/**
 * Looks up the tenant and returns its webhook secret state.
 * Returns null if tenant not found OR inactive (both surface as 404 to callers
 * so we don't confirm tenant existence to unauthorized parties).
 */
private suspend fun resolveTenantWebhookState(
    tenantId: UUID,
    fallbackSecret: String,
): TenantWebhookState? {
    return newSuspendedTransaction {
        val row = TenantTable.selectAll()
            .where { TenantTable.id eq tenantId }
            .singleOrNull() ?: return@newSuspendedTransaction null

        val isActive = row[TenantTable.isActive]
        if (!isActive) return@newSuspendedTransaction null

        val settings = row[TenantTable.settings]
        val perTenantSecret = extractWebhookSecret(settings)
        val secret = perTenantSecret ?: fallbackSecret
        TenantWebhookState(tenantId = tenantId, secret = secret)
    }
}

/**
 * Extracts webhook_secret from a tenants.settings JSONB string.
 * Returns null if not set or settings is malformed.
 */
internal fun extractWebhookSecret(settingsJson: String): String? {
    if (settingsJson.isBlank()) return null
    return try {
        val parsed = json.parseToJsonElement(settingsJson) as? JsonObject ?: return null
        val value = parsed["webhook_secret"]?.jsonPrimitive?.contentOrNull
        if (value.isNullOrBlank()) null else value
    } catch (_: Exception) {
        null
    }
}

/**
 * Verifies an HMAC-SHA256 signature against the expected secret.
 * Uses constant-time comparison to defend against timing attacks.
 */
internal fun verifyHmac(payload: String, signature: String, secret: String): Boolean {
    if (secret.isBlank()) return false
    return try {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val expected = mac.doFinal(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            signature.trim().lowercase().toByteArray(Charsets.UTF_8),
        )
    } catch (e: Exception) {
        logger.error("HMAC verification error", e)
        false
    }
}
