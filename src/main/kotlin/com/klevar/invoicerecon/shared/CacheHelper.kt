package com.klevar.invoicerecon.shared

import io.lettuce.core.api.StatefulRedisConnection

import org.slf4j.LoggerFactory

/**
 * Redis-backed cache helper for expensive lookups.
 *
 * Pattern: call expensive operations ONCE per request, not per service.
 * Each lookup is cached in Redis with a configurable TTL.
 *
 * Usage (after vendor module is built):
 *   val vendorCache = CacheHelper(redisConnection, prefix = "vendor", ttlSeconds = 300)
 *   val vendor = vendorCache.getOrLoad("tenant:$tenantId:vendor:$vendorId") {
 *       vendorService.findById(tenantId, vendorId)
 *   }
 *
 * This is a SKELETON — will be fleshed out when the vendor module is built.
 * The core pattern is established here so all modules use a consistent
 * caching approach from the start.
 */
class CacheHelper(
    private val redis: StatefulRedisConnection<String, String>?,
    private val prefix: String,
    private val ttlSeconds: Long = 300,
) {
    private val logger = LoggerFactory.getLogger(CacheHelper::class.java)

    /**
     * Returns cached value if present, otherwise calls [loader], caches the
     * result, and returns it. If Redis is unavailable, falls back to calling
     * [loader] directly (no cache).
     *
     * @param key Cache key (will be prefixed with [prefix]:)
     * @param loader Function that produces the value when not cached
     */
    fun getOrLoad(key: String, loader: () -> String?): String? {
        val fullKey = "$prefix:$key"

        if (redis == null) {
            logger.debug("Redis not available, calling loader directly for key={}", fullKey)
            return loader()
        }

        return try {
            val cached = redis.sync().get(fullKey)
            if (cached != null) {
                logger.debug("Cache hit for key={}", fullKey)
                return cached
            }

            logger.debug("Cache miss for key={}, calling loader", fullKey)
            val value = loader()
            if (value != null) {
                redis.sync().setex(fullKey, ttlSeconds, value)
            }
            value
        } catch (e: Exception) {
            logger.warn("Redis error for key={}, falling back to loader: {}", fullKey, e.message)
            loader()
        }
    }

    /**
     * Explicitly invalidates a cached entry.
     */
    fun invalidate(key: String) {
        val fullKey = "$prefix:$key"
        try {
            redis?.sync()?.del(fullKey)
            logger.debug("Invalidated cache key={}", fullKey)
        } catch (e: Exception) {
            logger.warn("Redis error invalidating key={}: {}", fullKey, e.message)
        }
    }

    /**
     * Invalidates all entries matching the prefix pattern.
     * Use sparingly — SCAN-based, not atomic.
     */
    fun invalidateAll() {
        try {
            val commands = redis?.sync() ?: return
            var cursor = io.lettuce.core.ScanCursor.INITIAL
            do {
                val result = commands.scan(
                    cursor,
                    io.lettuce.core.ScanArgs().match("$prefix:*").limit(100)
                )
                if (result.keys.isNotEmpty()) {
                    commands.del(*result.keys.toTypedArray())
                }
                cursor = result
            } while (!cursor.isFinished)
            logger.debug("Invalidated all cache entries with prefix={}", prefix)
        } catch (e: Exception) {
            logger.warn("Redis error invalidating prefix={}: {}", prefix, e.message)
        }
    }
}
