package com.klevar.invoicerecon.config

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource

import org.flywaydb.core.Flyway
import org.jetbrains.exposed.sql.Database
import org.slf4j.LoggerFactory

/**
 * PostgreSQL + Exposed DSL setup with HikariCP connection pooling
 * and Flyway migration integration.
 *
 * Initialization order:
 * 1. Configure HikariCP data source from AppConfig
 * 2. Run Flyway migrations against the data source
 * 3. Connect Exposed to the data source
 *
 * Usage:
 *   val dbConfig = DatabaseConfig.init(appConfig)
 *   // ... use dbConfig.database for Exposed transactions
 *   dbConfig.close() // on shutdown
 */
class DatabaseConfig private constructor(
    val dataSource: HikariDataSource,
    val database: Database,
) {
    companion object {
        private val logger = LoggerFactory.getLogger(DatabaseConfig::class.java)

        /**
         * Creates HikariCP pool, runs Flyway migrations, connects Exposed.
         */
        fun init(config: AppConfig): DatabaseConfig {
            logger.info("Initializing database connection pool")

            val maxPool = config.databaseMaxPoolSize.coerceAtLeast(1)
            val hikariConfig = HikariConfig().apply {
                poolName = "invoice-recon-pool"
                jdbcUrl = config.databaseUrl
                username = config.databaseUser
                password = config.databasePassword
                maximumPoolSize = maxPool
                minimumIdle = (maxPool / 4).coerceAtLeast(1).coerceAtMost(maxPool)
                connectionTimeout = 10_000L
                idleTimeout = 300_000L
                maxLifetime = 1_800_000L
                keepaliveTime = 300_000L
                driverClassName = "org.postgresql.Driver"
                isAutoCommit = false

                addDataSourceProperty("cachePrepStmts", "true")
                addDataSourceProperty("prepStmtCacheSize", "250")
                addDataSourceProperty("prepStmtCacheSqlLimit", "2048")
            }

            val dataSource = HikariDataSource(hikariConfig)

            return try {
                runMigrations(dataSource)

                val database = Database.connect(dataSource)
                logger.info("Database connected via HikariCP (pool size: {})", maxPool)

                DatabaseConfig(dataSource, database)
            } catch (e: Exception) {
                logger.error("Database initialization failed; closing HikariCP pool: {}", e.message)
                try {
                    dataSource.close()
                } catch (closeErr: Exception) {
                    logger.warn("Error closing HikariCP pool after init failure: {}", closeErr.message)
                }
                throw e
            }
        }

        private fun runMigrations(dataSource: HikariDataSource) {
            logger.info("Running Flyway migrations")
            val result = Flyway.configure()
                .dataSource(dataSource)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .load()
                .migrate()
            logger.info(
                "Flyway migrations complete: {} applied, schema version: {}",
                result.migrationsExecuted,
                result.targetSchemaVersion,
            )
        }
    }

    /**
     * Gracefully shuts down the HikariCP connection pool.
     */
    fun close() {
        logger.info("Closing database connection pool")
        dataSource.close()
    }
}
