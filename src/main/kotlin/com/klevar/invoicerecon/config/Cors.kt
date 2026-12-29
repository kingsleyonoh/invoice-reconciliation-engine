package com.klevar.invoicerecon.config

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.cors.routing.*

import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("Cors")

/**
 * Configures CORS with the allowed-origins policy from [AppConfig].
 *
 * Origin policy is driven by the `ALLOWED_ORIGINS` environment variable
 * (comma-separated host list, e.g. `app.example.com,admin.example.com`).
 * Entries may be bare hosts (scheme defaults to https) or full URLs.
 *
 * If `ALLOWED_ORIGINS` is blank:
 * - In development mode (`developmentMode = true`), falls back to `anyHost()`
 *   with a warning.
 * - In production (`developmentMode = false`), fails closed by denying all
 *   cross-origin requests.
 */
fun Application.configureCors(config: AppConfig) {
    configureCorsWith(config.allowedOrigins, developmentMode = developmentMode)
}

/**
 * Internal variant that accepts the raw allowed-origins string and development
 * mode flag. Exposed for tests so CORS policy can be verified directly.
 */
internal fun Application.configureCorsWith(
    allowedOriginsRaw: String,
    developmentMode: Boolean = this.developmentMode,
) {
    install(CORS) {
        allowHeader(HttpHeaders.ContentType)
        allowHeader(HttpHeaders.Authorization)
        allowHeader("X-API-Key")
        allowHeader("X-Webhook-Signature")
        allowHeader("X-Request-ID")
        allowMethod(HttpMethod.Get)
        allowMethod(HttpMethod.Post)
        allowMethod(HttpMethod.Put)
        allowMethod(HttpMethod.Patch)
        allowMethod(HttpMethod.Delete)
        allowMethod(HttpMethod.Options)

        val origins = parseAllowedOrigins(allowedOriginsRaw)
        if (origins.isEmpty()) {
            if (developmentMode) {
                logger.warn(
                    "ALLOWED_ORIGINS not set in development mode -- CORS is configured to allow any host. " +
                        "Set ALLOWED_ORIGINS=host1,host2 in production."
                )
                anyHost()
            } else {
                logger.warn(
                    "ALLOWED_ORIGINS not set -- CORS is denying all cross-origin requests (fail closed). " +
                        "Set ALLOWED_ORIGINS=host1,host2 to enable cross-origin access."
                )
            }
        } else {
            origins.forEach { (scheme, host) ->
                logger.info("CORS: allowing origin scheme={} host={}", scheme, host)
                allowHost(host, schemes = listOf(scheme))
            }
        }
    }
}

/**
 * Parses a comma-separated allowed-origins string into (scheme, host) pairs.
 *
 * Supports three entry shapes:
 *   "example.com"                -> ("https", "example.com")
 *   "https://example.com"        -> ("https", "example.com")
 *   "http://localhost:3000"      -> ("http", "localhost:3000")
 *
 * Blank entries are ignored.
 */
internal fun parseAllowedOrigins(raw: String): List<Pair<String, String>> {
    if (raw.isBlank()) return emptyList()
    return raw.split(",")
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map { entry ->
            when {
                entry.startsWith("http://") -> "http" to entry.removePrefix("http://")
                entry.startsWith("https://") -> "https" to entry.removePrefix("https://")
                else -> "https" to entry
            }
        }
}
