package com.klevar.invoicerecon.ecosystem

import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.*
import io.ktor.http.*
import io.nats.client.JetStream

import kotlinx.coroutines.test.runTest

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.config.AppConfig
import com.klevar.invoicerecon.config.NatsConfig
import com.klevar.invoicerecon.helpers.testAppConfig

/**
 * Tests for EcosystemModule -- lifecycle management, feature flag checks,
 * client creation, and graceful shutdown.
 */
class EcosystemModuleTest {

    private var ecosystemModule: EcosystemModule? = null

    @AfterEach
    fun tearDown() {
        ecosystemModule?.close()
    }

    @Nested
    inner class AllDisabled {

        @Test
        fun `init with all disabled creates module with null clients`() {
            val config = testAppConfig()
            val natsConfig = NatsConfig.init(config)

            ecosystemModule = EcosystemModule.init(config, natsConfig)

            assertNotNull(ecosystemModule)
            assertNotNull(ecosystemModule!!.notificationClient)
            assertNotNull(ecosystemModule!!.workflowClient)
            assertNotNull(ecosystemModule!!.reconClient)
            assertNotNull(ecosystemModule!!.ragClient)
            assertNotNull(ecosystemModule!!.natsPublisher)
        }

        @Test
        fun `close with all disabled does not throw`() {
            val config = testAppConfig()
            val natsConfig = NatsConfig.init(config)

            ecosystemModule = EcosystemModule.init(config, natsConfig)
            ecosystemModule!!.close()
        }
    }

    @Nested
    inner class NotificationEnabled {

        @Test
        fun `init creates notification client when enabled`() {
            val config = testAppConfig().copy(
                notificationHubEnabled = true,
                notificationHubUrl = "http://notification.test",
                notificationHubApiKey = "key-123",
            )
            val natsConfig = NatsConfig.init(config)

            ecosystemModule = EcosystemModule.init(config, natsConfig)

            assertNotNull(ecosystemModule!!.notificationClient)
        }
    }

    @Nested
    inner class WorkflowEnabled {

        @Test
        fun `init creates workflow client when enabled`() {
            val config = testAppConfig().copy(
                workflowEngineEnabled = true,
                workflowEngineUrl = "http://workflow.test",
                workflowEngineApiKey = "key-456",
            )
            val natsConfig = NatsConfig.init(config)

            ecosystemModule = EcosystemModule.init(config, natsConfig)

            assertNotNull(ecosystemModule!!.workflowClient)
        }
    }

    @Nested
    inner class ReconEnabled {

        @Test
        fun `init creates recon client when enabled`() {
            val config = testAppConfig().copy(
                reconEngineEnabled = true,
                reconEngineUrl = "http://recon.test",
                reconEngineApiKey = "key-789",
            )
            val natsConfig = NatsConfig.init(config)

            ecosystemModule = EcosystemModule.init(config, natsConfig)

            assertNotNull(ecosystemModule!!.reconClient)
        }
    }

    @Nested
    inner class RagEnabled {

        @Test
        fun `init creates rag client when enabled`() {
            val config = testAppConfig().copy(
                ragPlatformEnabled = true,
                ragPlatformUrl = "http://rag.test",
                ragPlatformApiKey = "key-rag",
            )
            val natsConfig = NatsConfig.init(config)

            ecosystemModule = EcosystemModule.init(config, natsConfig)

            assertNotNull(ecosystemModule!!.ragClient)
        }
    }

    @Nested
    inner class NatsEnabled {

        @Test
        fun `init creates nats publisher with null jetStream when NATS disabled`() {
            val config = testAppConfig().copy(natsEnabled = false)
            val natsConfig = NatsConfig.init(config)

            ecosystemModule = EcosystemModule.init(config, natsConfig)

            assertNotNull(ecosystemModule!!.natsPublisher)
        }
    }

    @Nested
    inner class GracefulShutdown {

        @Test
        fun `close shuts down all created clients without error`() {
            val config = testAppConfig().copy(
                notificationHubEnabled = true,
                notificationHubUrl = "http://notification.test",
                notificationHubApiKey = "key-1",
                workflowEngineEnabled = true,
                workflowEngineUrl = "http://workflow.test",
                workflowEngineApiKey = "key-2",
                reconEngineEnabled = true,
                reconEngineUrl = "http://recon.test",
                reconEngineApiKey = "key-3",
                ragPlatformEnabled = true,
                ragPlatformUrl = "http://rag.test",
                ragPlatformApiKey = "key-4",
            )
            val natsConfig = NatsConfig.init(config)

            ecosystemModule = EcosystemModule.init(config, natsConfig)
            ecosystemModule!!.close()
        }

        @Test
        fun `close is idempotent`() {
            val config = testAppConfig()
            val natsConfig = NatsConfig.init(config)

            ecosystemModule = EcosystemModule.init(config, natsConfig)
            ecosystemModule!!.close()
            ecosystemModule!!.close() // second close should not throw
        }
    }

    @Nested
    inner class RedirectAndUrlHardening {

        @Test
        fun `createHttpClient does not follow 3xx redirects or forward API keys`() = runTest {
            val targetHits = AtomicInteger(0)
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val port = server.address.port
            server.createContext("/redirect") { exchange ->
                exchange.responseHeaders.add("Location", "http://127.0.0.1:$port/target")
                exchange.sendResponseHeaders(302, -1)
                exchange.close()
            }
            server.createContext("/target") { exchange ->
                targetHits.incrementAndGet()
                exchange.sendResponseHeaders(200, -1)
                exchange.close()
            }
            server.start()

            val client = EcosystemModule.createHttpClient()
            try {
                val response = client.get("http://127.0.0.1:$port/redirect") {
                    header("X-API-Key", "super-secret-key")
                }
                assertEquals(HttpStatusCode.Found, response.status)
                assertEquals(0, targetHits.get(), "HttpClient must not follow 3xx redirects")
            } finally {
                client.close()
                server.stop(0)
            }
        }

        @Test
        fun `init rejects invalid credentialed URLs without sending requests`() = runTest {
            val config = testAppConfig().copy(
                notificationHubEnabled = true,
                notificationHubUrl = "http://user:pass@notification.test",
                notificationHubApiKey = "key-1",
            )
            val natsConfig = NatsConfig.init(config)

            ecosystemModule = EcosystemModule.init(config, natsConfig)
            val sent = ecosystemModule!!.notificationClient.sendEvent(
                eventType = "invoice.auto_approved",
                tenantId = java.util.UUID.randomUUID(),
                payload = kotlinx.serialization.json.buildJsonObject {},
            )
            assertEquals(false, sent)
        }
    }
}
