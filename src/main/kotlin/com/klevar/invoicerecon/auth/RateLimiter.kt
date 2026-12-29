package com.klevar.invoicerecon.auth

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
private val bucketCount = AtomicInteger(0)
private val sweepCounter = AtomicInteger(0)
private val evictionInProgress = AtomicBoolean(false)
private val lastEvictionMs = AtomicLong(-1L)

internal const val MAX_BUCKETS = 10_000
private const val EVICT_INTERVAL = 256
private const val EVICT_SIZE_THRESHOLD = 1_000
internal const val EVICT_COOLDOWN_MS = 5_000L

/** Rate limit configurations by endpoint category. */
private val RATE_LIMITS = mapOf(
    "register" to RateLimitConfig(maxRequests = 5),
    "settings" to RateLimitConfig(maxRequests = 20),
    "batch" to RateLimitConfig(maxRequests = 10),
    "post" to RateLimitConfig(maxRequests = 50),
    "get" to RateLimitConfig(maxRequests = 100),
)

/**
 * Atomically reserves a slot for a new rate-limit bucket, enforcing [MAX_BUCKETS]
 * even under concurrent bursts.
 */
private fun tryAcquireBucketSlot(): Boolean {
    while (true) {
        val current = bucketCount.get()
        if (current >= MAX_BUCKETS) return false
        if (bucketCount.compareAndSet(current, current + 1)) return true
    }
}

/**
 * Atomically removes expired buckets using [ConcurrentHashMap.computeIfPresent]
 * so active buckets can never be dropped concurrently.
 *
 * Protected by a single-flight [AtomicBoolean] guard and [EVICT_COOLDOWN_MS]
 * so eviction scans never overlap or thrash under an active flood.
 */
internal fun evictExpiredWindows(nowMs: Long, force: Boolean = false) {
    if (!force) {
        if (rateLimitStore.size < EVICT_SIZE_THRESHOLD) return
        val count = sweepCounter.incrementAndGet()
        if (count % EVICT_INTERVAL != 0) return
    }

    val last = lastEvictionMs.get()
    if (last >= 0L && nowMs >= last && nowMs - last < EVICT_COOLDOWN_MS) return
    if (!evictionInProgress.compareAndSet(false, true)) return

    try {
        val recheck = lastEvictionMs.get()
        if (recheck >= 0L && nowMs >= recheck && nowMs - recheck < EVICT_COOLDOWN_MS) return
        lastEvictionMs.set(nowMs)

        val maxWindowMs = RATE_LIMITS.values.maxOfOrNull { it.windowMs } ?: 60_000L
        val cutoff = nowMs - maxWindowMs
        for (key in rateLimitStore.keys) {
            rateLimitStore.computeIfPresent(key) { _, window ->
                window.timestamps.removeAll { it <= cutoff }
                if (window.timestamps.isEmpty()) {
                    bucketCount.decrementAndGet()
                    null
                } else {
                    window
                }
            }
        }
    } finally {
        evictionInProgress.set(false)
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
 *
 * Fails closed for unseen keys when [MAX_BUCKETS] is reached after pruning,
 * while still allowing existing keys within their rate limit.
 */
internal fun checkRateLimit(
    compositeKey: String,
    category: String,
    nowMs: Long,
): Int? {
    val config = RATE_LIMITS[category] ?: return null
    evictExpiredWindows(nowMs)

    var handled = false
    var retryAfter: Int? = null

    fun applyLimit(window: RateWindow): RateWindow {
        val cutoff = nowMs - config.windowMs
        window.timestamps.removeAll { it <= cutoff }

        if (window.timestamps.size >= config.maxRequests) {
            val oldestInWindow = window.timestamps.minOrNull() ?: nowMs
            val retryAfterMs = (oldestInWindow + config.windowMs) - nowMs
            retryAfter = ((retryAfterMs / 1000) + 1).toInt().coerceAtLeast(1)
        } else {
            window.timestamps.add(nowMs)
        }
        return window
    }

    // Existing key fast-path: atomic under map bin lock, never blocked by MAX_BUCKETS.
    rateLimitStore.computeIfPresent(compositeKey) { _, window ->
        handled = true
        applyLimit(window)
    }
    if (handled) return retryAfter

    // Unseen key: reserve a bucket slot (triggering cooldown-guarded prune if full).
    if (!tryAcquireBucketSlot()) {
        evictExpiredWindows(nowMs, force = true)
        if (!tryAcquireBucketSlot()) {
            return (config.windowMs / 1000L).toInt().coerceAtLeast(1)
        }
    }

    // Atomically insert or update; release the extra slot if another thread created it first.
    rateLimitStore.compute(compositeKey) { _, existing ->
        if (existing != null) {
            bucketCount.decrementAndGet()
            applyLimit(existing)
        } else {
            applyLimit(RateWindow())
        }
    }

    return retryAfter
}

/**
 * Returns the current number of tracked rate-limit buckets. Used in tests.
 */
internal fun rateLimitBucketCount(): Int = rateLimitStore.size

/**
 * Clears all rate limit state. Used in tests to reset between test runs.
 */
fun clearRateLimitState() {
    rateLimitStore.clear()
    bucketCount.set(0)
    sweepCounter.set(0)
    lastEvictionMs.set(-1L)
    evictionInProgress.set(false)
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
