package com.klevar.invoicerecon.config

import kotlin.test.assertEquals
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.helpers.DatabaseTest

/**
 * Smoke test: verifies Testcontainers PostgreSQL starts and Exposed
 * can execute queries against it.
 */
class DatabaseConnectivityTest : DatabaseTest() {

    @Test
    fun `testcontainers postgresql is running and accepting connections`() {
        assertTrue(postgres.isRunning, "PostgreSQL container should be running")
    }

    @Test
    fun `exposed can execute a simple query via testcontainers`() {
        ensureDatabase()
        val result = transaction {
            exec("SELECT 1 AS result") { rs ->
                rs.next()
                rs.getInt("result")
            }
        }
        assertEquals(1, result)
    }

    @Test
    fun `exposed can query postgresql version`() {
        ensureDatabase()
        val version = transaction {
            exec("SELECT version()") { rs ->
                rs.next()
                rs.getString("version")
            }
        }
        assertTrue(
            version?.contains("PostgreSQL") == true,
            "Version should contain 'PostgreSQL', got: $version"
        )
    }

    @Test
    fun `transaction rollback provides test isolation`() {
        ensureDatabase()

        // Create a temp table and insert data inside a rolled-back transaction
        withTestTransaction {
            exec("CREATE TEMP TABLE test_isolation (id INT)")
            exec("INSERT INTO test_isolation VALUES (42)")
            val count = exec("SELECT COUNT(*) AS cnt FROM test_isolation") { rs ->
                rs.next()
                rs.getInt("cnt")
            }
            assertEquals(1, count)
        }

        // Temp table should not exist in a new transaction (created in rolled-back tx)
        // This verifies test isolation works
        val exists = transaction {
            try {
                exec("SELECT 1 FROM test_isolation LIMIT 1") { rs ->
                    rs.next()
                }
                true
            } catch (_: Exception) {
                false
            }
        }
        assertEquals(false, exists, "Temp table from rolled-back transaction should not persist")
    }
}
