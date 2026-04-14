package com.klevar.invoicerecon.config

import com.zaxxer.hikari.HikariDataSource

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.util.pipeline.*

import io.nats.client.Connection

import kotlinx.serialization.Serializable
import org.flywaydb.core.Flyway
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("HealthRoutes")

// --- Response DTOs ---

@Serializable
data class HealthResponse(
    val status: String,
    val db: String,
    val redis: String,
    val nats: String,
)

@Serializable
data class DbHealthResponse(
    val status: String,
    val migrations: String,
    val version: String?,
)

@Serializable
data class ReadyResponse(
    val status: String,
    val db: Boolean,
    val migrations_current: Boolean,
)

// --- Health Checker Interface ---

/**
 * Abstraction for health checks, allowing real infrastructure checks
 * in production and stub implementations in tests.
 */
interface HealthChecker {
    /** Returns true if PostgreSQL is reachable (SELECT 1). */
    fun checkDb(): Boolean

    /** Returns "ok", "error", or "disabled" for Redis connectivity. */
    fun checkRedis(): String

    /** Returns "ok", "error", or "disabled" for NATS connectivity. */
    fun checkNats(): String

    /** Returns migration status (current, pending count, version). */
    fun checkMigrations(): MigrationStatus
}

data class MigrationStatus(
    val current: Boolean,
    val pendingCount: Int,
    val version: String?,
)

// --- Production Health Checker ---

/**
 * Production implementation that checks real infrastructure services.
 */
class DefaultHealthChecker(
    private val dataSource: HikariDataSource?,
    private val redisConfig: RedisConfig?,
    private val natsConfig: NatsConfig?,
    private val appConfig: AppConfig,
) : HealthChecker {

    override fun checkDb(): Boolean {
        return try {
            dataSource?.connection?.use { conn ->
                conn.prepareStatement("SELECT 1").use { stmt ->
                    stmt.executeQuery().use { rs ->
                        rs.next()
                    }
                }
            } ?: false
        } catch (e: Exception) {
            logger.warn("DB health check failed: {}", e.message)
            false
        }
    }

    override fun checkRedis(): String {
        val redis = redisConfig ?: return "disabled"
        val conn = redis.connection ?: return "disabled"
        return try {
            val pong = conn.sync().ping()
            if (pong == "PONG") "ok" else "error"
        } catch (e: Exception) {
            logger.warn("Redis health check failed: {}", e.message)
            "error"
        }
    }

    override fun checkNats(): String {
        if (!appConfig.natsEnabled) return "disabled"
        val conn = natsConfig?.connection ?: return "error"
        return try {
            if (conn.status == Connection.Status.CONNECTED) "ok" else "error"
        } catch (e: Exception) {
            logger.warn("NATS health check failed: {}", e.message)
            "error"
        }
    }

    override fun checkMigrations(): MigrationStatus {
        return try {
            val ds = dataSource ?: return MigrationStatus(false, 0, null)
            val flyway = Flyway.configure()
                .dataSource(ds)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .load()

            val info = flyway.info()
            val pending = info.pending()
            val current = info.current()
            val version = current?.version?.toString()

            MigrationStatus(
                current = pending.isEmpty(),
                pendingCount = pending.size,
                version = version,
            )
        } catch (e: Exception) {
            logger.warn("Migration check failed: {}", e.message)
            MigrationStatus(false, 0, null)
        }
    }
}

// --- Route Registration ---

/**
 * Registers health check routes: /health, /health/db, /health/ready.
 * These are PUBLIC endpoints — no authentication required.
 */
fun Application.healthRoutes(checker: HealthChecker) {
    routing {
        route("/health") {
            get { handleHealthCheck(checker) }
            get("/db") { handleDbCheck(checker) }
            get("/ready") { handleReadyCheck(checker) }
        }
    }
}

/**
 * GET /health — overall service health with DB, Redis, NATS status.
 */
private suspend fun PipelineContext<Unit, ApplicationCall>.handleHealthCheck(checker: HealthChecker) {
    val dbStatus = if (checker.checkDb()) "ok" else "error"
    val redisStatus = checker.checkRedis()
    val natsStatus = checker.checkNats()

    val hasError = dbStatus == "error" || redisStatus == "error" || natsStatus == "error"
    val overallStatus = if (hasError) "degraded" else "ok"
    val statusCode = if (hasError) HttpStatusCode.ServiceUnavailable else HttpStatusCode.OK

    call.respond(statusCode, HealthResponse(
        status = overallStatus,
        db = dbStatus,
        redis = redisStatus,
        nats = natsStatus,
    ))
}

/**
 * GET /health/db — PostgreSQL + migration status.
 */
private suspend fun PipelineContext<Unit, ApplicationCall>.handleDbCheck(checker: HealthChecker) {
    val dbOk = checker.checkDb()

    if (!dbOk) {
        call.respond(HttpStatusCode.ServiceUnavailable, DbHealthResponse(
            status = "error",
            migrations = "unknown",
            version = null,
        ))
        return
    }

    val migrationStatus = checker.checkMigrations()
    val migrationsLabel = if (migrationStatus.current) {
        "current"
    } else {
        "pending ${migrationStatus.pendingCount}"
    }

    call.respond(HttpStatusCode.OK, DbHealthResponse(
        status = "ok",
        migrations = migrationsLabel,
        version = migrationStatus.version,
    ))
}

/**
 * GET /health/ready — readiness probe (DB + migrations current).
 */
private suspend fun PipelineContext<Unit, ApplicationCall>.handleReadyCheck(checker: HealthChecker) {
    val dbOk = checker.checkDb()
    val migrationsOk = if (dbOk) checker.checkMigrations().current else false

    val ready = dbOk && migrationsOk
    val statusCode = if (ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable

    call.respond(statusCode, ReadyResponse(
        status = if (ready) "ready" else "not_ready",
        db = dbOk,
        migrations_current = migrationsOk,
    ))
}
