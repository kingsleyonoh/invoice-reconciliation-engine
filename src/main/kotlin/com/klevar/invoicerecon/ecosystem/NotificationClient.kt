package com.klevar.invoicerecon.ecosystem

import java.util.UUID

import io.ktor.client.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.config.redactUrlCredentials
import com.klevar.invoicerecon.config.validateEcosystemBaseUrl

/**
 * HTTP client for the Notification Hub service.
 *
 * Sends events to POST /api/events with X-API-Key authentication.
 * Feature-flagged via NOTIFICATION_HUB_ENABLED — when disabled, all
 * operations are no-ops that return false.
 *
 * Supported event types:
 *   - invoice.approval_requested
 *   - invoice.auto_approved
 *   - invoice.discrepancy.detected
 *   - invoice.overdue
 *   - invoice.approval_expired
 *   - invoice.match_run_failed
 *   - invoice.high_discrepancy_rate
 */
class NotificationClient(
    private val enabled: Boolean,
    private val baseUrl: String,
    private val apiKey: String,
    private val httpClient: HttpClient?,
) {

    private val logger = LoggerFactory.getLogger(NotificationClient::class.java)
    private val normalizedBaseUrl: String? = if (enabled) validateEcosystemBaseUrl(baseUrl) else null

    /**
     * Sends an event to the Notification Hub.
     *
     * @param eventType The event type (e.g., "invoice.approval_requested")
     * @param tenantId The tenant this event belongs to
     * @param payload Additional event data as JSON
     * @return true if the event was sent successfully, false otherwise
     */
    suspend fun sendEvent(
        eventType: String,
        tenantId: UUID,
        payload: JsonObject,
    ): Boolean {
        if (!enabled) {
            logger.debug("Notification Hub disabled, skipping event: {}", eventType)
            return false
        }

        if (httpClient == null) {
            logger.warn("Notification Hub enabled but HTTP client is null, skipping event: {}", eventType)
            return false
        }

        if (normalizedBaseUrl == null) {
            logger.warn(
                "Notification Hub enabled but baseUrl is invalid ({}), skipping event: {}",
                redactUrlCredentials(baseUrl), eventType,
            )
            return false
        }

        return try {
            val body = buildJsonObject {
                put("event_type", eventType)
                put("tenant_id", tenantId.toString())
                put("payload", payload)
            }

            val response = httpClient.post("$normalizedBaseUrl/api/events") {
                header("X-API-Key", apiKey)
                contentType(ContentType.Application.Json)
                setBody(body.toString())
            }

            if (response.status.isSuccess()) {
                logger.info("Notification sent: type={} tenant={}", eventType, tenantId)
                true
            } else {
                logger.warn(
                    "Notification Hub returned {}: type={} tenant={}",
                    response.status, eventType, tenantId,
                )
                false
            }
        } catch (e: Exception) {
            logger.error(
                "Failed to send notification: type={} tenant={} error={}",
                eventType, tenantId, redactUrlCredentials(e.message ?: e::class.simpleName.orEmpty()),
            )
            false
        }
    }
}
