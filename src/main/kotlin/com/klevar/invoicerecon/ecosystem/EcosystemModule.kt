package com.klevar.invoicerecon.ecosystem

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.json.*

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.config.AppConfig
import com.klevar.invoicerecon.config.NatsConfig

/**
 * Lifecycle management for all ecosystem HTTP clients and publishers.
 *
 * Creates Ktor HttpClients at startup for each enabled integration and
 * provides access for dependency injection into services. Closes all
 * clients at graceful shutdown.
 *
 * Feature-flag checks: only creates actual HTTP clients when their
 * corresponding ENABLED flag is true. Disabled clients receive null
 * HttpClient and operate as no-ops.
 *
 * Usage:
 *   val ecosystem = EcosystemModule.init(config, natsConfig)
 *   ecosystem.notificationClient.sendEvent(...)
 *   ecosystem.close() // on shutdown
 */
class EcosystemModule private constructor(
    val notificationClient: NotificationClient,
    val workflowClient: WorkflowClient,
    val reconClient: ReconClient,
    val ragClient: RagClient,
    val natsPublisher: NatsPublisher,
    private val httpClients: List<HttpClient>,
) {

    companion object {
        private val logger = LoggerFactory.getLogger(EcosystemModule::class.java)

        /**
         * Initializes all ecosystem clients based on feature flags.
         *
         * @param config Application configuration with enabled flags and URLs
         * @param natsConfig NATS connection (may have null jetStream if disabled)
         * @return EcosystemModule with all clients ready for use
         */
        fun init(config: AppConfig, natsConfig: NatsConfig): EcosystemModule {
            val httpClients = mutableListOf<HttpClient>()

            // Notification Hub
            val notificationHttpClient = if (config.notificationHubEnabled) {
                createHttpClient().also { httpClients.add(it) }
            } else {
                null
            }
            val notificationClient = NotificationClient(
                enabled = config.notificationHubEnabled,
                baseUrl = config.notificationHubUrl,
                apiKey = config.notificationHubApiKey,
                httpClient = notificationHttpClient,
            )
            logger.info(
                "Notification Hub: {}",
                if (config.notificationHubEnabled) "ENABLED" else "disabled",
            )

            // Workflow Engine
            val workflowHttpClient = if (config.workflowEngineEnabled) {
                createHttpClient().also { httpClients.add(it) }
            } else {
                null
            }
            val workflowClient = WorkflowClient(
                enabled = config.workflowEngineEnabled,
                baseUrl = config.workflowEngineUrl,
                apiKey = config.workflowEngineApiKey,
                httpClient = workflowHttpClient,
            )
            logger.info(
                "Workflow Engine: {}",
                if (config.workflowEngineEnabled) "ENABLED" else "disabled",
            )

            // Recon Engine
            val reconHttpClient = if (config.reconEngineEnabled) {
                createHttpClient().also { httpClients.add(it) }
            } else {
                null
            }
            val reconClient = ReconClient(
                enabled = config.reconEngineEnabled,
                baseUrl = config.reconEngineUrl,
                apiKey = config.reconEngineApiKey,
                httpClient = reconHttpClient,
            )
            logger.info(
                "Recon Engine: {}",
                if (config.reconEngineEnabled) "ENABLED" else "disabled",
            )

            // RAG Platform
            val ragHttpClient = if (config.ragPlatformEnabled) {
                createHttpClient().also { httpClients.add(it) }
            } else {
                null
            }
            val ragClient = RagClient(
                enabled = config.ragPlatformEnabled,
                baseUrl = config.ragPlatformUrl,
                apiKey = config.ragPlatformApiKey,
                httpClient = ragHttpClient,
            )
            logger.info(
                "RAG Platform: {}",
                if (config.ragPlatformEnabled) "ENABLED" else "disabled",
            )

            // NATS Publisher
            val natsPublisher = NatsPublisher(
                enabled = config.natsEnabled,
                jetStream = natsConfig.jetStream,
            )
            logger.info(
                "NATS Publisher: {}",
                if (config.natsEnabled) "ENABLED" else "disabled",
            )

            logger.info(
                "Ecosystem module initialized: {} HTTP client(s) created",
                httpClients.size,
            )

            return EcosystemModule(
                notificationClient = notificationClient,
                workflowClient = workflowClient,
                reconClient = reconClient,
                ragClient = ragClient,
                natsPublisher = natsPublisher,
                httpClients = httpClients,
            )
        }

        private fun createHttpClient(): HttpClient {
            return HttpClient(CIO) {
                install(ContentNegotiation) {
                    json()
                }
                install(HttpTimeout) {
                    requestTimeoutMillis = 30_000
                    connectTimeoutMillis = 10_000
                    socketTimeoutMillis = 15_000
                }
                engine {
                    requestTimeout = 30_000
                    endpoint {
                        connectTimeout = 10_000
                        socketTimeout = 15_000
                    }
                }
            }
        }
    }

    /**
     * Gracefully closes all HTTP clients created by this module.
     * Safe to call multiple times (idempotent).
     */
    fun close() {
        logger.info("Closing ecosystem module: {} HTTP client(s)", httpClients.size)
        httpClients.forEach { client ->
            try {
                client.close()
            } catch (e: Exception) {
                logger.warn("Error closing ecosystem HTTP client: {}", e.message)
            }
        }
        logger.info("Ecosystem module closed")
    }
}
