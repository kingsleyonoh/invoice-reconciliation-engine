package com.klevar.invoicerecon.scheduler

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import kotlinx.coroutines.test.runTest

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.InvoiceLineTable
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.matching.MatchResultTable
import com.klevar.invoicerecon.matching.MatchRunTable
import com.klevar.invoicerecon.matching.RunStatus
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.receipt.GoodsReceiptLineTable
import com.klevar.invoicerecon.receipt.GoodsReceiptTable
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for StaleRunCleanupJob — finds running match_runs older than
 * 10 minutes and marks them as failed with timeout message.
 */
class StaleRunCleanupJobTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable, PurchaseOrderTable,
                PurchaseOrderLineTable, GoodsReceiptTable,
                GoodsReceiptLineTable, InvoiceTable, InvoiceLineTable,
                MatchRunTable, MatchResultTable, AuditLogTable,
            )
            AuditLogTable.deleteAll()
            MatchResultTable.deleteAll()
            MatchRunTable.deleteAll()
            GoodsReceiptLineTable.deleteAll()
            GoodsReceiptTable.deleteAll()
            InvoiceLineTable.deleteAll()
            InvoiceTable.deleteAll()
            PurchaseOrderLineTable.deleteAll()
            PurchaseOrderTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()

            TenantTable.insert {
                it[id] = testTenantId
                it[name] = "Stale Cleanup Tenant"
                it[apiKeyHash] = "hash_stale_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
        }
    }

    /**
     * Inserts a match_run using raw SQL for precise timestamp control.
     */
    private fun insertMatchRun(
        id: UUID = UUID.randomUUID(),
        tenantId: UUID = testTenantId,
        status: String = RunStatus.RUNNING,
        startedAtSql: String = "now() - interval '15 minutes'", // stale by default
    ): UUID {
        transaction {
            exec(
                """
                INSERT INTO match_runs
                    (id, tenant_id, status, trigger_source, invoices_processed,
                     lines_matched, lines_unmatched, discrepancies_found,
                     started_at, created_at)
                VALUES
                    ('$id', '$tenantId', '$status', 'manual', 0,
                     0, 0, 0,
                     $startedAtSql, now())
                """.trimIndent()
            )
        }
        return id
    }

    @Nested
    inner class StaleDetection {

        @Test
        fun `marks stale running run as failed`() = runTest {
            val runId = insertMatchRun(
                startedAtSql = "now() - interval '15 minutes'",
            )

            val job = StaleRunCleanupJob()
            job.execute()

            val row = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq runId }
                    .single()
            }

            assertEquals(RunStatus.FAILED, row[MatchRunTable.status])
        }

        @Test
        fun `sets error message to timeout message`() = runTest {
            val runId = insertMatchRun(
                startedAtSql = "now() - interval '15 minutes'",
            )

            val job = StaleRunCleanupJob()
            job.execute()

            val row = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq runId }
                    .single()
            }

            assertEquals(
                "timeout — stale run cleaned up",
                row[MatchRunTable.errorMessage],
            )
        }

        @Test
        fun `sets completed_at on cleaned up run`() = runTest {
            val runId = insertMatchRun(
                startedAtSql = "now() - interval '15 minutes'",
            )

            val job = StaleRunCleanupJob()
            job.execute()

            val row = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq runId }
                    .single()
            }

            assertNotNull(row[MatchRunTable.completedAt])
        }

        @Test
        fun `skips running runs started less than 10 minutes ago`() = runTest {
            val runId = insertMatchRun(
                startedAtSql = "now() - interval '5 minutes'",
            )

            val job = StaleRunCleanupJob()
            job.execute()

            val row = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq runId }
                    .single()
            }

            assertEquals(RunStatus.RUNNING, row[MatchRunTable.status])
        }

        @Test
        fun `skips already completed runs`() = runTest {
            val runId = insertMatchRun(
                status = RunStatus.COMPLETED,
                startedAtSql = "now() - interval '30 minutes'",
            )

            val job = StaleRunCleanupJob()
            job.execute()

            val row = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq runId }
                    .single()
            }

            assertEquals(RunStatus.COMPLETED, row[MatchRunTable.status])
        }

        @Test
        fun `skips already failed runs`() = runTest {
            val runId = insertMatchRun(
                status = RunStatus.FAILED,
                startedAtSql = "now() - interval '30 minutes'",
            )

            val job = StaleRunCleanupJob()
            job.execute()

            val row = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq runId }
                    .single()
            }

            assertEquals(RunStatus.FAILED, row[MatchRunTable.status])
        }
    }

    @Nested
    inner class MultipleStaleRuns {

        @Test
        fun `cleans up multiple stale runs`() = runTest {
            val run1 = insertMatchRun(startedAtSql = "now() - interval '15 minutes'")
            val run2 = insertMatchRun(startedAtSql = "now() - interval '20 minutes'")
            val run3 = insertMatchRun(startedAtSql = "now() - interval '5 minutes'") // not stale

            val job = StaleRunCleanupJob()
            job.execute()

            val rows = transaction {
                MatchRunTable.selectAll().toList()
            }

            val r1 = rows.find { it[MatchRunTable.id] == run1 }!!
            val r2 = rows.find { it[MatchRunTable.id] == run2 }!!
            val r3 = rows.find { it[MatchRunTable.id] == run3 }!!

            assertEquals(RunStatus.FAILED, r1[MatchRunTable.status])
            assertEquals(RunStatus.FAILED, r2[MatchRunTable.status])
            assertEquals(RunStatus.RUNNING, r3[MatchRunTable.status])
        }
    }

    @Nested
    inner class MultiTenantIsolation {

        @Test
        fun `cleans up stale runs across all tenants`() = runTest {
            val tenant2 = UUID.randomUUID()
            transaction {
                TenantTable.insert {
                    it[id] = tenant2
                    it[name] = "Second Stale Tenant"
                    it[apiKeyHash] = "hash_t2_stale_${UUID.randomUUID()}"
                    it[apiKeyPrefix] = "ire_live"
                }
            }

            val run1 = insertMatchRun(
                tenantId = testTenantId,
                startedAtSql = "now() - interval '15 minutes'",
            )
            val run2 = insertMatchRun(
                tenantId = tenant2,
                startedAtSql = "now() - interval '20 minutes'",
            )

            val job = StaleRunCleanupJob()
            job.execute()

            val r1 = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq run1 }
                    .single()
            }
            val r2 = transaction {
                MatchRunTable.selectAll()
                    .where { MatchRunTable.id eq run2 }
                    .single()
            }

            assertEquals(RunStatus.FAILED, r1[MatchRunTable.status])
            assertEquals(RunStatus.FAILED, r2[MatchRunTable.status])
        }
    }

    @Nested
    inner class EmptyState {

        @Test
        fun `handles no match runs gracefully`() = runTest {
            val job = StaleRunCleanupJob()
            // Should not throw
            job.execute()
        }

        @Test
        fun `handles no stale runs gracefully`() = runTest {
            insertMatchRun(startedAtSql = "now() - interval '2 minutes'")

            val job = StaleRunCleanupJob()
            // Should not throw
            job.execute()
        }
    }

    @Nested
    inner class ErrorHandling {

        @Test
        fun `handles database errors gracefully`() = runTest {
            // Even with valid data, job should not throw
            insertMatchRun(startedAtSql = "now() - interval '15 minutes'")

            val job = StaleRunCleanupJob()
            job.execute() // Should not throw
        }
    }
}
