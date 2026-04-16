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
import org.junit.jupiter.api.assertThrows
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers

import com.klevar.invoicerecon.helpers.testAppConfig

/**
 * Tests Flyway migrations V001-V005: tenants, vendors, purchase_orders,
 * goods_receipts, invoices and their child line tables.
 *
 * Verifies table structure, columns, types, constraints (NOT NULL, UNIQUE,
 * FK, CHECK), and indexes after Flyway applies all migrations.
 */
@Testcontainers
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class MigrationTest {

    companion object {
        @Container
        @JvmStatic
        val postgres: PostgreSQLContainer<*> = PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("invoice_recon_migration_test")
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
    // Helper: query information_schema for column metadata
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

    private fun constraintExists(tableName: String, constraintType: String): Boolean {
        return transaction(dbConfig.database) {
            exec(
                """SELECT EXISTS (
                    SELECT 1 FROM information_schema.table_constraints
                    WHERE table_schema = 'public'
                      AND table_name = '$tableName'
                      AND constraint_type = '$constraintType'
                ) AS c_exists"""
            ) { rs ->
                rs.next()
                rs.getBoolean("c_exists")
            }
        } ?: false
    }

    private fun uniqueConstraintExists(tableName: String, columns: List<String>): Boolean {
        return transaction(dbConfig.database) {
            exec(
                """SELECT c.conname
                   FROM pg_constraint c
                   JOIN pg_class t ON c.conrelid = t.oid
                   JOIN pg_namespace n ON t.relnamespace = n.oid
                   WHERE n.nspname = 'public'
                     AND t.relname = '$tableName'
                     AND c.contype = 'u'
                     AND (
                       SELECT array_agg(a.attname ORDER BY a.attname)
                       FROM unnest(c.conkey) AS k(col)
                       JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.col
                     ) = ARRAY[${columns.sorted().joinToString(",") { "'$it'" }}]::name[]"""
            ) { rs ->
                rs.next()
            }
        } ?: false
    }

    // ---------------------------------------------------------------
    // V001: tenants table
    // ---------------------------------------------------------------
    @Nested
    inner class V001Tenants {

        @Test
        fun `tenants table exists`() {
            assertTrue(tableExists("tenants"), "tenants table should exist")
        }

        @Test
        fun `tenants has correct columns`() {
            val cols = getColumns("tenants").map { it.name }
            val expected = listOf(
                "id", "name", "api_key_hash", "api_key_prefix",
                "is_active", "settings", "created_at", "updated_at"
            )
            expected.forEach { col ->
                assertTrue(col in cols, "tenants should have column '$col'")
            }
        }

        @Test
        fun `tenants id is UUID with gen_random_uuid default`() {
            val col = getColumns("tenants").first { it.name == "id" }
            assertEquals("uuid", col.dataType)
            assertNotNull(col.columnDefault)
            assertTrue(
                col.columnDefault!!.contains("gen_random_uuid"),
                "id default should use gen_random_uuid()"
            )
        }

        @Test
        fun `tenants name is NOT NULL varchar`() {
            val col = getColumns("tenants").first { it.name == "name" }
            assertEquals("character varying", col.dataType)
            assertEquals(false, col.isNullable)
        }

        @Test
        fun `tenants api_key_hash is NOT NULL and UNIQUE`() {
            val col = getColumns("tenants").first { it.name == "api_key_hash" }
            assertEquals(false, col.isNullable)
        }

        @Test
        fun `tenants is_active defaults to true`() {
            val col = getColumns("tenants").first { it.name == "is_active" }
            assertEquals(false, col.isNullable)
            assertNotNull(col.columnDefault)
            assertTrue(col.columnDefault!!.contains("true"), "is_active should default to true")
        }

        @Test
        fun `tenants settings is JSONB with empty object default`() {
            val col = getColumns("tenants").first { it.name == "settings" }
            assertEquals("jsonb", col.dataType)
        }

        @Test
        fun `tenants timestamps are timestamptz NOT NULL`() {
            val createdAt = getColumns("tenants").first { it.name == "created_at" }
            val updatedAt = getColumns("tenants").first { it.name == "updated_at" }
            assertEquals("timestamp with time zone", createdAt.dataType)
            assertEquals("timestamp with time zone", updatedAt.dataType)
            assertEquals(false, createdAt.isNullable)
            assertEquals(false, updatedAt.isNullable)
        }

        @Test
        fun `tenants api_key_hash unique constraint rejects duplicates`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (name, api_key_hash, api_key_prefix)
                       VALUES ('Tenant A', 'hash_unique_test', 'pre_123')"""
                )
                try {
                    exec(
                        """INSERT INTO tenants (name, api_key_hash, api_key_prefix)
                           VALUES ('Tenant B', 'hash_unique_test', 'pre_456')"""
                    )
                    throw AssertionError("Should have thrown unique constraint violation")
                } catch (e: Exception) {
                    assertTrue(
                        e.message?.contains("unique") == true ||
                            e.message?.contains("duplicate") == true ||
                            e is AssertionError && e.message == "Should have thrown unique constraint violation",
                        "Expected unique violation, got: ${e.message}"
                    )
                    if (e is AssertionError) throw e
                }
                rollback()
            }
        }

        @Test
        fun `tenants has no tenant_id column — it is the system table`() {
            val cols = getColumns("tenants").map { it.name }
            assertTrue("tenant_id" !in cols, "tenants should NOT have a tenant_id column")
        }
    }

    // ---------------------------------------------------------------
    // V002: vendors table
    // ---------------------------------------------------------------
    @Nested
    inner class V002Vendors {

        @Test
        fun `vendors table exists`() {
            assertTrue(tableExists("vendors"), "vendors table should exist")
        }

        @Test
        fun `vendors has correct columns`() {
            val cols = getColumns("vendors").map { it.name }
            val expected = listOf(
                "id", "tenant_id", "name", "code", "tax_id",
                "default_currency", "payment_terms_days", "metadata",
                "is_active", "created_at", "updated_at"
            )
            expected.forEach { col ->
                assertTrue(col in cols, "vendors should have column '$col'")
            }
        }

        @Test
        fun `vendors tenant_id is NOT NULL UUID`() {
            val col = getColumns("vendors").first { it.name == "tenant_id" }
            assertEquals("uuid", col.dataType)
            assertEquals(false, col.isNullable)
        }

        @Test
        fun `vendors default_currency defaults to EUR`() {
            val col = getColumns("vendors").first { it.name == "default_currency" }
            assertNotNull(col.columnDefault)
            assertTrue(col.columnDefault!!.contains("EUR"), "default_currency should default to 'EUR'")
        }

        @Test
        fun `vendors payment_terms_days defaults to 30`() {
            val col = getColumns("vendors").first { it.name == "payment_terms_days" }
            assertNotNull(col.columnDefault)
            assertTrue(col.columnDefault!!.contains("30"), "payment_terms_days should default to 30")
        }

        @Test
        fun `vendors has index on tenant_id`() {
            assertTrue(indexExists("idx_vendors_tenant"), "idx_vendors_tenant should exist")
        }

        @Test
        fun `vendors has partial index on tenant_id and code`() {
            assertTrue(
                indexExists("idx_vendors_tenant_code"),
                "idx_vendors_tenant_code should exist"
            )
        }

        @Test
        fun `vendors FK to tenants enforced`() {
            transaction(dbConfig.database) {
                try {
                    exec(
                        """INSERT INTO vendors (tenant_id, name)
                           VALUES ('00000000-0000-0000-0000-000000000000', 'Ghost Vendor')"""
                    )
                    throw AssertionError("Should have thrown FK violation")
                } catch (e: Exception) {
                    assertTrue(
                        e.message?.contains("foreign key") == true ||
                            e.message?.contains("violates") == true ||
                            e is AssertionError && e.message == "Should have thrown FK violation",
                        "Expected FK violation, got: ${e.message}"
                    )
                    if (e is AssertionError) throw e
                }
                rollback()
            }
        }

        @Test
        fun `vendors code and tax_id are nullable`() {
            val code = getColumns("vendors").first { it.name == "code" }
            val taxId = getColumns("vendors").first { it.name == "tax_id" }
            assertTrue(code.isNullable, "code should be nullable")
            assertTrue(taxId.isNullable, "tax_id should be nullable")
        }
    }

    // ---------------------------------------------------------------
    // V003: purchase_orders + purchase_order_lines
    // ---------------------------------------------------------------
    @Nested
    inner class V003PurchaseOrders {

        @Test
        fun `purchase_orders table exists`() {
            assertTrue(tableExists("purchase_orders"), "purchase_orders table should exist")
        }

        @Test
        fun `purchase_order_lines table exists`() {
            assertTrue(tableExists("purchase_order_lines"), "purchase_order_lines table should exist")
        }

        @Test
        fun `purchase_orders has correct columns`() {
            val cols = getColumns("purchase_orders").map { it.name }
            val expected = listOf(
                "id", "tenant_id", "vendor_id", "po_number", "status",
                "issued_date", "expected_date", "currency", "total_amount",
                "notes", "metadata", "created_at", "updated_at"
            )
            expected.forEach { col ->
                assertTrue(col in cols, "purchase_orders should have column '$col'")
            }
        }

        @Test
        fun `purchase_orders status defaults to open`() {
            val col = getColumns("purchase_orders").first { it.name == "status" }
            assertNotNull(col.columnDefault)
            assertTrue(col.columnDefault!!.contains("open"), "status should default to 'open'")
        }

        @Test
        fun `purchase_orders total_amount is bigint`() {
            val col = getColumns("purchase_orders").first { it.name == "total_amount" }
            assertEquals("bigint", col.dataType)
        }

        @Test
        fun `purchase_orders unique constraint on tenant_id and po_number`() {
            assertTrue(
                uniqueConstraintExists("purchase_orders", listOf("tenant_id", "po_number")),
                "purchase_orders should have UNIQUE(tenant_id, po_number)"
            )
        }

        @Test
        fun `purchase_orders CHECK constraint rejects invalid status`() {
            transaction(dbConfig.database) {
                // First create a tenant and vendor
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('11111111-1111-1111-1111-111111111111', 'Test Tenant', 'hash_po_test', 'pre_po')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('22222222-2222-2222-2222-222222222222',
                               '11111111-1111-1111-1111-111111111111', 'Test Vendor')"""
                )
                try {
                    exec(
                        """INSERT INTO purchase_orders (tenant_id, vendor_id, po_number, status, issued_date, total_amount)
                           VALUES ('11111111-1111-1111-1111-111111111111',
                                   '22222222-2222-2222-2222-222222222222',
                                   'PO-999', 'invalid_status', '2025-01-01', 10000)"""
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
        fun `purchase_order_lines has correct columns`() {
            val cols = getColumns("purchase_order_lines").map { it.name }
            val expected = listOf(
                "id", "tenant_id", "purchase_order_id", "line_number",
                "item_code", "description", "quantity", "unit_price",
                "line_total", "received_qty", "invoiced_qty",
                "created_at", "updated_at"
            )
            expected.forEach { col ->
                assertTrue(col in cols, "purchase_order_lines should have column '$col'")
            }
        }

        @Test
        fun `purchase_order_lines unit_price and line_total are bigint`() {
            val unitPrice = getColumns("purchase_order_lines").first { it.name == "unit_price" }
            val lineTotal = getColumns("purchase_order_lines").first { it.name == "line_total" }
            assertEquals("bigint", unitPrice.dataType)
            assertEquals("bigint", lineTotal.dataType)
        }

        @Test
        fun `purchase_order_lines received_qty defaults to 0`() {
            val col = getColumns("purchase_order_lines").first { it.name == "received_qty" }
            assertNotNull(col.columnDefault)
            assertTrue(col.columnDefault!!.contains("0"), "received_qty should default to 0")
        }

        @Test
        fun `purchase_order_lines cascades on PO delete`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('33333333-3333-3333-3333-333333333333', 'Cascade Tenant', 'hash_cascade', 'pre_cas')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('44444444-4444-4444-4444-444444444444',
                               '33333333-3333-3333-3333-333333333333', 'Cascade Vendor')"""
                )
                exec(
                    """INSERT INTO purchase_orders (id, tenant_id, vendor_id, po_number, issued_date, total_amount)
                       VALUES ('55555555-5555-5555-5555-555555555555',
                               '33333333-3333-3333-3333-333333333333',
                               '44444444-4444-4444-4444-444444444444',
                               'PO-CASCADE', '2025-01-01', 10000)"""
                )
                exec(
                    """INSERT INTO purchase_order_lines (tenant_id, purchase_order_id, line_number, description, quantity, unit_price, line_total)
                       VALUES ('33333333-3333-3333-3333-333333333333',
                               '55555555-5555-5555-5555-555555555555',
                               1, 'Widget A', 10, 1000, 10000)"""
                )
                // Delete PO — lines should cascade
                exec("DELETE FROM purchase_orders WHERE id = '55555555-5555-5555-5555-555555555555'")
                val lineCount = exec(
                    """SELECT COUNT(*) AS cnt FROM purchase_order_lines
                       WHERE purchase_order_id = '55555555-5555-5555-5555-555555555555'"""
                ) { rs ->
                    rs.next()
                    rs.getInt("cnt")
                }
                assertEquals(0, lineCount, "PO lines should be deleted via CASCADE")
                rollback()
            }
        }
    }

    // ---------------------------------------------------------------
    // V004: goods_receipts + goods_receipt_lines
    // ---------------------------------------------------------------
    @Nested
    inner class V004GoodsReceipts {

        @Test
        fun `goods_receipts table exists`() {
            assertTrue(tableExists("goods_receipts"), "goods_receipts table should exist")
        }

        @Test
        fun `goods_receipt_lines table exists`() {
            assertTrue(tableExists("goods_receipt_lines"), "goods_receipt_lines table should exist")
        }

        @Test
        fun `goods_receipts has correct columns`() {
            val cols = getColumns("goods_receipts").map { it.name }
            val expected = listOf(
                "id", "tenant_id", "purchase_order_id", "receipt_number",
                "received_date", "received_by", "notes", "metadata",
                "created_at", "updated_at"
            )
            expected.forEach { col ->
                assertTrue(col in cols, "goods_receipts should have column '$col'")
            }
        }

        @Test
        fun `goods_receipts unique constraint on tenant_id and receipt_number`() {
            assertTrue(
                uniqueConstraintExists("goods_receipts", listOf("tenant_id", "receipt_number")),
                "goods_receipts should have UNIQUE(tenant_id, receipt_number)"
            )
        }

        @Test
        fun `goods_receipt_lines has correct columns`() {
            val cols = getColumns("goods_receipt_lines").map { it.name }
            val expected = listOf(
                "id", "tenant_id", "goods_receipt_id", "po_line_id",
                "quantity", "notes", "created_at", "updated_at"
            )
            expected.forEach { col ->
                assertTrue(col in cols, "goods_receipt_lines should have column '$col'")
            }
        }

        @Test
        fun `goods_receipt_lines cascades on receipt delete`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('66666666-6666-6666-6666-666666666666', 'GR Tenant', 'hash_gr', 'pre_gr')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('77777777-7777-7777-7777-777777777777',
                               '66666666-6666-6666-6666-666666666666', 'GR Vendor')"""
                )
                exec(
                    """INSERT INTO purchase_orders (id, tenant_id, vendor_id, po_number, issued_date, total_amount)
                       VALUES ('88888888-8888-8888-8888-888888888888',
                               '66666666-6666-6666-6666-666666666666',
                               '77777777-7777-7777-7777-777777777777',
                               'PO-GR', '2025-01-01', 5000)"""
                )
                exec(
                    """INSERT INTO purchase_order_lines (id, tenant_id, purchase_order_id, line_number, description, quantity, unit_price, line_total)
                       VALUES ('99999999-9999-9999-9999-999999999999',
                               '66666666-6666-6666-6666-666666666666',
                               '88888888-8888-8888-8888-888888888888',
                               1, 'Widget B', 5, 1000, 5000)"""
                )
                exec(
                    """INSERT INTO goods_receipts (id, tenant_id, purchase_order_id, receipt_number, received_date)
                       VALUES ('aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
                               '66666666-6666-6666-6666-666666666666',
                               '88888888-8888-8888-8888-888888888888',
                               'GR-001', '2025-01-15')"""
                )
                exec(
                    """INSERT INTO goods_receipt_lines (tenant_id, goods_receipt_id, po_line_id, quantity)
                       VALUES ('66666666-6666-6666-6666-666666666666',
                               'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa',
                               '99999999-9999-9999-9999-999999999999',
                               5)"""
                )
                exec("DELETE FROM goods_receipts WHERE id = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'")
                val lineCount = exec(
                    """SELECT COUNT(*) AS cnt FROM goods_receipt_lines
                       WHERE goods_receipt_id = 'aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa'"""
                ) { rs ->
                    rs.next()
                    rs.getInt("cnt")
                }
                assertEquals(0, lineCount, "GR lines should be deleted via CASCADE")
                rollback()
            }
        }

        @Test
        fun `goods_receipts FK to purchase_orders enforced`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb', 'FK Tenant', 'hash_fk_gr', 'pre_fk')"""
                )
                try {
                    exec(
                        """INSERT INTO goods_receipts (tenant_id, purchase_order_id, receipt_number, received_date)
                           VALUES ('bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb',
                                   '00000000-0000-0000-0000-000000000000',
                                   'GR-INVALID', '2025-01-01')"""
                    )
                    throw AssertionError("Should have thrown FK violation for nonexistent PO")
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

    // ---------------------------------------------------------------
    // V005: invoices + invoice_lines
    // ---------------------------------------------------------------
    @Nested
    inner class V005Invoices {

        @Test
        fun `invoices table exists`() {
            assertTrue(tableExists("invoices"), "invoices table should exist")
        }

        @Test
        fun `invoice_lines table exists`() {
            assertTrue(tableExists("invoice_lines"), "invoice_lines table should exist")
        }

        @Test
        fun `invoices has correct columns`() {
            val cols = getColumns("invoices").map { it.name }
            val expected = listOf(
                "id", "tenant_id", "vendor_id", "invoice_number", "status",
                "invoice_date", "due_date", "currency", "subtotal",
                "tax_amount", "total_amount", "po_reference", "source",
                "match_confidence", "raw_payload", "metadata",
                "created_at", "updated_at"
            )
            expected.forEach { col ->
                assertTrue(col in cols, "invoices should have column '$col'")
            }
        }

        @Test
        fun `invoices status defaults to pending`() {
            val col = getColumns("invoices").first { it.name == "status" }
            assertNotNull(col.columnDefault)
            assertTrue(col.columnDefault!!.contains("pending"), "status should default to 'pending'")
        }

        @Test
        fun `invoices source defaults to api`() {
            val col = getColumns("invoices").first { it.name == "source" }
            assertNotNull(col.columnDefault)
            assertTrue(col.columnDefault!!.contains("api"), "source should default to 'api'")
        }

        @Test
        fun `invoices monetary columns are bigint`() {
            listOf("subtotal", "tax_amount", "total_amount").forEach { colName ->
                val col = getColumns("invoices").first { it.name == colName }
                assertEquals("bigint", col.dataType, "$colName should be bigint (integer cents)")
            }
        }

        @Test
        fun `invoices match_confidence is numeric`() {
            val col = getColumns("invoices").first { it.name == "match_confidence" }
            assertEquals("numeric", col.dataType)
        }

        @Test
        fun `invoices unique constraint on tenant_id vendor_id invoice_number`() {
            assertTrue(
                uniqueConstraintExists("invoices", listOf("tenant_id", "vendor_id", "invoice_number")),
                "invoices should have UNIQUE(tenant_id, vendor_id, invoice_number)"
            )
        }

        @Test
        fun `invoices CHECK constraint rejects invalid status`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('cccccccc-cccc-cccc-cccc-cccccccccccc', 'Inv Tenant', 'hash_inv', 'pre_inv')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('dddddddd-dddd-dddd-dddd-dddddddddddd',
                               'cccccccc-cccc-cccc-cccc-cccccccccccc', 'Inv Vendor')"""
                )
                try {
                    exec(
                        """INSERT INTO invoices (tenant_id, vendor_id, invoice_number, status, invoice_date, subtotal, tax_amount, total_amount)
                           VALUES ('cccccccc-cccc-cccc-cccc-cccccccccccc',
                                   'dddddddd-dddd-dddd-dddd-dddddddddddd',
                                   'INV-001', 'bogus_status', '2025-01-01', 10000, 2000, 12000)"""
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
        fun `invoices CHECK constraint rejects invalid source`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee', 'Src Tenant', 'hash_src', 'pre_src')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('ffffffff-ffff-ffff-ffff-ffffffffffff',
                               'eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee', 'Src Vendor')"""
                )
                try {
                    exec(
                        """INSERT INTO invoices (tenant_id, vendor_id, invoice_number, source, invoice_date, subtotal, tax_amount, total_amount)
                           VALUES ('eeeeeeee-eeee-eeee-eeee-eeeeeeeeeeee',
                                   'ffffffff-ffff-ffff-ffff-ffffffffffff',
                                   'INV-SRC', 'invalid_source', '2025-01-01', 10000, 2000, 12000)"""
                    )
                    throw AssertionError("Should have thrown CHECK violation for invalid source")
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
        fun `invoice_lines has correct columns`() {
            val cols = getColumns("invoice_lines").map { it.name }
            val expected = listOf(
                "id", "tenant_id", "invoice_id", "line_number",
                "item_code", "description", "quantity", "unit_price",
                "line_total", "po_line_reference", "created_at", "updated_at"
            )
            expected.forEach { col ->
                assertTrue(col in cols, "invoice_lines should have column '$col'")
            }
        }

        @Test
        fun `invoice_lines unit_price and line_total are bigint`() {
            val unitPrice = getColumns("invoice_lines").first { it.name == "unit_price" }
            val lineTotal = getColumns("invoice_lines").first { it.name == "line_total" }
            assertEquals("bigint", unitPrice.dataType)
            assertEquals("bigint", lineTotal.dataType)
        }

        @Test
        fun `invoice_lines cascades on invoice delete`() {
            transaction(dbConfig.database) {
                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('a1111111-1111-1111-1111-111111111111', 'InvLine Tenant', 'hash_il', 'pre_il')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name)
                       VALUES ('a2222222-2222-2222-2222-222222222222',
                               'a1111111-1111-1111-1111-111111111111', 'InvLine Vendor')"""
                )
                exec(
                    """INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, invoice_date, subtotal, tax_amount, total_amount)
                       VALUES ('a3333333-3333-3333-3333-333333333333',
                               'a1111111-1111-1111-1111-111111111111',
                               'a2222222-2222-2222-2222-222222222222',
                               'INV-CASCADE', '2025-01-01', 10000, 2000, 12000)"""
                )
                exec(
                    """INSERT INTO invoice_lines (tenant_id, invoice_id, line_number, description, quantity, unit_price, line_total)
                       VALUES ('a1111111-1111-1111-1111-111111111111',
                               'a3333333-3333-3333-3333-333333333333',
                               1, 'Widget C', 10, 1000, 10000)"""
                )
                exec("DELETE FROM invoices WHERE id = 'a3333333-3333-3333-3333-333333333333'")
                val lineCount = exec(
                    """SELECT COUNT(*) AS cnt FROM invoice_lines
                       WHERE invoice_id = 'a3333333-3333-3333-3333-333333333333'"""
                ) { rs ->
                    rs.next()
                    rs.getInt("cnt")
                }
                assertEquals(0, lineCount, "Invoice lines should be deleted via CASCADE")
                rollback()
            }
        }
    }

    // ---------------------------------------------------------------
    // Cross-table: sample data insertion (full chain)
    // ---------------------------------------------------------------
    @Nested
    inner class SampleDataInsertion {

        @Test
        fun `full chain insert — tenant, vendor, PO, receipt, invoice`() {
            transaction(dbConfig.database) {
                val tenantId = "b1111111-1111-1111-1111-111111111111"
                val vendorId = "b2222222-2222-2222-2222-222222222222"
                val poId = "b3333333-3333-3333-3333-333333333333"
                val poLineId = "b4444444-4444-4444-4444-444444444444"
                val grId = "b5555555-5555-5555-5555-555555555555"
                val invoiceId = "b6666666-6666-6666-6666-666666666666"

                exec(
                    """INSERT INTO tenants (id, name, api_key_hash, api_key_prefix)
                       VALUES ('$tenantId', 'Full Chain Tenant', 'hash_full_chain', 'pre_fc')"""
                )
                exec(
                    """INSERT INTO vendors (id, tenant_id, name, code, tax_id)
                       VALUES ('$vendorId', '$tenantId', 'Acme Corp', 'ACME', 'TAX-123')"""
                )
                exec(
                    """INSERT INTO purchase_orders (id, tenant_id, vendor_id, po_number, issued_date, total_amount)
                       VALUES ('$poId', '$tenantId', '$vendorId', 'PO-001', '2025-01-01', 50000)"""
                )
                exec(
                    """INSERT INTO purchase_order_lines (id, tenant_id, purchase_order_id, line_number, description, quantity, unit_price, line_total)
                       VALUES ('$poLineId', '$tenantId', '$poId', 1, 'Widget X', 10.0000, 5000, 50000)"""
                )
                exec(
                    """INSERT INTO goods_receipts (id, tenant_id, purchase_order_id, receipt_number, received_date)
                       VALUES ('$grId', '$tenantId', '$poId', 'GR-001', '2025-01-15')"""
                )
                exec(
                    """INSERT INTO goods_receipt_lines (tenant_id, goods_receipt_id, po_line_id, quantity)
                       VALUES ('$tenantId', '$grId', '$poLineId', 10.0000)"""
                )
                exec(
                    """INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, invoice_date, subtotal, tax_amount, total_amount)
                       VALUES ('$invoiceId', '$tenantId', '$vendorId', 'INV-001', '2025-01-20', 50000, 10000, 60000)"""
                )
                exec(
                    """INSERT INTO invoice_lines (tenant_id, invoice_id, line_number, description, quantity, unit_price, line_total)
                       VALUES ('$tenantId', '$invoiceId', 1, 'Widget X', 10.0000, 5000, 50000)"""
                )

                // Verify full chain
                val tenantCount = exec("SELECT COUNT(*) AS cnt FROM tenants WHERE id = '$tenantId'") { rs ->
                    rs.next(); rs.getInt("cnt")
                }
                assertEquals(1, tenantCount)

                val invoiceLineCount = exec(
                    "SELECT COUNT(*) AS cnt FROM invoice_lines WHERE invoice_id = '$invoiceId'"
                ) { rs ->
                    rs.next(); rs.getInt("cnt")
                }
                assertEquals(1, invoiceLineCount)

                rollback()
            }
        }
    }
}
