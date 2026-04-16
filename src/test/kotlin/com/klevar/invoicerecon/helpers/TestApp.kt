package com.klevar.invoicerecon.helpers

import io.ktor.client.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.config.*
import io.ktor.server.testing.*

import com.klevar.invoicerecon.auth.clearRateLimitState
import com.klevar.invoicerecon.config.AppConfig
import com.klevar.invoicerecon.module

/**
 * Creates an AppConfig suitable for integration tests.
 *
 * Uses Testcontainers PostgreSQL URL when a container is available,
 * otherwise falls back to defaults (for non-DB tests).
 */
fun testAppConfig(
    databaseUrl: String = "jdbc:postgresql://localhost:5432/test",
    databaseUser: String = "test",
    databasePassword: String = "test",
): AppConfig = AppConfig(
    port = 0,
    host = "0.0.0.0",
    logLevel = "DEBUG",
    allowedOrigins = "",
    databaseUrl = databaseUrl,
    databaseUser = databaseUser,
    databasePassword = databasePassword,
    databaseMaxPoolSize = 5,
    redisUrl = "redis://localhost:6379",
    redisPassword = "",
    natsUrl = "nats://localhost:4222",
    natsEnabled = false,
    selfRegistrationEnabled = true,
    defaultTenantName = "TestTenant",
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
    webhookHandlerSecret = "test-secret",
    matchingScheduleMinutes = 30,
    agingAlertCron = "0 8 * * *",
    reconFeedCron = "0 2 * * *",
    ragFeedCron = "0 3 * * *",
)

/**
 * Runs a Ktor test application with the full module configured.
 *
 * Overrides the default application.conf to prevent auto-module loading
 * (which fails because our module(config) requires a parameter).
 *
 * Usage:
 *   @Test fun `health endpoint returns OK`() = integrationTest { client ->
 *       val response = client.get("/health")
 *       assertEquals(HttpStatusCode.OK, response.status)
 *   }
 */
fun integrationTest(
    config: AppConfig = testAppConfig(),
    block: suspend (HttpClient) -> Unit,
) = testApplication {
    environment {
        this.config = MapApplicationConfig()
    }
    application {
        module(config, initInfrastructure = false)
    }
    val client = createClient {
        install(ContentNegotiation) {
            json()
        }
    }
    block(client)
}

/**
 * Runs a Ktor test application with auth module configured.
 *
 * This variant installs TenantAuth, RateLimiting, and TenantRoutes
 * on top of the base module. The Testcontainers PostgreSQL database
 * must be initialized by the test class (extend DatabaseTest).
 *
 * Usage:
 *   class MyAuthTest : DatabaseTest() {
 *       @Test fun `protected route returns 401`() = authIntegrationTest { client ->
 *           val response = client.get("/api/tenants/me")
 *           assertEquals(HttpStatusCode.Unauthorized, response.status)
 *       }
 *   }
 */
fun authIntegrationTest(
    selfRegistrationEnabled: Boolean = false,
    block: suspend (HttpClient) -> Unit,
) {
    clearRateLimitState()
    val config = testAppConfig().copy(selfRegistrationEnabled = selfRegistrationEnabled)
    testApplication {
        environment {
            this.config = MapApplicationConfig()
        }
        application {
            module(config, initInfrastructure = false)
        }
        val client = createClient {
            install(ContentNegotiation) {
                json()
            }
        }
        block(client)
    }
}
