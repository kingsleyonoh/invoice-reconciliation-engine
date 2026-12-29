package com.klevar.invoicerecon.config

import io.nats.client.Connection
import io.nats.client.JetStream
import io.nats.client.JetStreamManagement
import io.nats.client.Nats
import io.nats.client.Options
import io.nats.client.api.StreamConfiguration
import io.nats.client.api.StorageType

import org.slf4j.LoggerFactory

/**
 * NATS JetStream connection setup, feature-flagged via [AppConfig.natsEnabled].
 *
 * When disabled, all properties are null and close() is a no-op.
 * When enabled, connects to NATS and creates/updates the required stream
 * for invoice discrepancy events.
 *
 * Usage:
 *   val natsConfig = NatsConfig.init(appConfig)
 *   val js = natsConfig.jetStream  // null if disabled
 *   natsConfig.close() // on shutdown
 */
class NatsConfig private constructor(
    val connection: Connection?,
    val jetStream: JetStream?,
) {
    companion object {
        private val logger = LoggerFactory.getLogger(NatsConfig::class.java)

        private const val STREAM_NAME = "INVOICE_EVENTS"
        private const val SUBJECT_DISCREPANCY = "invoice.discrepancy.detected"

        /**
         * Initializes NATS connection if enabled, otherwise returns
         * a NatsConfig with null connections.
         */
        fun init(config: AppConfig): NatsConfig {
            if (!config.natsEnabled) {
                logger.info("NATS is disabled (NATS_ENABLED=false), skipping connection")
                return NatsConfig(null, null)
            }

            var connection: Connection? = null
            return try {
                logger.info("Connecting to NATS at {}", config.natsUrl)

                val options = Options.Builder()
                    .server(config.natsUrl)
                    .maxReconnects(-1)
                    .reconnectWait(java.time.Duration.ofSeconds(2))
                    .connectionTimeout(java.time.Duration.ofSeconds(5))
                    .build()

                connection = Nats.connect(options)
                val jetStream = connection.jetStream()

                ensureStream(connection)

                logger.info("NATS connected, JetStream ready (stream={})", STREAM_NAME)
                NatsConfig(connection, jetStream)
            } catch (e: Exception) {
                logger.warn("Failed to connect to NATS: {}. Operating without NATS.", e.message)
                try {
                    connection?.close()
                } catch (_: Exception) {
                }
                NatsConfig(null, null)
            }
        }

        private fun ensureStream(connection: Connection) {
            val jsm: JetStreamManagement = connection.jetStreamManagement()

            val streamConfig = StreamConfiguration.builder()
                .name(STREAM_NAME)
                .subjects(SUBJECT_DISCREPANCY)
                .storageType(StorageType.File)
                .replicas(1)
                .build()

            try {
                jsm.updateStream(streamConfig)
                logger.debug("Updated existing stream: {}", STREAM_NAME)
            } catch (_: Exception) {
                jsm.addStream(streamConfig)
                logger.info("Created stream: {}", STREAM_NAME)
            }
        }
    }

    /**
     * Gracefully closes the NATS connection.
     */
    fun close() {
        if (connection != null) {
            logger.info("Closing NATS connection")
            try {
                connection.close()
            } catch (e: Exception) {
                logger.warn("Error closing NATS: {}", e.message)
            }
        }
    }
}
