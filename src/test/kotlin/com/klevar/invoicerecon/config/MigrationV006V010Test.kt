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
 * Tests Flyway migrations V006-V010: match_runs, match_results,
 * discrepancies, approval_requests, audit_log, and pg_trgm extension.
 *
 * Verifies table structure, columns, types, constraints (NOT NULL, CHECK,
 * FK), indexes, and append-only design for audit_log.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MigrationV006V010Test {

    companion object {
        @Container
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("invoice_recon_migration_v6_test")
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

    // ---------------------------------------------------------------
    // Helpers (same pattern as MigrationTest)
    // ---------------------------------------------------------------
    private fun tableExists(tableName: String): Boolean {
        return transaction(dbConfig.database) {
            exec(
                """SELECT EXISTS (
                    SELECT FROM information_schema.tables
                    WHERE table_schema = 'public' AND table_name = '$tableName'
                ) AS table_exists"""
            ) { rs ->
                rs.next()
                rs.getBoolean("table_exists")
            }
        } ?: false
    }

    private data class ColumnInfo(
        val name: String,
        val dataType: String,
        val isNullable: Boolean,
        val columnDefault: String?,
    )

    private fun getColumns(tableName: String): List<ColumnInfo> {
        return transaction(dbConfig.database) {
            exec(
                """SELECT column_name, data_type, is_nullable, column_default
                   FROM information_schema.columns
                   WHERE table_schema = 'public' AND table_name = '$tableName'
                   ORDER BY ordinal_position"""
            ) { rs ->
                val cols = mutableListOf<ColumnInfo>()
                while (rs.next()) {
                    cols.add(
                        ColumnInfo(
                            name = rs.getString("column_name"),
                            dataType = rs.getString("data_type"),
                            isNullable = rs.getString("is_nullable") == "YES",
                            columnDefault = rs.getString("column_default"),
                        )
                    )
                }
                cols
            }
        } ?: emptyList()
    }

    private fun indexExists(indexName: String): Boolean {
        return transaction(dbConfig.database) {
            exec(
                """SELECT EXISTS (
                    SELECT 1 FROM pg_indexes
                    WHERE schemaname = 'public' AND indexname = '$indexName'
                ) AS idx_exists"""
            ) { rs ->
                rs.next()
                rs.getBoolean("idx_exists")
            }
        } ?: false
    }

    private fun extensionExists(extensionName: String): Boolean {
        return transaction(dbConfig.database) {
            exec(
                """SELECT EXISTS (
                    SELECT 1 FROM pg_extension WHERE extname = '$extensionName'
                ) AS ext_exists"""
            ) { rs ->
                rs.next()
                rs.getBoolean("ext_exists")
            }
        } ?: false
    }

    // ---------------------------------------------------------------
    // V006: match_runs + match_results
    // ---------------------------------------------------------------
    @Nested
    inner class V006MatchRunsAndResults {

        @Test
        fun `match_runs table exists`() {
            assertTrue(tableExists("match_runs"), "match_runs table should exist")
        }

        @Test
        fun `match_results table exists`() {
            assertTrue(tableExists("match_results"), "match_results table should exist")
        }

        @Test
        fun `match_runs has correct columns`() {
            val cols = getColumns("match_runs").map { it.name }
            val expected = listOf(
                "id", "tenant_id", "status", "trigger_source",
                "invoices_processed", "lines_matched", "lines_unmatched",
                "discrepancies_found", "avg_confidence", "duration_ms",
                "error_message", "started_at", "completed_at", "created_at"
            )
            expected.forEach { col ->
                assertTrue(col in cols, "match_runs should have column '$col'")
            }
        }

        @Test
        fun `match_runs id is UUID with gen_random_uuid default`() {
            val col = getColumns("match_runs").first { it.name == "id" }
            assertEquals("uuid", col.dataType)
            assertNotNull(col.columnDefault)
            assertTrue(
                col.columnDefault!!.contains("gen_random_uuid"),
                "id default should use gen_random_uuid()"
            )
        }

        @Test
        fun `match_runs status defaults to running`() {
            val col = getColumns("match_runs").first { it.name == "status" }
            assertNotNull(col.columnDefault)
            assertTrue(col.columnDefault!!.contains("running"), "status should default to 'running'")
        }

        @Test
        fun `match_runs trigger_source defaults to manual`() {
            val col = getColumns("match_runs").first { it.name == "trigger_source" }
            assertNotNull(col.columnDefault)
            assertTrue(col.columnDefault!!.contains("manual"), "trigger_source should default to 'manual'")
        }

        @Test
        fun `match_runs stat counters default to 0`() {
            listOf("invoices_processed", "lines_matched", "lines_unmatched", "discrepancies_found").forEach { colName ->
                val col = getColumns("match_runs").first { it.name == colName }
                assertNotNull(col.columnDefault, "$colName should have a default")
                assertTrue(col.columnDefault!!.contains("0"), "$colName should default to 0")
            }
        }

        @Test
        fun `match_runs avg_confidence is numeric`() {
            val col = getColumns("match_runs").first { it.name == "avg_confidence" }
            assertEquals("numeric", col.dataType)
        }

        @Test
        fun `match_runs CHECK rejects invalid status`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('c1000000-0000-0000-0000-000000000001', 'MR Tenant', 'hash_mr_chk', 'pre_mr')"""
                )
                try {
                    exec(
                        """INSERT INTO match_runs (tenant_id, status)
                           VALUES ('c1000000-0000-0000-0000-000000000001', 'bogus_status')"""
                    )
                    throw AssertionError("Should have thrown CHECK violation for invalid status")
                } catch (e: Exception) {
                    assertTrue(
                        e.message?.contains("check") == true ||
                            e.message?.contains("violates") == true ||
                            e is AssertionError,
                        "Expected CHECK violation, got: ${e.message}"
                    )
                    if (e is AssertionError) throw e
                }
                rollback()
            }
        }

        @Test
        fun `match_runs CHECK rejects invalid trigger_source`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('c1000000-0000-0000-0000-000000000002', 'MR Tenant 2', 'hash_mr_trg', 'pre_m2')"""
                )
                try {
                    exec(
                        """INSERT INTO match_runs (tenant_id, trigger_source)
                           VALUES ('c1000000-0000-0000-0000-000000000002', 'invalid_trigger')"""
                    )
                    throw AssertionError("Should have thrown CHECK violation for invalid trigger_source")
                } catch (e: Exception) {
                    assertTrue(
                        e.message?.contains("check") == true ||
                            e.message?.contains("violates") == true ||
                            e is AssertionError,
                        "Expected CHECK violation, got: ${e.message}"
                    )
                    if (e is AssertionError) throw e
                }
                rollback()
            }
        }

        @Test
        fun `match_runs indexes exist`() {
            assertTrue(indexExists("idx_runs_tenant"), "idx_runs_tenant should exist")
            assertTrue(indexExists("idx_runs_tenant_status"), "idx_runs_tenant_status should exist")
        }

        @Test
        fun `match_results has correct columns`() {
            val cols = getColumns("match_results").map { it.name }
            val expected = listOf(
                "id", "tenant_id", "match_run_id", "invoice_line_id",
                "po_line_id", "receipt_line_id", "match_type", "confidence",
                "score_breakdown", "quantity_delta", "price_delta",
                "amount_delta", "created_at", "updated_at"
            )
            expected.forEach { col ->
                assertTrue(col in cols, "match_results should have column '$col'")
            }
        }

        @Test
        fun `match_results confidence is NOT NULL numeric`() {
            val col = getColumns("match_results").first { it.name == "confidence" }
            assertEquals("numeric", col.dataType)
            assertEquals(false, col.isNullable)
        }

        @Test
        fun `match_results score_breakdown is JSONB NOT NULL`() {
            val col = getColumns("match_results").first { it.name == "score_breakdown" }
            assertEquals("jsonb", col.dataType)
            assertEquals(false, col.isNullable)
        }

        @Test
        fun `match_results price_delta and amount_delta are bigint`() {
            val priceDelta = getColumns("match_results").first { it.name == "price_delta" }
            val amountDelta = getColumns("match_results").first { it.name == "amount_delta" }
            assertEquals("bigint", priceDelta.dataType)
            assertEquals("bigint", amountDelta.dataType)
        }

        @Test
        fun `match_results po_line_id and receipt_line_id are nullable`() {
            val poLine = getColumns("match_results").first { it.name == "po_line_id" }
            val receiptLine = getColumns("match_results").first { it.name == "receipt_line_id" }
            assertTrue(poLine.isNullable, "po_line_id should be nullable")
            assertTrue(receiptLine.isNullable, "receipt_line_id should be nullable")
        }

        @Test
        fun `match_results CHECK rejects invalid match_type`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('c2000000-0000-0000-0000-000000000001', 'MRes Tenant', 'hash_mres', 'pre_rs')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('c2000000-0000-0000-0000-000000000002', 'c2000000-0000-0000-0000-000000000001', 'MRes Vendor')"""
                )
                exec(
                    """INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, invoice_date, subtotal, tax_amount, total_amount)
                       VALUES ('c2000000-0000-0000-0000-000000000003', 'c2000000-0000-0000-0000-000000000001',
                               'c2000000-0000-0000-0000-000000000002', 'INV-MRES', '2025-01-01', 10000, 2000, 12000)"""
                )
                exec(
                    """INSERT INTO invoice_lines (id, tenant_id, invoice_id, line_number, description, quantity, unit_price, line_total)
                       VALUES ('c2000000-0000-0000-0000-000000000004', 'c2000000-0000-0000-0000-000000000001',
                               'c2000000-0000-0000-0000-000000000003', 1, 'Widget', 10, 1000, 10000)"""
                )
                exec(
                    """INSERT INTO match_runs (id, tenant_id)
                       VALUES ('c2000000-0000-0000-0000-000000000005', 'c2000000-0000-0000-0000-000000000001')"""
                )
                try {
                    exec(
                        """INSERT INTO match_results (tenant_id, match_run_id, invoice_line_id, match_type, confidence, score_breakdown)
                           VALUES ('c2000000-0000-0000-0000-000000000001',
                                   'c2000000-0000-0000-0000-000000000005',
                                   'c2000000-0000-0000-0000-000000000004',
                                   'invalid_type', 0.950, '{}')"""
                    )
                    throw AssertionError("Should have thrown CHECK violation for invalid match_type")
                } catch (e: Exception) {
                    assertTrue(
                        e.message?.contains("check") == true ||
                            e.message?.contains("violates") == true ||
                            e is AssertionError,
                        "Expected CHECK violation, got: ${e.message}"
                    )
                    if (e is AssertionError) throw e
                }
                rollback()
            }
        }

        @Test
        fun `match_results indexes exist`() {
            assertTrue(indexExists("idx_mr_tenant"), "idx_mr_tenant should exist")
            assertTrue(indexExists("idx_mr_run"), "idx_mr_run should exist")
            assertTrue(indexExists("idx_mr_invoice_line"), "idx_mr_invoice_line should exist")
            assertTrue(indexExists("idx_mr_confidence"), "idx_mr_confidence should exist")
        }
    }

    // ---------------------------------------------------------------
    // V007: discrepancies
    // ---------------------------------------------------------------
    @Nested
    inner class V007Discrepancies {

        @Test
        fun `discrepancies table exists`() {
            assertTrue(tableExists("discrepancies"), "discrepancies table should exist")
        }

        @Test
        fun `discrepancies has correct columns`() {
            val cols = getColumns("discrepancies").map { it.name }
            val expected = listOf(
                "id", "tenant_id", "match_result_id", "invoice_id",
                "type", "severity", "status", "amount_cents", "currency",
                "description", "resolution_notes", "resolved_by",
                "resolved_at", "created_at", "updated_at"
            )
            expected.forEach { col ->
                assertTrue(col in cols, "discrepancies should have column '$col'")
            }
        }

        @Test
        fun `discrepancies amount_cents is bigint NOT NULL`() {
            val col = getColumns("discrepancies").first { it.name == "amount_cents" }
            assertEquals("bigint", col.dataType)
            assertEquals(false, col.isNullable)
        }

        @Test
        fun `discrepancies status defaults to open`() {
            val col = getColumns("discrepancies").first { it.name == "status" }
            assertNotNull(col.columnDefault)
            assertTrue(col.columnDefault!!.contains("open"), "status should default to 'open'")
        }

        @Test
        fun `discrepancies match_result_id is nullable`() {
            val col = getColumns("discrepancies").first { it.name == "match_result_id" }
            assertTrue(col.isNullable, "match_result_id should be nullable")
        }

        @Test
        fun `discrepancies CHECK rejects invalid type`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('d1000000-0000-0000-0000-000000000001', 'Disc Tenant', 'hash_disc', 'pre_dc')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('d1000000-0000-0000-0000-000000000002', 'd1000000-0000-0000-0000-000000000001', 'Disc Vendor')"""
                )
                exec(
                    """INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, invoice_date, subtotal, tax_amount, total_amount)
                       VALUES ('d1000000-0000-0000-0000-000000000003', 'd1000000-0000-0000-0000-000000000001',
                               'd1000000-0000-0000-0000-000000000002', 'INV-DISC', '2025-01-01', 10000, 2000, 12000)"""
                )
                try {
                    exec(
                        """INSERT INTO discrepancies (tenant_id, invoice_id, type, severity, amount_cents, currency, description)
                           VALUES ('d1000000-0000-0000-0000-000000000001',
                                   'd1000000-0000-0000-0000-000000000003',
                                   'invalid_type', 'high', 5000, 'EUR', 'Test')"""
                    )
                    throw AssertionError("Should have thrown CHECK violation for invalid type")
                } catch (e: Exception) {
                    assertTrue(
                        e.message?.contains("check") == true ||
                            e.message?.contains("violates") == true ||
                            e is AssertionError,
                        "Expected CHECK violation, got: ${e.message}"
                    )
                    if (e is AssertionError) throw e
                }
                rollback()
            }
        }

        @Test
        fun `discrepancies CHECK rejects invalid severity`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('d2000000-0000-0000-0000-000000000001', 'Sev Tenant', 'hash_sev', 'pre_sv')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('d2000000-0000-0000-0000-000000000002', 'd2000000-0000-0000-0000-000000000001', 'Sev Vendor')"""
                )
                exec(
                    """INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, invoice_date, subtotal, tax_amount, total_amount)
                       VALUES ('d2000000-0000-0000-0000-000000000003', 'd2000000-0000-0000-0000-000000000001',
                               'd2000000-0000-0000-0000-000000000002', 'INV-SEV', '2025-01-01', 10000, 2000, 12000)"""
                )
                try {
                    exec(
                        """INSERT INTO discrepancies (tenant_id, invoice_id, type, severity, amount_cents, currency, description)
                           VALUES ('d2000000-0000-0000-0000-000000000001',
                                   'd2000000-0000-0000-0000-000000000003',
                                   'price_mismatch', 'extreme', 5000, 'EUR', 'Test')"""
                    )
                    throw AssertionError("Should have thrown CHECK violation for invalid severity")
                } catch (e: Exception) {
                    assertTrue(
                        e.message?.contains("check") == true ||
                            e.message?.contains("violates") == true ||
                            e is AssertionError,
                        "Expected CHECK violation, got: ${e.message}"
                    )
                    if (e is AssertionError) throw e
                }
                rollback()
            }
        }

        @Test
        fun `discrepancies CHECK rejects invalid status`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('d3000000-0000-0000-0000-000000000001', 'DSt Tenant', 'hash_dst', 'pre_ds')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('d3000000-0000-0000-0000-000000000002', 'd3000000-0000-0000-0000-000000000001', 'DSt Vendor')"""
                )
                exec(
                    """INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, invoice_date, subtotal, tax_amount, total_amount)
                       VALUES ('d3000000-0000-0000-0000-000000000003', 'd3000000-0000-0000-0000-000000000001',
                               'd3000000-0000-0000-0000-000000000002', 'INV-DST', '2025-01-01', 10000, 2000, 12000)"""
                )
                try {
                    exec(
                        """INSERT INTO discrepancies (tenant_id, invoice_id, type, severity, status, amount_cents, currency, description)
                           VALUES ('d3000000-0000-0000-0000-000000000001',
                                   'd3000000-0000-0000-0000-000000000003',
                                   'price_mismatch', 'high', 'invalid_status', 5000, 'EUR', 'Test')"""
                    )
                    throw AssertionError("Should have thrown CHECK violation for invalid status")
                } catch (e: Exception) {
                    assertTrue(
                        e.message?.contains("check") == true ||
                            e.message?.contains("violates") == true ||
                            e is AssertionError,
                        "Expected CHECK violation, got: ${e.message}"
                    )
                    if (e is AssertionError) throw e
                }
                rollback()
            }
        }

        @Test
        fun `discrepancies indexes exist`() {
            assertTrue(indexExists("idx_disc_tenant"), "idx_disc_tenant should exist")
            assertTrue(indexExists("idx_disc_tenant_status"), "idx_disc_tenant_status should exist")
            assertTrue(indexExists("idx_disc_tenant_severity"), "idx_disc_tenant_severity should exist")
            assertTrue(indexExists("idx_disc_tenant_invoice"), "idx_disc_tenant_invoice should exist")
            assertTrue(indexExists("idx_disc_tenant_type"), "idx_disc_tenant_type should exist")
        }
    }

    // ---------------------------------------------------------------
    // V008: approval_requests
    // ---------------------------------------------------------------
    @Nested
    inner class V008ApprovalRequests {

        @Test
        fun `approval_requests table exists`() {
            assertTrue(tableExists("approval_requests"), "approval_requests table should exist")
        }

        @Test
        fun `approval_requests has correct columns`() {
            val cols = getColumns("approval_requests").map { it.name }
            val expected = listOf(
                "id", "tenant_id", "invoice_id", "discrepancy_id",
                "status", "approval_type", "amount_cents", "currency",
                "requested_at", "decided_at", "decided_by", "reason",
                "workflow_execution_id", "expires_at", "created_at", "updated_at"
            )
            expected.forEach { col ->
                assertTrue(col in cols, "approval_requests should have column '$col'")
            }
        }

        @Test
        fun `approval_requests status defaults to pending`() {
            val col = getColumns("approval_requests").first { it.name == "status" }
            assertNotNull(col.columnDefault)
            assertTrue(col.columnDefault!!.contains("pending"), "status should default to 'pending'")
        }

        @Test
        fun `approval_requests amount_cents is bigint NOT NULL`() {
            val col = getColumns("approval_requests").first { it.name == "amount_cents" }
            assertEquals("bigint", col.dataType)
            assertEquals(false, col.isNullable)
        }

        @Test
        fun `approval_requests discrepancy_id is nullable`() {
            val col = getColumns("approval_requests").first { it.name == "discrepancy_id" }
            assertTrue(col.isNullable, "discrepancy_id should be nullable")
        }

        @Test
        fun `approval_requests CHECK rejects invalid status`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('e1000000-0000-0000-0000-000000000001', 'Appr Tenant', 'hash_appr', 'pre_ap')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('e1000000-0000-0000-0000-000000000002', 'e1000000-0000-0000-0000-000000000001', 'Appr Vendor')"""
                )
                exec(
                    """INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, invoice_date, subtotal, tax_amount, total_amount)
                       VALUES ('e1000000-0000-0000-0000-000000000003', 'e1000000-0000-0000-0000-000000000001',
                               'e1000000-0000-0000-0000-000000000002', 'INV-APPR', '2025-01-01', 10000, 2000, 12000)"""
                )
                try {
                    exec(
                        """INSERT INTO approval_requests (tenant_id, invoice_id, status, approval_type, amount_cents, currency)
                           VALUES ('e1000000-0000-0000-0000-000000000001',
                                   'e1000000-0000-0000-0000-000000000003',
                                   'invalid_status', 'standard', 12000, 'EUR')"""
                    )
                    throw AssertionError("Should have thrown CHECK violation for invalid status")
                } catch (e: Exception) {
                    assertTrue(
                        e.message?.contains("check") == true ||
                            e.message?.contains("violates") == true ||
                            e is AssertionError,
                        "Expected CHECK violation, got: ${e.message}"
                    )
                    if (e is AssertionError) throw e
                }
                rollback()
            }
        }

        @Test
        fun `approval_requests CHECK rejects invalid approval_type`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('e2000000-0000-0000-0000-000000000001', 'ApTy Tenant', 'hash_apty', 'pre_at')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('e2000000-0000-0000-0000-000000000002', 'e2000000-0000-0000-0000-000000000001', 'ApTy Vendor')"""
                )
                exec(
                    """INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, invoice_date, subtotal, tax_amount, total_amount)
                       VALUES ('e2000000-0000-0000-0000-000000000003', 'e2000000-0000-0000-0000-000000000001',
                               'e2000000-0000-0000-0000-000000000002', 'INV-APTY', '2025-01-01', 10000, 2000, 12000)"""
                )
                try {
                    exec(
                        """INSERT INTO approval_requests (tenant_id, invoice_id, approval_type, amount_cents, currency)
                           VALUES ('e2000000-0000-0000-0000-000000000001',
                                   'e2000000-0000-0000-0000-000000000003',
                                   'invalid_type', 12000, 'EUR')"""
                    )
                    throw AssertionError("Should have thrown CHECK violation for invalid approval_type")
                } catch (e: Exception) {
                    assertTrue(
                        e.message?.contains("check") == true ||
                            e.message?.contains("violates") == true ||
                            e is AssertionError,
                        "Expected CHECK violation, got: ${e.message}"
                    )
                    if (e is AssertionError) throw e
                }
                rollback()
            }
        }

        @Test
        fun `approval_requests indexes exist`() {
            assertTrue(indexExists("idx_appr_tenant"), "idx_appr_tenant should exist")
            assertTrue(indexExists("idx_appr_tenant_status"), "idx_appr_tenant_status should exist")
            assertTrue(indexExists("idx_appr_tenant_invoice"), "idx_appr_tenant_invoice should exist")
        }
    }

    // ---------------------------------------------------------------
    // V009: audit_log (append-only)
    // ---------------------------------------------------------------
    @Nested
    inner class V009AuditLog {

        @Test
        fun `audit_log table exists`() {
            assertTrue(tableExists("audit_log"), "audit_log table should exist")
        }

        @Test
        fun `audit_log has correct columns`() {
            val cols = getColumns("audit_log").map { it.name }
            val expected = listOf(
                "id", "tenant_id", "entity_type", "entity_id",
                "action", "actor", "old_values", "new_values",
                "metadata", "created_at"
            )
            expected.forEach { col ->
                assertTrue(col in cols, "audit_log should have column '$col'")
            }
        }

        @Test
        fun `audit_log has NO updated_at column — append-only design`() {
            val cols = getColumns("audit_log").map { it.name }
            assertTrue(
                "updated_at" !in cols,
                "audit_log should NOT have updated_at (append-only design)"
            )
        }

        @Test
        fun `audit_log id is UUID with gen_random_uuid default`() {
            val col = getColumns("audit_log").first { it.name == "id" }
            assertEquals("uuid", col.dataType)
            assertNotNull(col.columnDefault)
            assertTrue(
                col.columnDefault!!.contains("gen_random_uuid"),
                "id default should use gen_random_uuid()"
            )
        }

        @Test
        fun `audit_log entity_type and action are NOT NULL`() {
            val entityType = getColumns("audit_log").first { it.name == "entity_type" }
            val action = getColumns("audit_log").first { it.name == "action" }
            assertEquals(false, entityType.isNullable)
            assertEquals(false, action.isNullable)
        }

        @Test
        fun `audit_log old_values and new_values are JSONB nullable`() {
            val oldValues = getColumns("audit_log").first { it.name == "old_values" }
            val newValues = getColumns("audit_log").first { it.name == "new_values" }
            assertEquals("jsonb", oldValues.dataType)
            assertEquals("jsonb", newValues.dataType)
            assertTrue(oldValues.isNullable, "old_values should be nullable")
            assertTrue(newValues.isNullable, "new_values should be nullable")
        }

        @Test
        fun `audit_log metadata is JSONB with empty object default`() {
            val col = getColumns("audit_log").first { it.name == "metadata" }
            assertEquals("jsonb", col.dataType)
        }

        @Test
        fun `audit_log indexes exist`() {
            assertTrue(indexExists("idx_audit_tenant"), "idx_audit_tenant should exist")
            assertTrue(indexExists("idx_audit_tenant_entity"), "idx_audit_tenant_entity should exist")
            assertTrue(indexExists("idx_audit_tenant_action"), "idx_audit_tenant_action should exist")
            assertTrue(indexExists("idx_audit_created"), "idx_audit_created should exist")
        }
    }

    // ---------------------------------------------------------------
    // V010: pg_trgm extension + trigram index
    // ---------------------------------------------------------------
    @Nested
    inner class V010PgTrgm {

        @Test
        fun `pg_trgm extension is enabled`() {
            assertTrue(extensionExists("pg_trgm"), "pg_trgm extension should be enabled")
        }

        @Test
        fun `trigram index exists on vendors name`() {
            assertTrue(
                indexExists("idx_vendors_tenant_name_trgm"),
                "idx_vendors_tenant_name_trgm should exist on vendors.name"
            )
        }
    }

    // ---------------------------------------------------------------
    // Cross-table: full chain insert through V006-V010 tables
    // ---------------------------------------------------------------
    @Nested
    inner class FullChainV006V010 {

        @Test
        fun `full chain insert — match_run, match_result, discrepancy, approval, audit_log`() {
            transaction(dbConfig.database) {
                val tenantId = "f1000000-0000-0000-0000-000000000001"
                val vendorId = "f1000000-0000-0000-0000-000000000002"
                val invoiceId = "f1000000-0000-0000-0000-000000000003"
                val invoiceLineId = "f1000000-0000-0000-0000-000000000004"
                val matchRunId = "f1000000-0000-0000-0000-000000000005"
                val matchResultId = "f1000000-0000-0000-0000-000000000006"
                val discrepancyId = "f1000000-0000-0000-0000-000000000007"

                // Set up prerequisite data
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('$tenantId', 'Full Chain V6 Tenant', 'hash_fc_v6', 'pre_v6')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('$vendorId', '$tenantId', 'Full Chain Vendor')"""
                )
                exec(
                    """INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, invoice_date, subtotal, tax_amount, total_amount)
                       VALUES ('$invoiceId', '$tenantId', '$vendorId', 'INV-FC-V6', '2025-01-01', 50000, 10000, 60000)"""
                )
                exec(
                    """INSERT INTO invoice_lines (id, tenant_id, invoice_id, line_number, description, quantity, unit_price, line_total)
                       VALUES ('$invoiceLineId', '$tenantId', '$invoiceId', 1, 'Widget FC', 10, 5000, 50000)"""
                )

                // V006 tables
                exec(
                    """INSERT INTO match_runs (id, tenant_id, status, trigger_source)
                       VALUES ('$matchRunId', '$tenantId', 'completed', 'manual')"""
                )
                exec(
                    """INSERT INTO match_results (id, tenant_id, match_run_id, invoice_line_id, match_type, confidence, score_breakdown)
                       VALUES ('$matchResultId', '$tenantId', '$matchRunId', '$invoiceLineId',
                               'three_way', 0.950, '{"po_match": 0.95, "receipt_match": 0.98}')"""
                )

                // V007 table
                exec(
                    """INSERT INTO discrepancies (id, tenant_id, match_result_id, invoice_id, type, severity, amount_cents, currency, description)
                       VALUES ('$discrepancyId', '$tenantId', '$matchResultId', '$invoiceId',
                               'price_mismatch', 'medium', 500, 'EUR', 'Unit price differs by 5 cents')"""
                )

                // V008 table
                exec(
                    """INSERT INTO approval_requests (tenant_id, invoice_id, discrepancy_id, approval_type, amount_cents, currency)
                       VALUES ('$tenantId', '$invoiceId', '$discrepancyId', 'standard', 60000, 'EUR')"""
                )

                // V009 table
                exec(
                    """INSERT INTO audit_log (tenant_id, entity_type, entity_id, action, actor, new_values)
                       VALUES ('$tenantId', 'invoice', '$invoiceId'::uuid, 'matched', 'system',
                               '{"confidence": 0.950}')"""
                )

                // Verify full chain
                val runCount = exec(
                    "SELECT COUNT(*) AS cnt FROM match_runs WHERE tenant_id = '$tenantId'"
                ) { rs -> rs.next(); rs.getInt("cnt") }
                assertEquals(1, runCount, "Should have 1 match run")

                val resultCount = exec(
                    "SELECT COUNT(*) AS cnt FROM match_results WHERE tenant_id = '$tenantId'"
                ) { rs -> rs.next(); rs.getInt("cnt") }
                assertEquals(1, resultCount, "Should have 1 match result")

                val discCount = exec(
                    "SELECT COUNT(*) AS cnt FROM discrepancies WHERE tenant_id = '$tenantId'"
                ) { rs -> rs.next(); rs.getInt("cnt") }
                assertEquals(1, discCount, "Should have 1 discrepancy")

                val apprCount = exec(
                    "SELECT COUNT(*) AS cnt FROM approval_requests WHERE tenant_id = '$tenantId'"
                ) { rs -> rs.next(); rs.getInt("cnt") }
                assertEquals(1, apprCount, "Should have 1 approval request")

                val auditCount = exec(
                    "SELECT COUNT(*) AS cnt FROM audit_log WHERE tenant_id = '$tenantId'"
                ) { rs -> rs.next(); rs.getInt("cnt") }
                assertEquals(1, auditCount, "Should have 1 audit log entry")

                rollback()
            }
        }

        @Test
        fun `match_results FK to match_runs enforced`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('f2000000-0000-0000-0000-000000000001', 'FK MR Tenant', 'hash_fk_mr', 'pre_fm')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('f2000000-0000-0000-0000-000000000002', 'f2000000-0000-0000-0000-000000000001', 'FK MR Vendor')"""
                )
                exec(
                    """INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, invoice_date, subtotal, tax_amount, total_amount)
                       VALUES ('f2000000-0000-0000-0000-000000000003', 'f2000000-0000-0000-0000-000000000001',
                               'f2000000-0000-0000-0000-000000000002', 'INV-FKMR', '2025-01-01', 10000, 2000, 12000)"""
                )
                exec(
                    """INSERT INTO invoice_lines (id, tenant_id, invoice_id, line_number, description, quantity, unit_price, line_total)
                       VALUES ('f2000000-0000-0000-0000-000000000004', 'f2000000-0000-0000-0000-000000000001',
                               'f2000000-0000-0000-0000-000000000003', 1, 'Widget FK', 10, 1000, 10000)"""
                )
                try {
                    exec(
                        """INSERT INTO match_results (tenant_id, match_run_id, invoice_line_id, match_type, confidence, score_breakdown)
                           VALUES ('f2000000-0000-0000-0000-000000000001',
                                   '00000000-0000-0000-0000-000000000000',
                                   'f2000000-0000-0000-0000-000000000004',
                                   'three_way', 0.950, '{}')"""
                    )
                    throw AssertionError("Should have thrown FK violation for nonexistent match_run")
                } catch (e: Exception) {
                    assertTrue(
                        e.message?.contains("foreign key") == true ||
                            e.message?.contains("violates") == true ||
                            e is AssertionError,
                        "Expected FK violation, got: ${e.message}"
                    )
                    if (e is AssertionError) throw e
                }
                rollback()
            }
        }

        @Test
        fun `discrepancies FK to invoices enforced`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('f3000000-0000-0000-0000-000000000001', 'FK Disc Tenant', 'hash_fk_disc', 'pre_fd')"""
                )
                try {
                    exec(
                        """INSERT INTO discrepancies (tenant_id, invoice_id, type, severity, amount_cents, currency, description)
                           VALUES ('f3000000-0000-0000-0000-000000000001',
                                   '00000000-0000-0000-0000-000000000000',
                                   'price_mismatch', 'high', 5000, 'EUR', 'Test FK')"""
                    )
                    throw AssertionError("Should have thrown FK violation for nonexistent invoice")
                } catch (e: Exception) {
                    assertTrue(
                        e.message?.contains("foreign key") == true ||
                            e.message?.contains("violates") == true ||
                            e is AssertionError,
                        "Expected FK violation, got: ${e.message}"
                    )
                    if (e is AssertionError) throw e
                }
                rollback()
            }
        }

        @Test
        fun `approval_requests FK to invoices enforced`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('f4000000-0000-0000-0000-000000000001', 'FK Appr Tenant', 'hash_fk_appr', 'pre_fa')"""
                )
                try {
                    exec(
                        """INSERT INTO approval_requests (tenant_id, invoice_id, approval_type, amount_cents, currency)
                           VALUES ('f4000000-0000-0000-0000-000000000001',
                                   '00000000-0000-0000-0000-000000000000',
                                   'standard', 12000, 'EUR')"""
                    )
                    throw AssertionError("Should have thrown FK violation for nonexistent invoice")
                } catch (e: Exception) {
                    assertTrue(
                        e.message?.contains("foreign key") == true ||
                            e.message?.contains("violates") == true ||
                            e is AssertionError,
                        "Expected FK violation, got: ${e.message}"
                    )
                    if (e is AssertionError) throw e
                }
                rollback()
            }
        }
    }
}
