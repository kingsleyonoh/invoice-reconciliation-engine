package com.klevar.invoicerecon.config

import io.lettuce.core.RedisClient
import io.lettuce.core.RedisURI
import io.lettuce.core.api.StatefulRedisConnection
import io.lettuce.core.api.async.RedisAsyncCommands

import org.slf4j.LoggerFactory

/**
 * Redis connection setup using Lettuce client.
 *
 * Provides both synchronous and asynchronous connections.
 * Gracefully degrades if Redis is unreachable (connection will be null).
 *
 * Usage:
 *   val redisConfig = RedisConfig.init(appConfig)
 *   val sync = redisConfig.connection?.sync()
 *   val async = redisConfig.asyncCommands
 *   redisConfig.close() // on shutdown
 */
class RedisConfig private constructor(
    private var client: RedisClient?,
    var connection: StatefulRedisConnection<String, String>?,
    var asyncCommands: RedisAsyncCommands<String, String>?,
) {
    companion object {
        private val logger = LoggerFactory.getLogger(RedisConfig::class.java)

        /**
         * Creates a Lettuce Redis client and connects.
         * Returns RedisConfig with null connections if connection fails.
         */
        fun init(config: AppConfig): RedisConfig {
            var client: RedisClient? = null
            var connection: StatefulRedisConnection<String, String>? = null
            return try {
                logger.info("Connecting to Redis at {}", redactUrl(config.redisUrl))

                val redisUri = RedisURI.create(config.redisUrl)
                if (config.redisPassword.isNotBlank()) {
                    @Suppress("DEPRECATION")
                    redisUri.password = config.redisPassword.toCharArray()
                }

                client = RedisClient.create(redisUri)
                connection = client.connect()
                val asyncCommands = connection.async()

                // Verify connectivity with a PING
                val pingResult = connection.sync().ping()
                logger.info("Redis connected successfully (PING={})", pingResult)

                RedisConfig(client, connection, asyncCommands)
            } catch (e: Exception) {
                logger.warn("Failed to connect to Redis: {}. Operating without cache.", e.message)
                try {
                    connection?.close()
                } catch (_: Exception) {
                }
                try {
                    client?.shutdown()
                } catch (_: Exception) {
                }
                RedisConfig(null, null, null)
            }
        }

        private fun redactUrl(url: String): String {
            // Hide password in Redis URL for logging
            return url.replace(Regex("://[^@]*@"), "://****@")
        }
    }

    /**
     * Gracefully shuts down the Redis client and all connections.
     */
    fun close() {
        logger.info("Closing Redis connections")
        try {
            connection?.close()
            client?.shutdown()
        } catch (e: Exception) {
            logger.warn("Error closing Redis: {}", e.message)
        }
        connection = null
        asyncCommands = null
        client = null
    }
}
