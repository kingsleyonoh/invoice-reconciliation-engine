package com.klevar.invoicerecon.invoice

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.config.AppConfig
import com.klevar.invoicerecon.config.ErrorDetail
import com.klevar.invoicerecon.config.ErrorResponse

private val logger = LoggerFactory.getLogger("WebhookHandler")

/**
 * Webhook handler route for receiving external invoice payloads.
 *
 * POST /api/webhook-handler
 *   - Validates HMAC-SHA256 signature using WEBHOOK_HANDLER_SECRET
 *   - Detects source type (QuickBooks vs Xero) from payload structure
 *   - Delegates to InvoiceNormalizer -> returns normalized CreateInvoiceRequest
 *   - Returns 200 on success, 400 on invalid payload, 401 on signature failure
 *
 * This route is OUTSIDE the tenant auth middleware -- it uses HMAC for auth.
 */
fun Route.webhookHandlerRoutes(config: AppConfig) {
    post("/api/webhook-handler") {
        val body = call.receiveText()

        // Step 1: Validate HMAC-SHA256 signature
        val signature = call.request.header("X-Webhook-Signature")
        if (signature.isNullOrBlank()) {
            logger.warn("Webhook request missing X-Webhook-Signature header")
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

        if (!verifyHmac(body, signature, config.webhookHandlerSecret)) {
            logger.warn("Webhook request with invalid HMAC signature")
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
            logger.warn("Webhook payload with unrecognized structure")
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

        logger.info(
            "Webhook received {} invoice: {} (vendor ref: {})",
            source, request.invoiceNumber, request.vendorId,
        )

        call.respond(
            HttpStatusCode.OK,
            mapOf(
                "status" to "received",
                "source" to source,
                "invoice_number" to request.invoiceNumber,
            )
        )
    }
}

/**
 * Verifies an HMAC-SHA256 signature against the expected secret.
 */
internal fun verifyHmac(payload: String, signature: String, secret: String): Boolean {
    if (secret.isBlank()) return false
    return try {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(), "HmacSHA256"))
        val expected = mac.doFinal(payload.toByteArray())
            .joinToString("") { "%02x".format(it) }
        expected == signature
    } catch (e: Exception) {
        logger.error("HMAC verification error", e)
        false
    }
}
