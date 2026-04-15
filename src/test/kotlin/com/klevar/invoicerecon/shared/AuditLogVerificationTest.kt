package com.klevar.invoicerecon.shared

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

import kotlinx.coroutines.test.runTest

import com.klevar.invoicerecon.approval.ApprovalService
import com.klevar.invoicerecon.approval.createApprovalTable
import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.discrepancy.CreateDiscrepancyRequest
import com.klevar.invoicerecon.discrepancy.DiscrepancyService
import com.klevar.invoicerecon.discrepancy.DiscrepancySeverity
import com.klevar.invoicerecon.discrepancy.DiscrepancyType
import com.klevar.invoicerecon.discrepancy.createDiscrepancyTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.testAppConfig
import com.klevar.invoicerecon.invoice.createInvoiceTables
import com.klevar.invoicerecon.matching.MatchResultTable
import com.klevar.invoicerecon.matching.MatchRunTable
import com.klevar.invoicerecon.matching.MatchingEngine

/**
 * Audit log verification test -- confirms all status-changing services
 * create append-only audit entries with required fields.
 *
 * Uses raw SQL inserts for test data to avoid Exposed FK auto-detection issues.
 */
class AuditLogVerificationTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val config = testAppConfig()
    private lateinit var discrepancyService: DiscrepancyService
    private lateinit var approvalService: ApprovalService
    private lateinit var matchingEngine: MatchingEngine

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            exec("DROP TABLE IF EXISTS audit_log CASCADE")
            exec("DROP TABLE IF EXISTS approval_requests CASCADE")
            exec("DROP TABLE IF EXISTS discrepancies CASCADE")
            exec("DROP TABLE IF EXISTS match_results CASCADE")
            exec("DROP TABLE IF EXISTS match_runs CASCADE")
            exec("DROP TABLE IF EXISTS goods_receipt_lines CASCADE")
            exec("DROP TABLE IF EXISTS goods_receipts CASCADE")
            exec("DROP TABLE IF EXISTS invoice_lines CASCADE")
            exec("DROP TABLE IF EXISTS invoices CASCADE")
            exec("DROP TABLE IF EXISTS purchase_order_lines CASCADE")
            exec("DROP TABLE IF EXISTS purchase_orders CASCADE")
            exec("DROP TABLE IF EXISTS vendors CASCADE")
            exec("DROP TABLE IF EXISTS tenants CASCADE")

            SchemaUtils.create(TenantTable, AuditLogTable, MatchRunTable, MatchResultTable)
            createVendorsRaw()
            createPurchaseOrdersRaw()
            createReceiptsRaw()
            createInvoiceTables()
            createDiscrepancyTable()
            createApprovalTable()

            exec(
                "INSERT INTO tenants (id, name, api_key_hash, api_key_prefix, " +
                    "created_at, updated_at) VALUES ('$tenantId', 'Audit Tenant', " +
                    "'hash_${UUID.randomUUID()}', 'ire_live', now(), now())"
            )
            exec(
                "INSERT INTO vendors (id, tenant_id, name) " +
                    "VALUES ('$vendorId', '$tenantId', 'Audit Vendor')"
            )
        }
        discrepancyService = DiscrepancyService()
        approvalService = ApprovalService(config, discrepancyService)
        matchingEngine = MatchingEngine()
    }

    private fun insertTestData(): TestIds {
        val poId = UUID.randomUUID()
        val poLineId = UUID.randomUUID()
        val receiptId = UUID.randomUUID()
        val receiptLineId = UUID.randomUUID()
        val invoiceId = UUID.randomUUID()
        transaction {
            exec(
                "INSERT INTO purchase_orders (id, tenant_id, vendor_id, po_number, " +
                    "total_amount, issued_date) VALUES ('$poId', '$tenantId', '$vendorId', " +
                    "'PO-AUDIT-001', 100000, '2026-01-15')"
            )
            exec(
                "INSERT INTO purchase_order_lines (id, tenant_id, purchase_order_id, " +
                    "line_number, item_code, description, quantity, unit_price, line_total) " +
                    "VALUES ('$poLineId', '$tenantId', '$poId', 1, 'ITEM-A', " +
                    "'Widget A', 10.0000, 10000, 100000)"
            )
            exec(
                "INSERT INTO goods_receipts (id, tenant_id, purchase_order_id, " +
                    "receipt_number, received_date) VALUES ('$receiptId', '$tenantId', " +
                    "'$poId', 'REC-AUDIT-001', '2026-01-20')"
            )
            exec(
                "INSERT INTO goods_receipt_lines (id, tenant_id, goods_receipt_id, " +
                    "po_line_id, quantity) VALUES ('$receiptLineId', '$tenantId', " +
                    "'$receiptId', '$poLineId', 10.0000)"
            )
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "status, invoice_date, subtotal, tax_amount, total_amount, " +
                    "po_reference) VALUES ('$invoiceId', '$tenantId', '$vendorId', " +
                    "'INV-AUDIT-001', 'pending', '2026-02-01', 100000, 0, 100000, " +
                    "'PO-AUDIT-001')"
            )
            exec(
                "INSERT INTO invoice_lines (tenant_id, invoice_id, line_number, " +
                    "item_code, description, quantity, unit_price, line_total) VALUES " +
                    "('$tenantId', '$invoiceId', 1, 'ITEM-A', 'Widget A', " +
                    "10.0000, 10000, 100000)"
            )
        }
        return TestIds(poId, poLineId, invoiceId)
    }

    private data class TestIds(val poId: UUID, val poLineId: UUID, val invoiceId: UUID)

    @Test
    fun `matching engine creates match_completed audit entry`() = runTest {
        val ids = insertTestData()
        matchingEngine.runMatching(tenantId, listOf(ids.invoiceId), "manual")

        val entries = queryAudit("match_completed", "invoice")
        assertTrue(entries.isNotEmpty(), "Should have match_completed audit entry")
        val e = entries.first()
        assertEquals(tenantId, e.tenantId)
        assertEquals(ids.invoiceId, e.entityId)
        assertEquals("system", e.actor)
        assertNotNull(e.newValues)
        assertTrue(e.newValues!!.contains("confidence"))
    }

    @Test
    fun `discrepancy creation produces audit entry`() = runTest {
        val ids = insertTestData()
        val disc = discrepancyService.create(tenantId, makeDiscrepancy(ids.invoiceId))

        val entries = queryAudit("created", "discrepancy")
        assertTrue(entries.isNotEmpty(), "Should have discrepancy created audit entry")
        assertEquals(UUID.fromString(disc.id), entries.first().entityId)
        assertNotNull(entries.first().newValues)
    }

    @Test
    fun `discrepancy escalation produces audit entry`() = runTest {
        val ids = insertTestData()
        val disc = discrepancyService.create(
            tenantId, makeDiscrepancy(ids.invoiceId, DiscrepancySeverity.HIGH, 50000L),
        )
        assertTrue(discrepancyService.escalateIfNeeded(tenantId, UUID.fromString(disc.id)))

        val entries = queryAudit("escalated", "discrepancy")
        assertTrue(entries.isNotEmpty(), "Should have escalated audit entry")
        assertTrue(entries.first().newValues!!.contains("escalated"))
    }

    @Test
    fun `discrepancy waive produces audit entry with actor`() = runTest {
        val ids = insertTestData()
        val disc = discrepancyService.create(
            tenantId, makeDiscrepancy(ids.invoiceId, DiscrepancySeverity.LOW, 200L),
        )
        discrepancyService.waive(tenantId, UUID.fromString(disc.id), "OK", "finance-mgr")

        val entries = queryAudit("status_changed", "discrepancy")
            .filter { it.newValues?.contains("waived") == true }
        assertTrue(entries.isNotEmpty(), "Should have waive audit entry")
        assertEquals("finance-mgr", entries.first().actor)
    }

    @Test
    fun `approval creation produces audit entry`() = runTest {
        val ids = insertTestData()
        setInvoiceForApproval(ids.invoiceId, 50000)
        approvalService.routeForApproval(tenantId, ids.invoiceId, 0.60, emptyList())

        val entries = queryAudit("created", "approval_request")
        assertTrue(entries.isNotEmpty(), "Should have approval created audit entry")
        assertNotNull(entries.first().newValues)
    }

    @Test
    fun `auto-approve produces audit entry with auto_approved action`() = runTest {
        val ids = insertTestData()
        setInvoiceForApproval(ids.invoiceId, 5000)
        approvalService.routeForApproval(tenantId, ids.invoiceId, 0.80, emptyList())

        val entries = queryAudit("auto_approved", "approval_request")
        assertTrue(entries.isNotEmpty(), "Should have auto_approved audit entry")
    }

    @Test
    fun `manual approval produces audit entry with actor and old+new values`() = runTest {
        val ids = insertTestData()
        setInvoiceForApproval(ids.invoiceId, 50000)
        val approval = approvalService.routeForApproval(tenantId, ids.invoiceId, 0.60, emptyList())
        approvalService.approve(tenantId, UUID.fromString(approval.id), "Verified", "admin")

        val entries = queryAudit("approved", "approval_request")
        assertTrue(entries.isNotEmpty(), "Should have approved audit entry")
        val e = entries.first()
        assertEquals("admin", e.actor)
        assertTrue(e.oldValues!!.contains("pending"))
        assertTrue(e.newValues!!.contains("approved"))
    }

    @Test
    fun `full lifecycle produces all expected audit entries`() = runTest {
        val ids = insertTestData()
        matchingEngine.runMatching(tenantId, listOf(ids.invoiceId), "manual")

        // Discrepancy 1: high severity, will be escalated
        val disc = discrepancyService.create(
            tenantId, makeDiscrepancy(ids.invoiceId, DiscrepancySeverity.HIGH, 5000L),
        )
        discrepancyService.escalateIfNeeded(tenantId, UUID.fromString(disc.id))

        // Discrepancy 2: low severity, stays open for auto-waive on approval
        discrepancyService.create(
            tenantId, makeDiscrepancy(ids.invoiceId, DiscrepancySeverity.LOW, 200L),
        )

        setInvoiceForApproval(ids.invoiceId, 50000)
        val approval = approvalService.routeForApproval(
            tenantId, ids.invoiceId, 0.60, listOf(disc),
        )
        approvalService.approve(tenantId, UUID.fromString(approval.id), "All verified", "cfo")

        val all = transaction {
            AuditLogTable.selectAll()
                .where { AuditLogTable.tenantId eq tenantId }
                .toList()
                .map { "${it[AuditLogTable.entityType]}:${it[AuditLogTable.action]}" }
        }

        assertTrue(all.any { it == "invoice:match_completed" }, "Missing: $all")
        assertTrue(all.any { it == "discrepancy:created" }, "Missing: $all")
        assertTrue(all.any { it == "discrepancy:escalated" }, "Missing: $all")
        assertTrue(all.any { it == "approval_request:created" }, "Missing: $all")
        assertTrue(all.any { it == "approval_request:approved" }, "Missing: $all")
        assertTrue(all.any { it == "discrepancy:auto_waived" }, "Missing: $all")
    }

    @Test
    fun `all audit entries have required fields populated`() = runTest {
        val ids = insertTestData()
        matchingEngine.runMatching(tenantId, listOf(ids.invoiceId), "manual")
        discrepancyService.create(
            tenantId, makeDiscrepancy(ids.invoiceId, DiscrepancySeverity.LOW, 100L),
        )

        val entries = transaction {
            AuditLogTable.selectAll()
                .where { AuditLogTable.tenantId eq tenantId }.toList()
        }
        assertTrue(entries.size >= 2, "Should have at least 2 audit entries")
        for (e in entries) {
            assertEquals(tenantId, e[AuditLogTable.tenantId])
            assertTrue(e[AuditLogTable.entityType].isNotBlank())
            assertNotNull(e[AuditLogTable.entityId])
            assertTrue(e[AuditLogTable.action].isNotBlank())
            assertNotNull(e[AuditLogTable.createdAt])
        }
    }

    @Test
    fun `audit entries are tenant-isolated`() = runTest {
        val otherId = UUID.randomUUID()
        transaction {
            exec(
                "INSERT INTO tenants (id, name, api_key_hash, api_key_prefix, " +
                    "created_at, updated_at) VALUES ('$otherId', 'Other', " +
                    "'hash_o_${UUID.randomUUID()}', 'ire_live', now(), now())"
            )
        }
        val ids = insertTestData()
        matchingEngine.runMatching(tenantId, listOf(ids.invoiceId), "manual")

        val other = transaction {
            AuditLogTable.selectAll()
                .where { AuditLogTable.tenantId eq otherId }.count()
        }
        assertEquals(0L, other, "Other tenant should have zero audit entries")
        val main = transaction {
            AuditLogTable.selectAll()
                .where { AuditLogTable.tenantId eq tenantId }.count()
        }
        assertTrue(main > 0, "Main tenant should have audit entries")
    }

    // --- Helpers ---

    private fun makeDiscrepancy(
        invoiceId: UUID,
        severity: String = DiscrepancySeverity.HIGH,
        amount: Long = 5000L,
    ) = CreateDiscrepancyRequest(
        invoiceId = invoiceId.toString(),
        type = DiscrepancyType.PRICE_MISMATCH,
        severity = severity,
        amountCents = amount,
        currency = "EUR",
        description = "Test discrepancy",
    )

    private fun setInvoiceForApproval(invoiceId: UUID, totalAmount: Long) {
        transaction {
            exec(
                "UPDATE invoices SET status = 'matched', total_amount = $totalAmount, " +
                    "subtotal = $totalAmount WHERE id = '$invoiceId'"
            )
        }
    }

    private fun queryAudit(action: String, entityType: String): List<AuditEntry> {
        return transaction {
            AuditLogTable.selectAll()
                .where { AuditLogTable.tenantId eq tenantId }
                .toList()
                .filter { it[AuditLogTable.action] == action && it[AuditLogTable.entityType] == entityType }
                .map {
                    AuditEntry(
                        tenantId = it[AuditLogTable.tenantId],
                        entityType = it[AuditLogTable.entityType],
                        entityId = it[AuditLogTable.entityId],
                        action = it[AuditLogTable.action],
                        actor = it[AuditLogTable.actor],
                        oldValues = it[AuditLogTable.oldValues],
                        newValues = it[AuditLogTable.newValues],
                    )
                }
        }
    }

    private data class AuditEntry(
        val tenantId: UUID, val entityType: String, val entityId: UUID,
        val action: String, val actor: String?,
        val oldValues: String?, val newValues: String?,
    )
}

/** Creates vendors table via raw DDL (no FK to avoid Exposed 0.56 issues). */
private fun org.jetbrains.exposed.sql.Transaction.createVendorsRaw() {
    exec(
        """
        CREATE TABLE IF NOT EXISTS vendors (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            tenant_id UUID NOT NULL,
            name VARCHAR(255) NOT NULL,
            code VARCHAR(50),
            tax_id VARCHAR(50),
            default_currency VARCHAR(3) NOT NULL DEFAULT 'EUR',
            payment_terms_days INTEGER NOT NULL DEFAULT 30,
            metadata TEXT DEFAULT '{}',
            is_active BOOLEAN NOT NULL DEFAULT true,
            created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
        )
        """.trimIndent()
    )
}

/** Creates purchase_orders + lines via raw DDL (no FK). */
private fun org.jetbrains.exposed.sql.Transaction.createPurchaseOrdersRaw() {
    exec(
        """
        CREATE TABLE IF NOT EXISTS purchase_orders (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            tenant_id UUID NOT NULL,
            vendor_id UUID NOT NULL,
            po_number VARCHAR(100) NOT NULL,
            status VARCHAR(20) NOT NULL DEFAULT 'open',
            issued_date DATE NOT NULL,
            expected_date DATE,
            currency VARCHAR(3) NOT NULL DEFAULT 'EUR',
            total_amount BIGINT NOT NULL,
            notes TEXT,
            metadata TEXT DEFAULT '{}',
            created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            UNIQUE (tenant_id, po_number)
        )
        """.trimIndent()
    )
    exec(
        """
        CREATE TABLE IF NOT EXISTS purchase_order_lines (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            tenant_id UUID NOT NULL,
            purchase_order_id UUID NOT NULL,
            line_number INTEGER NOT NULL,
            item_code VARCHAR(100),
            description VARCHAR(500) NOT NULL,
            quantity NUMERIC(12,4) NOT NULL,
            unit_price BIGINT NOT NULL,
            line_total BIGINT NOT NULL,
            received_qty NUMERIC(12,4) NOT NULL DEFAULT 0,
            invoiced_qty NUMERIC(12,4) NOT NULL DEFAULT 0,
            created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
        )
        """.trimIndent()
    )
}

/** Creates goods_receipts + lines via raw DDL (no FK). */
private fun org.jetbrains.exposed.sql.Transaction.createReceiptsRaw() {
    exec(
        """
        CREATE TABLE IF NOT EXISTS goods_receipts (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            tenant_id UUID NOT NULL,
            purchase_order_id UUID NOT NULL,
            receipt_number VARCHAR(100) NOT NULL,
            received_date DATE NOT NULL,
            received_by VARCHAR(255),
            notes TEXT,
            metadata TEXT DEFAULT '{}',
            created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            updated_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            UNIQUE (tenant_id, receipt_number)
        )
        """.trimIndent()
    )
    exec(
        """
        CREATE TABLE IF NOT EXISTS goods_receipt_lines (
            id UUID PRIMARY KEY DEFAULT gen_random_uuid(),
            tenant_id UUID NOT NULL,
            goods_receipt_id UUID NOT NULL,
            po_line_id UUID NOT NULL,
            quantity NUMERIC(12,4) NOT NULL,
            notes TEXT,
            created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
            updated_at TIMESTAMPTZ NOT NULL DEFAULT now()
        )
        """.trimIndent()
    )
}
