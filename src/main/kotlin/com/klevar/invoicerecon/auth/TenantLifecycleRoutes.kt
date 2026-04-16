package com.klevar.invoicerecon.auth

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.shared.AuditLogger
import com.klevar.invoicerecon.shared.respondBadRequest

/**
 * Routes for tenant lifecycle operations:
 * - Set per-tenant webhook secret
 * - Rotate API key
 * - Deactivate tenant (self-service)
 */

private val logger = LoggerFactory.getLogger("TenantLifecycleRoutes")

/**
 * PUT /api/tenants/me/webhook-secret - stores webhook secret in settings JSONB.
 *
 * Body: {"secret": "..."}
 */
internal fun Route.webhookSecretRoute() {
    put("/me/webhook-secret") {
        val tenant = call.tenant()

        val request = try {
            call.receive<WebhookSecretRequest>()
        } catch (e: Exception) {
            call.respondBadRequest(
                code = "INVALID_REQUEST",
                message = "Request body must include 'secret' field"
            )
            return@put
        }

        if (request.secret.isBlank()) {
            call.respondBadRequest(
                code = "INVALID_SECRET",
                message = "Secret must not be blank"
            )
            return@put
        }

        val existingSettings = try {
            Json.parseToJsonElement(tenant.settings) as? JsonObject
                ?: buildJsonObject { }
        } catch (_: Exception) {
            buildJsonObject { }
        }

        val merged = buildJsonObject {
            existingSettings.forEach { (key, value) ->
                if (key != "webhook_secret") put(key, value)
            }
            put("webhook_secret", JsonPrimitive(request.secret))
        }

        val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)

        transaction {
            TenantTable.update({ TenantTable.id eq tenant.id }) {
                it[settings] = merged.toString()
                it[updatedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenant.id,
                entityType = "tenant",
                entityId = tenant.id,
                action = "webhook_secret_updated",
                actor = tenant.apiKeyPrefix,
            )
        }

        logger.info("Webhook secret updated for tenant {}", tenant.id)

        call.respond(
            HttpStatusCode.OK,
            StatusResponse(status = "updated")
        )
    }
}

/**
 * POST /api/tenants/me/rotate-key - generates new API key, invalidates old.
 *
 * Returns the new key once (shown to the caller, not stored plaintext).
 */
internal fun Route.rotateKeyRoute() {
    post("/me/rotate-key") {
        val tenant = call.tenant()
        val oldPrefix = tenant.apiKeyPrefix

        val newKey = generateApiKey()
        val newHash = hashApiKey(newKey)
        val newPrefix = newKey.take(8)

        val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)

        transaction {
            TenantTable.update({ TenantTable.id eq tenant.id }) {
                it[apiKeyHash] = newHash
                it[apiKeyPrefix] = newPrefix
                it[updatedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenant.id,
                entityType = "tenant",
                entityId = tenant.id,
                action = "api_key_rotated",
                actor = oldPrefix,
            )
        }

        logger.info(
            "API key rotated for tenant {}: old_prefix={} new_prefix={}",
            tenant.id, oldPrefix, newPrefix,
        )

        call.respond(
            HttpStatusCode.OK,
            RotateKeyResponse(apiKey = newKey, apiKeyPrefix = newPrefix)
        )
    }
}

/**
 * POST /api/tenants/me/deactivate - sets is_active=false for the current tenant.
 *
 * Once deactivated, the current API key stops working because TenantAuth only
 * returns active tenants.
 */
internal fun Route.deactivateRoute() {
    post("/me/deactivate") {
        val tenant = call.tenant()

        val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)

        transaction {
            TenantTable.update({ TenantTable.id eq tenant.id }) {
                it[isActive] = false
                it[updatedAt] = now
            }

            AuditLogger.logAction(
                tenantId = tenant.id,
                entityType = "tenant",
                entityId = tenant.id,
                action = "tenant_deactivated",
                actor = tenant.apiKeyPrefix,
            )
        }

        logger.info("Tenant deactivated: {} ({})", tenant.id, tenant.apiKeyPrefix)

        call.respond(
            HttpStatusCode.OK,
            StatusResponse(status = "deactivated")
        )
    }
}
