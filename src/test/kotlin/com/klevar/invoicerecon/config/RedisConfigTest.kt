package com.klevar.invoicerecon.config

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.GenericContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

import com.klevar.invoicerecon.helpers.testAppConfig

/**
 * Tests for RedisConfig — verifies Lettuce connection via Testcontainers Redis.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RedisConfigTest {

    companion object {
        @Container
        @JvmStatic
        val redis: GenericContainer<*> = GenericContainer("redis:7-alpine")
            .withExposedPorts(6379)
    }

    private lateinit var redisConfig: RedisConfig

    @BeforeAll
    fun setUp() {
        val config = testAppConfig().copy(
            redisUrl = "redis://${redis.host}:${redis.getMappedPort(6379)}",
        )
        redisConfig = RedisConfig.init(config)
    }

    @AfterAll
    fun tearDown() {
        redisConfig.close()
    }

    @Nested
    inner class ConnectionSetup {

        @Test
        fun `init returns a RedisConfig with active connection`() {
            assertNotNull(redisConfig)
            assertNotNull(redisConfig.connection)
            assertTrue(redisConfig.connection!!.isOpen, "Redis connection should be open")
        }

        @Test
        fun `can set and get a value via sync commands`() {
            val commands = redisConfig.connection!!.sync()
            commands.set("test-key", "test-value")
            val result = commands.get("test-key")
            assertEquals("test-value", result)
            commands.del("test-key")
        }

        @Test
        fun `async commands are available`() {
            assertNotNull(redisConfig.asyncCommands)
        }
    }

    @Nested
    inner class GracefulShutdown {

        @Test
        fun `close shuts down the Redis client`() {
            val separateConfig = testAppConfig().copy(
                redisUrl = "redis://${redis.host}:${redis.getMappedPort(6379)}",
            )
            val separateRedis = RedisConfig.init(separateConfig)
            assertNotNull(separateRedis.connection)

            separateRedis.close()
            // After close, connection should not be usable
            assertNull(separateRedis.connection)
        }
    }
}
