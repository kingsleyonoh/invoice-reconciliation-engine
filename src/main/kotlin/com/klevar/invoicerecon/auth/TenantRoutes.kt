package com.klevar.invoicerecon.auth

import java.security.SecureRandom

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.jetbrains.exposed.sql.update
import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.config.AppConfig
import com.klevar.invoicerecon.shared.respondBadRequest
import com.klevar.invoicerecon.shared.respondForbidden

private val logger = LoggerFactory.getLogger("TenantRoutes")

/**
 * Generates a secure API key with the ire_live_ prefix.
 * Uses SecureRandom to generate 32 random bytes, encoded as hex.
 */
internal fun generateApiKey(): String {
    val random = SecureRandom()
    val bytes = ByteArray(32)
    random.nextBytes(bytes)
    val hex = bytes.joinToString("") { "%02x".format(it) }
    return "ire_live_$hex"
}

/**
 * Tenant management routes.
 *
 * Public routes (no auth):
 * - POST /api/tenants/register
 *
 * Authenticated routes:
 * - GET /api/tenants/me
 * - PUT /api/tenants/me/settings
 */
fun Route.tenantRoutes(config: AppConfig) {
    route("/api/tenants") {
        registerRoute(config)
        meRoute()
        settingsRoute()
        webhookSecretRoute()
        rotateKeyRoute()
        deactivateRoute()
    }
}

/**
 * Request body for rotating an API key.
 */
@Serializable
data class RotateKeyResponse(
    val apiKey: String,
    val apiKeyPrefix: String,
)

/**
 * Request body for setting the tenant's webhook secret.
 */
@Serializable
data class WebhookSecretRequest(
    val secret: String,
)

/**
 * Simple status response for endpoints that only return a status string.
 */
@Serializable
data class StatusResponse(
    val status: String,
)

/**
 * POST /api/tenants/register - public, self-registration.
 */
private fun Route.registerRoute(config: AppConfig) {
    post("/register") {
        if (!config.selfRegistrationEnabled) {
            call.respondForbidden(
                code = "REGISTRATION_DISABLED",
                message = "Self-registration is disabled"
            )
            return@post
        }

        val request = try {
            call.receive<TenantRegisterRequest>()
        } catch (e: Exception) {
            call.respondBadRequest(
                code = "INVALID_REQUEST",
                message = "Request body must include 'name' field"
            )
            return@post
        }

        if (request.name.isBlank()) {
            call.respondBadRequest(
                code = "INVALID_NAME",
                message = "Tenant name must not be blank"
            )
            return@post
        }

        val apiKey = generateApiKey()
        val hash = hashApiKey(apiKey)
        val prefix = apiKey.take(8)

        val tenantId = transaction {
            TenantTable.insert {
                it[name] = request.name.trim()
                it[apiKeyHash] = hash
                it[apiKeyPrefix] = prefix
            } get TenantTable.id
        }

        logger.info("Tenant registered: id={} prefix={}", tenantId, prefix)

        call.respond(
            HttpStatusCode.Created,
            TenantRegisterResponse(
                id = tenantId.toString(),
                name = request.name.trim(),
                apiKey = apiKey,
            )
        )
    }
}

/**
 * GET /api/tenants/me - returns current tenant profile.
 */
private fun Route.meRoute() {
    get("/me") {
        val tenant = call.tenant()

        val settings = try {
            Json.parseToJsonElement(tenant.settings)
        } catch (_: Exception) {
            buildJsonObject { }
        }

        val createdAt = transaction {
            TenantTable.selectAll()
                .where { TenantTable.id eq tenant.id }
                .single()[TenantTable.createdAt]
                .toString()
        }

        call.respond(
            HttpStatusCode.OK,
            TenantProfileResponse(
                id = tenant.id.toString(),
                name = tenant.name,
                apiKeyPrefix = tenant.apiKeyPrefix,
                isActive = tenant.isActive,
                settings = settings,
                createdAt = createdAt,
            )
        )
    }
}

/**
 * PUT /api/tenants/me/settings - updates tenant settings (merge).
 */
private fun Route.settingsRoute() {
    put("/me/settings") {
        val tenant = call.tenant()

        val request = try {
            call.receive<TenantSettingsRequest>()
        } catch (e: Exception) {
            call.respondBadRequest(
                code = "INVALID_REQUEST",
                message = "Request body must include 'settings' object"
            )
            return@put
        }

        // Merge new settings into existing
        val existingSettings = try {
            Json.parseToJsonElement(tenant.settings) as? JsonObject
                ?: buildJsonObject { }
        } catch (_: Exception) {
            buildJsonObject { }
        }

        val merged = buildJsonObject {
            existingSettings.forEach { (key, value) -> put(key, value) }
            request.settings.forEach { (key, value) -> put(key, value) }
        }

        val mergedStr = merged.toString()
        val now = kotlinx.datetime.Clock.System.now()
            .toJavaInstant()
            .atOffset(java.time.ZoneOffset.UTC)

        transaction {
            TenantTable.update({ TenantTable.id eq tenant.id }) {
                it[settings] = mergedStr
                it[updatedAt] = now
            }
        }

        call.respond(
            HttpStatusCode.OK,
            TenantSettingsResponse(
                id = tenant.id.toString(),
                settings = merged,
                updatedAt = now.toString(),
            )
        )
    }
}
