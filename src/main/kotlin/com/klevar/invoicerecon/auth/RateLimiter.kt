package com.klevar.invoicerecon.auth

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.*
import io.ktor.server.request.*
import io.ktor.server.response.*

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.config.ErrorDetail
import com.klevar.invoicerecon.config.ErrorResponse
import com.klevar.invoicerecon.config.requestId

/**
 * In-memory per-tenant rate limiter using sliding window algorithm.
 *
 * Rate limits from PRD Section 8b:
 * - 5/min for register (global, since no auth)
 * - 100/min for GET endpoints
 * - 50/min for POST/PUT
 * - 10/min for batch operations
 * - 20/min for settings
 *
 * Returns 429 Too Many Requests with Retry-After header when exceeded.
 */

private val logger = LoggerFactory.getLogger("RateLimiter")

/**
 * Rate limit configuration for a specific endpoint category.
 */
data class RateLimitConfig(
    val maxRequests: Int,
    val windowMs: Long = 60_000L,
)

/**
 * Sliding window entry: stores request timestamps within the window.
 */
private data class RateWindow(
    val timestamps: MutableList<Long> = mutableListOf(),
)

/** Global rate limiter state. Keyed by compositeKey (tenantId + category). */
private val rateLimitStore = ConcurrentHashMap<String, RateWindow>()
private val sweepCounter = AtomicInteger(0)
private const val EVICT_INTERVAL = 256
private const val EVICT_SIZE_THRESHOLD = 1000

/** Rate limit configurations by endpoint category. */
private val RATE_LIMITS = mapOf(
    "register" to RateLimitConfig(maxRequests = 5),
    "settings" to RateLimitConfig(maxRequests = 20),
    "batch" to RateLimitConfig(maxRequests = 10),
    "post" to RateLimitConfig(maxRequests = 50),
    "get" to RateLimitConfig(maxRequests = 100),
)

/** Periodically removes expired buckets to prevent unbounded memory growth. */
private fun evictExpiredWindows(nowMs: Long) {
    if (rateLimitStore.size < EVICT_SIZE_THRESHOLD) return
    val count = sweepCounter.incrementAndGet()
    if (count % EVICT_INTERVAL != 0) return

    val maxWindowMs = RATE_LIMITS.values.maxOfOrNull { it.windowMs } ?: 60_000L
    val cutoff = nowMs - maxWindowMs
    val iterator = rateLimitStore.entries.iterator()
    while (iterator.hasNext()) {
        val entry = iterator.next()
        val window = entry.value
        val isEmpty = synchronized(window) {
            window.timestamps.removeAll { it <= cutoff }
            window.timestamps.isEmpty()
        }
        if (isEmpty) {
            iterator.remove()
        }
    }
}

/**
 * Determines the rate limit category for a request.
 */
internal fun classifyRequest(method: HttpMethod, path: String): String {
    if (path == "/api/tenants/register") return "register"
    if (path.endsWith("/settings")) return "settings"
    if (path.contains("/batch") || path.contains("/import")) return "batch"
    return when (method) {
        HttpMethod.Get -> "get"
        HttpMethod.Post, HttpMethod.Put -> "post"
        else -> "get"
    }
}

/**
 * Checks if a request is within rate limits. Returns the remaining seconds
 * to wait if rate limited, or null if allowed.
 */
internal fun checkRateLimit(
    compositeKey: String,
    category: String,
    nowMs: Long,
): Int? {
    val config = RATE_LIMITS[category] ?: return null
    evictExpiredWindows(nowMs)
    val window = rateLimitStore.getOrPut(compositeKey) { RateWindow() }

    synchronized(window) {
        val cutoff = nowMs - config.windowMs
        window.timestamps.removeAll { it <= cutoff }

        if (window.timestamps.size >= config.maxRequests) {
            val oldestInWindow = window.timestamps.minOrNull() ?: nowMs
            val retryAfterMs = (oldestInWindow + config.windowMs) - nowMs
            return ((retryAfterMs / 1000) + 1).toInt().coerceAtLeast(1)
        }

        window.timestamps.add(nowMs)
        return null
    }
}

/**
 * Clears all rate limit state. Used in tests to reset between test runs.
 */
fun clearRateLimitState() {
    rateLimitStore.clear()
}

/**
 * Returns a stable rate-limit key for the caller's remote IP.
 *
 * Falls back to the constant "anonymous" when the remote host is blank
 * or unresolvable so that rate limits still apply globally rather than
 * creating a fresh bucket per request.
 */
internal fun remoteIpKey(call: ApplicationCall): String {
    val remote = try {
        call.request.origin.remoteHost
    } catch (_: Exception) {
        null
    }
    return if (remote.isNullOrBlank()) "anonymous" else "ip:$remote"
}

/**
 * Installs rate limiting as a Ktor phase interceptor.
 *
 * Must be called AFTER configureTenantAuth() so that tenant is
 * available in call attributes for per-tenant keying.
 *
 * For public endpoints (register), uses "global" as the tenant key.
 * For authenticated endpoints, uses the tenant ID.
 */
fun Application.configureRateLimiting() {
    intercept(ApplicationCallPipeline.Plugins) {
        val path = call.request.path()

        // Only rate-limit /api/ routes
        if (!path.startsWith("/api/")) return@intercept

        val method = call.request.httpMethod
        val category = classifyRequest(method, path)

        // For register (public, no tenant yet), key by remote IP so each
        // client is limited independently. Falls back to "anonymous" when
        // the remote host is unavailable (ensures a global ceiling).
        // For authenticated endpoints, key by tenant ID.
        val rateKey = if (category == "register") {
            remoteIpKey(call)
        } else {
            try {
                call.tenant().id.toString()
            } catch (_: Exception) {
                "anonymous:${remoteIpKey(call)}"
            }
        }

        val compositeKey = "$rateKey:$category"
        val retryAfter = checkRateLimit(
            compositeKey,
            category,
            System.currentTimeMillis(),
        )

        if (retryAfter != null) {
            logger.warn(
                "Rate limit exceeded: key={} category={}",
                compositeKey,
                category,
            )
            call.response.header("Retry-After", retryAfter.toString())
            call.respond(
                HttpStatusCode.TooManyRequests,
                ErrorResponse(
                    ErrorDetail(
                        code = "RATE_LIMITED",
                        message = "Too many requests. Retry after $retryAfter seconds.",
                        requestId = call.requestId(),
                    )
                )
            )
            finish()
            return@intercept
        }
    }
}
