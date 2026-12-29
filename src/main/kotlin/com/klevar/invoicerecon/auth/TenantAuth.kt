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

/** Matches exact single-segment POST /api/webhook-handler/{tenantId}. */
private val WEBHOOK_HANDLER_PATH_REGEX = Regex("^/api/webhook-handler/[^/]+$")

/** Rejects percent-encoded slashes and backslashes before decoding. */
private val ENCODED_SLASH_OR_BACKSLASH = Regex("%(?:2f|5c)", RegexOption.IGNORE_CASE)

/**
 * Canonicalizes a request path for security checks:
 * - Rejects raw backslashes, encoded slashes/backslashes (%2f, %5c), malformed
 *   percent-encoding, control characters, and dot segments (`.` or `..`).
 * - Decodes safe percent-encoded ASCII characters and collapses consecutive slashes.
 *
 * Returns null if the path contains traversal or ambiguous encoding sequences.
 */
internal fun canonicalizeRequestPath(rawPath: String): String? {
    if (rawPath.isEmpty()) return "/"
    if (rawPath.contains('\\')) return null
    if (ENCODED_SLASH_OR_BACKSLASH.containsMatchIn(rawPath)) return null

    val decoded = StringBuilder(rawPath.length)
    var i = 0
    while (i < rawPath.length) {
        val ch = rawPath[i]
        if (ch == '%') {
            if (i + 2 >= rawPath.length) return null
            val hi = rawPath[i + 1].digitToIntOrNull(16) ?: return null
            val lo = rawPath[i + 2].digitToIntOrNull(16) ?: return null
            val byteVal = (hi shl 4) or lo
            if (byteVal < 0x20 || byteVal == 0x7f || byteVal == '/'.code || byteVal == '\\'.code) {
                return null
            }
            if (byteVal <= 0x7f) {
                decoded.append(byteVal.toChar())
            } else {
                decoded.append(rawPath[i]).append(rawPath[i + 1]).append(rawPath[i + 2])
            }
            i += 3
        } else {
            if (ch.code < 0x20 || ch.code == 0x7f) return null
            decoded.append(ch)
            i++
        }
    }

    val collapsed = decoded.toString().replace(Regex("/{2,}"), "/")
    if (collapsed.split('/').any { it == "." || it == ".." }) return null
    return collapsed
}

/**
 * Returns true if the method and canonicalized path match a public endpoint.
 */
internal fun isPublicPath(method: HttpMethod, canonicalPath: String): Boolean {
    if (canonicalPath in PUBLIC_PATHS) return true
    if (method == HttpMethod.Post && WEBHOOK_HANDLER_PATH_REGEX.matches(canonicalPath)) {
        return true
    }
    return false
}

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
        val path = canonicalizeRequestPath(call.request.path())
        if (path == null) {
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(
                    ErrorDetail(
                        code = "INVALID_PATH",
                        message = "Invalid request path",
                        requestId = call.requestId(),
                    )
                )
            )
            finish()
            return@intercept
        }

        // Skip non-API routes
        if (!path.startsWith("/api/")) return@intercept

        // Skip public paths
        if (isPublicPath(call.request.httpMethod, path)) return@intercept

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
