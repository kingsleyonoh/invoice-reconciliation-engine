package com.klevar.invoicerecon.e2e.helpers

import java.util.concurrent.TimeUnit

import io.ktor.server.engine.*
import io.ktor.server.netty.*

import com.klevar.invoicerecon.config.AppConfig
import com.klevar.invoicerecon.module

/**
 * Manages a real Ktor/Netty server for E2E tests.
 *
 * Unlike Ktor's `testApplication` (which runs in-process without real HTTP),
 * this starts an actual server on a random available port so E2E tests
 * exercise the full HTTP stack: port binding, middleware chain, serialization.
 *
 * Usage:
 *   val server = E2EServer.start()
 *   try {
 *       val url = server.baseUrl
 *       // hit $url/health via HTTP client
 *   } finally {
 *       server.stop()
 *   }
 */
class E2EServer private constructor(
    private val engine: ApplicationEngine,
    val port: Int,
) {
    val baseUrl: String get() = "http://localhost:$port"

    fun stop() {
        engine.stop(500, 2000, TimeUnit.MILLISECONDS)
    }

    companion object {
        /**
         * Starts the Ktor server on a random available port.
         * Blocks until the server is ready to accept connections.
         */
        fun start(): E2EServer {
            val testPort = findAvailablePort()
            val config = testConfig(testPort)

            val engine = embeddedServer(
                Netty,
                port = testPort,
                host = "0.0.0.0",
                module = { module(config) }
            )
            engine.start(wait = false)

            // Give the server a moment to bind
            waitForReady(testPort, maxAttempts = 20, delayMs = 100)

            return E2EServer(engine, testPort)
        }

        private fun testConfig(port: Int): AppConfig = AppConfig(
            port = port,
            host = "0.0.0.0",
            logLevel = "WARN",
            databaseUrl = System.getenv("DATABASE_URL") ?: "jdbc:postgresql://localhost:5444/invoice_recon",
            databaseUser = System.getenv("DATABASE_USER") ?: "invoice_recon",
            databasePassword = System.getenv("DATABASE_PASSWORD") ?: "changeme",
            databaseMaxPoolSize = 2,
            redisUrl = System.getenv("REDIS_URL") ?: "redis://localhost:6384",
            redisPassword = System.getenv("REDIS_PASSWORD") ?: "",
            natsUrl = System.getenv("NATS_URL") ?: "nats://localhost:4224",
            natsEnabled = (System.getenv("NATS_ENABLED") ?: "false").toBoolean(),
            selfRegistrationEnabled = true,
            defaultTenantName = "E2ETest",
            matchConfidenceAutoApprove = 0.95,
            matchConfidenceReview = 0.70,
            amountTolerancePercent = 0.005,
            quantityTolerancePercent = 0.02,
            dateToleranceDays = 3,
            poLookupDays = 90,
            highSeverityThresholdCents = 100000L,
            criticalSeverityThresholdCents = 1000000L,
            approvalExpiryHours = 168,
            autoApproveBelowCents = 10000L,
            notificationHubEnabled = false,
            notificationHubUrl = "",
            notificationHubApiKey = "",
            workflowEngineEnabled = false,
            workflowEngineUrl = "",
            workflowEngineApiKey = "",
            workflowApprovalId = "",
            workflowEscalationId = "",
            reconEngineEnabled = false,
            reconEngineUrl = "",
            reconEngineApiKey = "",
            reconInvoiceSourceId = "",
            reconPoSourceId = "",
            ragPlatformEnabled = false,
            ragPlatformUrl = "",
            ragPlatformApiKey = "",
            webhookHandlerSecret = "e2e-test-secret",
            matchingScheduleMinutes = 30,
            agingAlertCron = "0 8 * * *",
            reconFeedCron = "0 2 * * *",
            ragFeedCron = "0 3 * * *",
        )

        private fun findAvailablePort(): Int {
            val socket = java.net.ServerSocket(0)
            val port = socket.localPort
            socket.close()
            return port
        }

        private fun waitForReady(port: Int, maxAttempts: Int, delayMs: Long) {
            for (i in 1..maxAttempts) {
                try {
                    java.net.Socket("localhost", port).close()
                    return
                } catch (_: Exception) {
                    Thread.sleep(delayMs)
                }
            }
            throw IllegalStateException(
                "E2E server did not start on port $port after ${maxAttempts * delayMs}ms"
            )
        }
    }
}
