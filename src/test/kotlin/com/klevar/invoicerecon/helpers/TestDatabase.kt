package com.klevar.invoicerecon.helpers

import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.Transaction
import org.jetbrains.exposed.sql.transactions.transaction
import org.testcontainers.containers.PostgreSQLContainer

/**
 * Shared Testcontainers PostgreSQL instance for integration tests.
 *
 * Usage:
 *   class MyTest : DatabaseTest() {
 *       @Test fun myTest() = withTestTransaction { ... }
 *   }
 *
 * The container is started once per JVM (singleton), so test classes
 * share a single PostgreSQL instance for speed.
 */
abstract class DatabaseTest {

    companion object {
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("invoice_recon_test")
            .withUsername("test")
            .withPassword("test")
            .withLabel("swarm.owner", "mega-s5-inv")

        /**
         * Lazily starts the singleton Testcontainers PostgreSQL container and
         * points Exposed's default database at it. Always re-binds
         * [Database.connect] so tests like DatabaseConfigTest that temporarily
         * replace and close the default HikariCP pool cannot break later tests.
         */
        fun ensureDatabase(): Database {
            return synchronized(this) {
                if (!postgres.isRunning) {
                    postgres.start()
                }
                Database.connect(
                    url = postgres.jdbcUrl,
                    driver = "org.postgresql.Driver",
                    user = postgres.username,
                    password = postgres.password,
                )
            }
        }
    }

    /**
     * Runs a block inside a transaction that is rolled back after the test,
     * providing test isolation without deleting data manually.
     */
    fun <T> withTestTransaction(block: Transaction.() -> T): T {
        ensureDatabase()
        return transaction {
            val result = block()
            rollback()
            result
        }
    }
}
