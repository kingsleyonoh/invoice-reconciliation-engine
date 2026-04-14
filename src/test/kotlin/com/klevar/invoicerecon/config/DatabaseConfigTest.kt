package com.klevar.invoicerecon.config

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

import com.klevar.invoicerecon.helpers.testAppConfig

/**
 * Tests for DatabaseConfig — verifies HikariCP pooling, Exposed connection,
 * and Flyway migration integration using Testcontainers PostgreSQL.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DatabaseConfigTest {

    companion object {
        @Container
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("invoice_recon_test")
            .withUsername("test")
            .withPassword("test")
    }

    private lateinit var dbConfig: DatabaseConfig

    @BeforeAll
    fun setUp() {
        val config = testAppConfig(
            databaseUrl = postgres.jdbcUrl,
            databaseUser = postgres.username,
            databasePassword = postgres.password,
        )
        dbConfig = DatabaseConfig.init(config)
    }

    @AfterAll
    fun tearDown() {
        dbConfig.close()
    }

    @Nested
    inner class ConnectionSetup {

        @Test
        fun `init returns a DatabaseConfig with active HikariCP data source`() {
            assertNotNull(dbConfig)
            assertNotNull(dbConfig.dataSource)
            assertTrue(dbConfig.dataSource.isRunning, "HikariCP pool should be running")
        }

        @Test
        fun `exposed can execute queries through HikariCP pool`() {
            val result = transaction(dbConfig.database) {
                exec("SELECT 1 AS result") { rs ->
                    rs.next()
                    rs.getInt("result")
                }
            }
            assertEquals(1, result)
        }

        @Test
        fun `hikari pool size matches config`() {
            assertEquals(5, dbConfig.dataSource.maximumPoolSize)
        }
    }

    @Nested
    inner class FlywayMigration {

        @Test
        fun `flyway runs migrations on init`() {
            val exists = transaction(dbConfig.database) {
                exec(
                    "SELECT EXISTS (SELECT FROM information_schema.tables WHERE table_name = 'flyway_schema_history') AS table_exists"
                ) { rs ->
                    rs.next()
                    rs.getBoolean("table_exists")
                }
            }
            assertTrue(exists == true, "flyway_schema_history table should exist after init")
        }
    }

    @Nested
    inner class GracefulShutdown {

        @Test
        fun `close shuts down the HikariCP pool`() {
            val separateConfig = testAppConfig(
                databaseUrl = postgres.jdbcUrl,
                databaseUser = postgres.username,
                databasePassword = postgres.password,
            )
            val separateDb = DatabaseConfig.init(separateConfig)
            assertTrue(separateDb.dataSource.isRunning)

            separateDb.close()
            assertTrue(separateDb.dataSource.isClosed, "Pool should be closed after close()")
        }
    }
}
