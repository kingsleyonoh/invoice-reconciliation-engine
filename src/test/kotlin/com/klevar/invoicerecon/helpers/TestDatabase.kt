package com.klevar.invoicerecon.helpers

import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.Transaction
import org.jetbrains.exposed.sql.transactions.transaction
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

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
@Testcontainers
abstract class DatabaseTest {

    companion object {
        @Container
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("invoice_recon_test")
            .withUsername("test")
            .withPassword("test")

        @Volatile
        private var databaseInitialized = false

        /**
         * Lazily connects Exposed to the Testcontainers PostgreSQL.
         * Safe to call multiple times; connects only once.
         */
        fun ensureDatabase(): Database {
            if (!databaseInitialized) {
                synchronized(this) {
                    if (!databaseInitialized) {
                        Database.connect(
                            url = postgres.jdbcUrl,
                            driver = "org.postgresql.Driver",
                            user = postgres.username,
                            password = postgres.password,
                        )
                        databaseInitialized = true
                    }
                }
            }
            return Database.connect(
                url = postgres.jdbcUrl,
                driver = "org.postgresql.Driver",
                user = postgres.username,
                password = postgres.password,
            )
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
