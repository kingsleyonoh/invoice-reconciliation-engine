package com.klevar.invoicerecon.auth

import java.security.MessageDigest

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.util.*

import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.config.ErrorDetail
import com.klevar.invoicerecon.config.ErrorResponse
import com.klevar.invoicerecon.config.requestId

/**
 * X-API-Key authentication plugin for Ktor.
 *
 * Intercepts all routes under /api/ (except /api/tenants/register)
 * and resolves the tenant from the X-API-Key header via SHA-256 hash lookup.
 */

private val logger = LoggerFactory.getLogger("TenantAuth")
private val TenantKey = AttributeKey<Tenant>("tenant")

/** Exact paths that skip authentication. */
private val PUBLIC_PATHS = setOf(
    "/api/tenants/register",
)

/** Path prefixes that skip authentication (for variable path segments). */
private val PUBLIC_PATH_PREFIXES = listOf(
    "/api/webhook-handler/",
    "/api/webhook-handler",
)

/**
 * SHA-256 hash utility for API keys.
 */
fun hashApiKey(apiKey: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    return digest.digest(apiKey.toByteArray()).joinToString("") { "%02x".format(it) }
}

/**
 * Extension function to retrieve the current authenticated tenant from call attributes.
 * Throws if called outside authenticated context.
 */
fun ApplicationCall.tenant(): Tenant {
    return attributes.getOrNull(TenantKey)
        ?: throw IllegalStateException("No tenant in call context. Is TenantAuth plugin installed?")
}

/**
 * Stores a tenant in call attributes. Used by the auth interceptor.
 */
internal fun ApplicationCall.setTenant(tenant: Tenant) {
    attributes.put(TenantKey, tenant)
}

/**
 * Looks up a tenant by API key hash in the database.
 * Returns null if not found or inactive.
 */
internal fun findTenantByApiKeyHash(hash: String): Tenant? {
    return transaction {
        TenantTable.selectAll()
            .where { TenantTable.apiKeyHash eq hash }
            .singleOrNull()
            ?.let { row ->
                val tenant = Tenant(
                    id = row[TenantTable.id],
                    name = row[TenantTable.name],
                    apiKeyPrefix = row[TenantTable.apiKeyPrefix],
                    isActive = row[TenantTable.isActive],
                    settings = row[TenantTable.settings],
                )
                if (tenant.isActive) tenant else null
            }
    }
}

/**
 * Installs tenant authentication as a Ktor phase interceptor.
 * Must be called inside the Application module after routes are configured.
 *
 * Skips authentication for:
 * - Non-/api/ paths (e.g., /health)
 * - PUBLIC_PATHS (e.g., /api/tenants/register)
 */
fun Application.configureTenantAuth() {
    intercept(ApplicationCallPipeline.Plugins) {
        val path = call.request.path()

        // Skip non-API routes
        if (!path.startsWith("/api/")) return@intercept

        // Skip public paths
        if (path in PUBLIC_PATHS) return@intercept
        if (PUBLIC_PATH_PREFIXES.any { path.startsWith(it) }) return@intercept

        val apiKey = call.request.header("X-API-Key")
        if (apiKey.isNullOrBlank()) {
            logger.debug("Missing or blank X-API-Key header for path: {}", path)
            call.respond(
                HttpStatusCode.Unauthorized,
                ErrorResponse(
                    ErrorDetail(
                        code = "UNAUTHORIZED",
                        message = "Missing X-API-Key header",
                        requestId = call.requestId(),
                    )
                )
            )
            finish()
            return@intercept
        }

        val hash = hashApiKey(apiKey)
        val tenant = findTenantByApiKeyHash(hash)

        if (tenant == null) {
            logger.debug("Invalid or inactive API key for path: {}", path)
            call.respond(
                HttpStatusCode.Unauthorized,
                ErrorResponse(
                    ErrorDetail(
                        code = "UNAUTHORIZED",
                        message = "Invalid or inactive API key",
                        requestId = call.requestId(),
                    )
                )
            )
            finish()
            return@intercept
        }

        call.setTenant(tenant)
        logger.debug("Authenticated tenant: {} ({})", tenant.name, tenant.apiKeyPrefix)
    }
}
