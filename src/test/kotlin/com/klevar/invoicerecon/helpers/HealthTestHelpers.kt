package com.klevar.invoicerecon.helpers

import io.ktor.client.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.config.*
import io.ktor.server.testing.*

import com.klevar.invoicerecon.config.HealthChecker
import com.klevar.invoicerecon.config.MigrationStatus
import com.klevar.invoicerecon.config.configureContentNegotiation
import com.klevar.invoicerecon.config.configureStatusPages
import com.klevar.invoicerecon.config.healthRoutes

/**
 * Stub implementation of HealthChecker for testing.
 * Returns preconfigured values for each check method.
 */
fun stubHealthChecker(
    dbOk: Boolean = true,
    redisOk: Boolean = true,
    natsStatus: String = "disabled",
    redisStatus: String? = null,
    migrationsCurrentFlag: Boolean = true,
    pendingCount: Int = 0,
    currentVersion: String = "V010",
): HealthChecker = object : HealthChecker {

    override fun checkDb(): Boolean = dbOk

    override fun checkRedis(): String {
        if (redisStatus != null) return redisStatus
        return if (redisOk) "ok" else "error"
    }

    override fun checkNats(): String = natsStatus

    override fun checkMigrations(): MigrationStatus = MigrationStatus(
        current = migrationsCurrentFlag,
        pendingCount = pendingCount,
        version = if (dbOk) currentVersion else null,
    )
}

/**
 * Runs a Ktor test application with health routes registered.
 * Uses a stub HealthChecker instead of real infrastructure.
 */
fun healthIntegrationTest(
    checker: HealthChecker = stubHealthChecker(),
    block: suspend (HttpClient) -> Unit,
) = testApplication {
    environment {
        this.config = MapApplicationConfig()
    }
    application {
        configureContentNegotiation()
        configureStatusPages()
        healthRoutes(checker)
    }
    val client = createClient {
        install(ContentNegotiation) {
            json()
        }
    }
    block(client)
}
