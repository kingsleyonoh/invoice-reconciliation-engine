package com.klevar.invoicerecon.config

import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.helpers.testAppConfig

/**
 * Tests for NatsConfig — verifies feature-flag behavior.
 * No Testcontainers NATS needed; we test the disabled path.
 */
class NatsConfigTest {

    @Nested
    inner class FeatureFlag {

        @Test
        fun `init with natsEnabled false returns NatsConfig with null connection`() {
            val config = testAppConfig().copy(natsEnabled = false)
            val natsConfig = NatsConfig.init(config)

            assertNotNull(natsConfig, "NatsConfig object should be returned even when disabled")
            assertNull(natsConfig.connection, "Connection should be null when NATS is disabled")
            assertNull(natsConfig.jetStream, "JetStream should be null when NATS is disabled")
        }

        @Test
        fun `close on disabled config does not throw`() {
            val config = testAppConfig().copy(natsEnabled = false)
            val natsConfig = NatsConfig.init(config)
            natsConfig.close() // Should not throw
        }
    }

    @Nested
    inner class Configuration {

        @Test
        fun `natsEnabled defaults to false in test config`() {
            val config = testAppConfig()
            assertTrue(!config.natsEnabled, "NATS should be disabled by default in tests")
        }
    }
}
