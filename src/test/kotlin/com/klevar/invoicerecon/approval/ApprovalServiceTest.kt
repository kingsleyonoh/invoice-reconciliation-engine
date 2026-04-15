package com.klevar.invoicerecon.approval

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

import kotlinx.coroutines.test.runTest

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.config.AppConfig
import com.klevar.invoicerecon.discrepancy.DiscrepancyService
import com.klevar.invoicerecon.discrepancy.DiscrepancySeverity
import com.klevar.invoicerecon.discrepancy.DiscrepancyStatus
import com.klevar.invoicerecon.discrepancy.DiscrepancyType
import com.klevar.invoicerecon.discrepancy.CreateDiscrepancyRequest
import com.klevar.invoicerecon.discrepancy.createDiscrepancyTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.testAppConfig
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.invoice.createInvoiceTables
import com.klevar.invoicerecon.shared.AuditLogTable

/**
 * Tests for ApprovalService -- routing logic, approve/reject actions,
 * auto-approve conditions, and tenant isolation.
 */
class ApprovalServiceTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val tenantId2 = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val invoiceId = UUID.randomUUID()
    private val invoiceId2 = UUID.randomUUID()
    private val config = testAppConfig()
    private lateinit var service: ApprovalService
    private lateinit var discrepancyService: DiscrepancyService

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable, AuditLogTable)
            createInvoiceTables()
            createDiscrepancyTable()
            createApprovalTable()
            exec("DELETE FROM approval_requests")
            exec("DELETE FROM discrepancies")
            exec("DELETE FROM audit_log")
            exec("DELETE FROM invoice_lines")
            exec("DELETE FROM invoices")
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "Test Tenant"
                it[TenantTable.apiKeyHash] = "hash_appr_svc_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            TenantTable.insert {
                it[TenantTable.id] = tenantId2
                it[TenantTable.name] = "Other Tenant"
                it[TenantTable.apiKeyHash] = "hash_appr_other_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            // Invoice with matched status and low amount (below auto-approve threshold)
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "status, invoice_date, subtotal, tax_amount, total_amount, " +
                    "match_confidence, created_at, updated_at) VALUES " +
                    "('$invoiceId', '$tenantId', '$vendorId', 'INV-001', " +
                    "'matched', '2026-04-01', 8000, 800, 8800, 0.980, now(), now())"
            )
            // Invoice for tenant2
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "status, invoice_date, subtotal, tax_amount, total_amount, " +
                    "match_confidence, created_at, updated_at) VALUES " +
                    "('$invoiceId2', '$tenantId2', '${UUID.randomUUID()}', 'INV-002', " +
                    "'matched', '2026-04-01', 20000, 2000, 22000, 0.800, now(), now())"
            )
        }
        discrepancyService = DiscrepancyService()
        service = ApprovalService(config, discrepancyService)
    }

    private fun makeDiscrepancy(
        invoiceId: UUID = this.invoiceId,
        severity: String = DiscrepancySeverity.LOW,
        amountCents: Long = 500L,
    ): CreateDiscrepancyRequest = CreateDiscrepancyRequest(
        invoiceId = invoiceId.toString(),
        type = DiscrepancyType.PRICE_MISMATCH,
        severity = severity,
        amountCents = amountCents,
        currency = "EUR",
        description = "Test discrepancy",
    )

    private fun ApprovalRequest.uuid(): UUID = UUID.fromString(id)

    @Nested
    inner class RouteForApproval {

        @Test
        fun `auto-approves when amount below threshold and no high discrepancies`() = runTest {
            // Invoice total 8800 < default autoApproveBelowCents 10000
            // No high/critical discrepancies
            val result = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invoiceId,
                matchConfidence = 0.80,
                discrepancies = emptyList(),
            )

            assertEquals(ApprovalType.AUTO_APPROVED, result.approvalType)
            assertEquals(ApprovalStatus.APPROVED, result.status)
        }

        @Test
        fun `auto-approves when confidence at auto-approve threshold and no discrepancies`() = runTest {
            // Create a higher amount invoice so amount path doesn't trigger
            val bigInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$bigInvoiceId', '$tenantId', '$vendorId', 'INV-BIG', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.950, now(), now())"
                )
            }

            val result = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = bigInvoiceId,
                matchConfidence = 0.95,
                discrepancies = emptyList(),
            )

            assertEquals(ApprovalType.AUTO_APPROVED, result.approvalType)
            assertEquals(ApprovalStatus.APPROVED, result.status)
        }

        @Test
        fun `does not auto-approve below threshold amount when high severity discrepancy exists`() = runTest {
            val disc = discrepancyService.create(
                tenantId, makeDiscrepancy(severity = DiscrepancySeverity.HIGH),
            )

            val result = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invoiceId,
                matchConfidence = 0.80,
                discrepancies = listOf(disc),
            )

            // Has high discrepancy, so goes to escalated (confidence 0.80 >= review 0.70)
            assertEquals(ApprovalStatus.PENDING, result.status)
        }

        @Test
        fun `does not auto-approve high confidence when discrepancies exist`() = runTest {
            val disc = discrepancyService.create(
                tenantId, makeDiscrepancy(severity = DiscrepancySeverity.LOW),
            )

            // High confidence but has discrepancy -- not auto-approve path b
            val bigInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$bigInvoiceId', '$tenantId', '$vendorId', 'INV-NONAUTO', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.960, now(), now())"
                )
            }

            val discForBig = discrepancyService.create(
                tenantId,
                CreateDiscrepancyRequest(
                    invoiceId = bigInvoiceId.toString(),
                    type = DiscrepancyType.PRICE_MISMATCH,
                    severity = DiscrepancySeverity.LOW,
                    amountCents = 100L,
                    currency = "EUR",
                    description = "Minor diff",
                ),
            )

            val result = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = bigInvoiceId,
                matchConfidence = 0.96,
                discrepancies = listOf(discForBig),
            )

            // High confidence but has discrepancies -> not auto-approve (path b requires NO discrepancies)
            // confidence >= review and all discs low -> standard
            assertEquals(ApprovalType.STANDARD, result.approvalType)
            assertEquals(ApprovalStatus.PENDING, result.status)
        }

        @Test
        fun `routes to standard when confidence above review and all discrepancies low`() = runTest {
            val disc = discrepancyService.create(
                tenantId, makeDiscrepancy(severity = DiscrepancySeverity.LOW),
            )

            val bigInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$bigInvoiceId', '$tenantId', '$vendorId', 'INV-STD', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.850, now(), now())"
                )
            }
            val discForBig = discrepancyService.create(
                tenantId,
                CreateDiscrepancyRequest(
                    invoiceId = bigInvoiceId.toString(),
                    type = DiscrepancyType.PRICE_MISMATCH,
                    severity = DiscrepancySeverity.LOW,
                    amountCents = 200L,
                    currency = "EUR",
                    description = "Small diff",
                ),
            )

            val result = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = bigInvoiceId,
                matchConfidence = 0.85,
                discrepancies = listOf(discForBig),
            )

            assertEquals(ApprovalType.STANDARD, result.approvalType)
            assertEquals(ApprovalStatus.PENDING, result.status)
            assertNotNull(result.expiresAt)
        }

        @Test
        fun `routes to escalated when confidence below review threshold`() = runTest {
            val bigInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$bigInvoiceId', '$tenantId', '$vendorId', 'INV-ESC', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.600, now(), now())"
                )
            }

            val result = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = bigInvoiceId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )

            assertEquals(ApprovalType.ESCALATED, result.approvalType)
            assertEquals(ApprovalStatus.PENDING, result.status)
            assertNotNull(result.expiresAt)
        }

        @Test
        fun `routes to escalated when any high severity discrepancy`() = runTest {
            val bigInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$bigInvoiceId', '$tenantId', '$vendorId', 'INV-ESC2', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.900, now(), now())"
                )
            }
            val disc = discrepancyService.create(
                tenantId,
                CreateDiscrepancyRequest(
                    invoiceId = bigInvoiceId.toString(),
                    type = DiscrepancyType.OVERCHARGE,
                    severity = DiscrepancySeverity.HIGH,
                    amountCents = 5000L,
                    currency = "EUR",
                    description = "Overcharged",
                ),
            )

            val result = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = bigInvoiceId,
                matchConfidence = 0.90,
                discrepancies = listOf(disc),
            )

            assertEquals(ApprovalType.ESCALATED, result.approvalType)
            assertEquals(ApprovalStatus.PENDING, result.status)
        }

        @Test
        fun `routes to escalated when any critical severity discrepancy`() = runTest {
            val bigInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$bigInvoiceId', '$tenantId', '$vendorId', 'INV-CRIT', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.900, now(), now())"
                )
            }
            val disc = discrepancyService.create(
                tenantId,
                CreateDiscrepancyRequest(
                    invoiceId = bigInvoiceId.toString(),
                    type = DiscrepancyType.OVERCHARGE,
                    severity = DiscrepancySeverity.CRITICAL,
                    amountCents = 50000L,
                    currency = "EUR",
                    description = "Major overcharge",
                ),
            )

            val result = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = bigInvoiceId,
                matchConfidence = 0.90,
                discrepancies = listOf(disc),
            )

            assertEquals(ApprovalType.ESCALATED, result.approvalType)
        }

        @Test
        fun `auto-approve updates invoice status to approved`() = runTest {
            service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invoiceId,
                matchConfidence = 0.80,
                discrepancies = emptyList(),
            )

            val invoiceStatus = transaction {
                InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq invoiceId }
                    .single()[InvoiceTable.status]
            }
            assertEquals("approved", invoiceStatus)
        }

        @Test
        fun `auto-approve writes audit log`() = runTest {
            service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invoiceId,
                matchConfidence = 0.80,
                discrepancies = emptyList(),
            )

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityType eq "approval_request" }
                    .count()
            }
            assertTrue(auditCount >= 1, "Should have audit log entry for approval")
        }

        @Test
        fun `standard routing sets expires_at`() = runTest {
            val bigInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$bigInvoiceId', '$tenantId', '$vendorId', 'INV-EXP', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.850, now(), now())"
                )
            }
            val disc = discrepancyService.create(
                tenantId,
                CreateDiscrepancyRequest(
                    invoiceId = bigInvoiceId.toString(),
                    type = DiscrepancyType.PRICE_MISMATCH,
                    severity = DiscrepancySeverity.LOW,
                    amountCents = 100L,
                    currency = "EUR",
                    description = "Minor",
                ),
            )

            val result = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = bigInvoiceId,
                matchConfidence = 0.85,
                discrepancies = listOf(disc),
            )

            assertNotNull(result.expiresAt, "Standard approval must have expiry")
        }
    }

    @Nested
    inner class GetById {

        @Test
        fun `returns approval when found`() = runTest {
            val created = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invoiceId,
                matchConfidence = 0.80,
                discrepancies = emptyList(),
            )

            val found = service.getById(tenantId, created.uuid())

            assertNotNull(found)
            assertEquals(created.id, found.id)
        }

        @Test
        fun `returns null when not found`() = runTest {
            val found = service.getById(tenantId, UUID.randomUUID())
            assertNull(found)
        }

        @Test
        fun `returns null for approval belonging to different tenant`() = runTest {
            val created = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invoiceId,
                matchConfidence = 0.80,
                discrepancies = emptyList(),
            )

            val found = service.getById(tenantId2, created.uuid())
            assertNull(found, "Tenant isolation: approval not visible to other tenant")
        }
    }

    @Nested
    inner class ListApprovals {

        @Test
        fun `lists approvals for tenant`() = runTest {
            service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invoiceId,
                matchConfidence = 0.80,
                discrepancies = emptyList(),
            )

            val result = service.list(tenantId)
            assertEquals(1, result.items.size)
        }

        @Test
        fun `filters by status`() = runTest {
            // Auto-approved
            service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invoiceId,
                matchConfidence = 0.80,
                discrepancies = emptyList(),
            )

            // Pending (escalated)
            val pendingInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$pendingInvoiceId', '$tenantId', '$vendorId', 'INV-PEND', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.600, now(), now())"
                )
            }
            service.routeForApproval(
                tenantId = tenantId,
                invoiceId = pendingInvoiceId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )

            val pendingOnly = service.list(tenantId, status = ApprovalStatus.PENDING)
            assertEquals(1, pendingOnly.items.size)
            assertEquals(ApprovalStatus.PENDING, pendingOnly.items.first().status)

            val approvedOnly = service.list(tenantId, status = ApprovalStatus.APPROVED)
            assertEquals(1, approvedOnly.items.size)
            assertEquals(ApprovalStatus.APPROVED, approvedOnly.items.first().status)
        }

        @Test
        fun `respects page size`() = runTest {
            repeat(5) { i ->
                val invId = UUID.randomUUID()
                transaction {
                    exec(
                        "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                            "status, invoice_date, subtotal, tax_amount, total_amount, " +
                            "match_confidence, created_at, updated_at) VALUES " +
                            "('$invId', '$tenantId', '$vendorId', 'INV-PG-$i', " +
                            "'matched', '2026-04-01', 5000, 500, 5500, 0.980, now(), now())"
                    )
                }
                service.routeForApproval(
                    tenantId = tenantId,
                    invoiceId = invId,
                    matchConfidence = 0.98,
                    discrepancies = emptyList(),
                )
            }

            val result = service.list(tenantId, pageSize = 3)
            assertEquals(3, result.items.size)
            assertTrue(result.hasMore)
            assertNotNull(result.nextCursor)
        }

        @Test
        fun `tenant isolation in list`() = runTest {
            service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invoiceId,
                matchConfidence = 0.80,
                discrepancies = emptyList(),
            )

            val otherResult = service.list(tenantId2)
            assertEquals(0, otherResult.items.size)
        }
    }

    @Nested
    inner class Approve {

        @Test
        fun `approve updates status and decided fields`() = runTest {
            // Create a pending approval
            val pendingInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$pendingInvoiceId', '$tenantId', '$vendorId', 'INV-APR', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.600, now(), now())"
                )
            }
            val approval = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = pendingInvoiceId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )

            val approved = service.approve(
                tenantId = tenantId,
                approvalId = approval.uuid(),
                reason = "Looks good",
                decidedBy = "admin",
            )

            assertNotNull(approved)
            assertEquals(ApprovalStatus.APPROVED, approved.status)
            assertEquals("Looks good", approved.reason)
            assertEquals("admin", approved.decidedBy)
            assertNotNull(approved.decidedAt)
        }

        @Test
        fun `approve updates invoice status to approved`() = runTest {
            val pendingInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$pendingInvoiceId', '$tenantId', '$vendorId', 'INV-APR2', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.600, now(), now())"
                )
            }
            val approval = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = pendingInvoiceId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )

            service.approve(tenantId, approval.uuid(), "OK", "admin")

            val invoiceStatus = transaction {
                InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq pendingInvoiceId }
                    .single()[InvoiceTable.status]
            }
            assertEquals("approved", invoiceStatus)
        }

        @Test
        fun `approve auto-waives open discrepancies`() = runTest {
            val pendingInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$pendingInvoiceId', '$tenantId', '$vendorId', 'INV-WAIVE', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.750, now(), now())"
                )
            }
            // Create discrepancies
            discrepancyService.create(
                tenantId,
                CreateDiscrepancyRequest(
                    invoiceId = pendingInvoiceId.toString(),
                    type = DiscrepancyType.PRICE_MISMATCH,
                    severity = DiscrepancySeverity.LOW,
                    amountCents = 200L,
                    currency = "EUR",
                    description = "Small diff",
                ),
            )
            discrepancyService.create(
                tenantId,
                CreateDiscrepancyRequest(
                    invoiceId = pendingInvoiceId.toString(),
                    type = DiscrepancyType.QUANTITY_MISMATCH,
                    severity = DiscrepancySeverity.LOW,
                    amountCents = 100L,
                    currency = "EUR",
                    description = "Qty diff",
                ),
            )

            val approval = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = pendingInvoiceId,
                matchConfidence = 0.75,
                discrepancies = emptyList(),
            )
            service.approve(tenantId, approval.uuid(), "Approve all", "admin")

            val discs = discrepancyService.list(tenantId, invoiceId = pendingInvoiceId)
            assertTrue(
                discs.items.all { it.status == DiscrepancyStatus.WAIVED },
                "All discrepancies should be waived after approval",
            )
        }

        @Test
        fun `approve writes audit log`() = runTest {
            val pendingInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$pendingInvoiceId', '$tenantId', '$vendorId', 'INV-AUDITAPR', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.600, now(), now())"
                )
            }
            val approval = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = pendingInvoiceId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )
            service.approve(tenantId, approval.uuid(), "OK", "admin")

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq approval.uuid() }
                    .count()
            }
            assertTrue(auditCount >= 2, "Should have audit entries for creation + approval")
        }

        @Test
        fun `approve returns null for non-existent approval`() = runTest {
            val result = service.approve(tenantId, UUID.randomUUID(), "OK", "admin")
            assertNull(result)
        }

        @Test
        fun `approve respects tenant isolation`() = runTest {
            val pendingInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$pendingInvoiceId', '$tenantId', '$vendorId', 'INV-ISO', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.600, now(), now())"
                )
            }
            val approval = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = pendingInvoiceId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )

            val result = service.approve(tenantId2, approval.uuid(), "OK", "admin")
            assertNull(result, "Tenant isolation: cannot approve another tenant's request")
        }

        @Test
        fun `approve rejects already approved request`() = runTest {
            // Auto-approved request
            val approval = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invoiceId,
                matchConfidence = 0.80,
                discrepancies = emptyList(),
            )

            val exception = assertThrows<IllegalStateException> {
                service.approve(tenantId, approval.uuid(), "Again", "admin")
            }
            assertTrue(exception.message!!.contains("not pending"))
        }
    }

    @Nested
    inner class Reject {

        @Test
        fun `reject updates status and decided fields`() = runTest {
            val pendingInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$pendingInvoiceId', '$tenantId', '$vendorId', 'INV-REJ', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.600, now(), now())"
                )
            }
            val approval = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = pendingInvoiceId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )

            val rejected = service.reject(
                tenantId = tenantId,
                approvalId = approval.uuid(),
                reason = "Incorrect invoice",
                decidedBy = "finance-mgr",
            )

            assertNotNull(rejected)
            assertEquals(ApprovalStatus.REJECTED, rejected.status)
            assertEquals("Incorrect invoice", rejected.reason)
            assertEquals("finance-mgr", rejected.decidedBy)
            assertNotNull(rejected.decidedAt)
        }

        @Test
        fun `reject updates invoice status to rejected`() = runTest {
            val pendingInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$pendingInvoiceId', '$tenantId', '$vendorId', 'INV-REJ2', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.600, now(), now())"
                )
            }
            val approval = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = pendingInvoiceId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )

            service.reject(tenantId, approval.uuid(), "Bad", "admin")

            val invoiceStatus = transaction {
                InvoiceTable.selectAll()
                    .where { InvoiceTable.id eq pendingInvoiceId }
                    .single()[InvoiceTable.status]
            }
            assertEquals("rejected", invoiceStatus)
        }

        @Test
        fun `reject writes audit log`() = runTest {
            val pendingInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$pendingInvoiceId', '$tenantId', '$vendorId', 'INV-AUDITREJ', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.600, now(), now())"
                )
            }
            val approval = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = pendingInvoiceId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )
            service.reject(tenantId, approval.uuid(), "No", "admin")

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq approval.uuid() }
                    .count()
            }
            assertTrue(auditCount >= 2, "Should have audit entries for creation + rejection")
        }

        @Test
        fun `reject returns null for non-existent approval`() = runTest {
            val result = service.reject(tenantId, UUID.randomUUID(), "No", "admin")
            assertNull(result)
        }

        @Test
        fun `reject respects tenant isolation`() = runTest {
            val pendingInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$pendingInvoiceId', '$tenantId', '$vendorId', 'INV-REJISO', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.600, now(), now())"
                )
            }
            val approval = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = pendingInvoiceId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )

            val result = service.reject(tenantId2, approval.uuid(), "No", "admin")
            assertNull(result, "Tenant isolation: cannot reject another tenant's request")
        }

        @Test
        fun `reject rejects already rejected request`() = runTest {
            val pendingInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "status, invoice_date, subtotal, tax_amount, total_amount, " +
                        "match_confidence, created_at, updated_at) VALUES " +
                        "('$pendingInvoiceId', '$tenantId', '$vendorId', 'INV-DBLREJ', " +
                        "'matched', '2026-04-01', 50000, 5000, 55000, 0.600, now(), now())"
                )
            }
            val approval = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = pendingInvoiceId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )
            service.reject(tenantId, approval.uuid(), "No", "admin")

            val exception = assertThrows<IllegalStateException> {
                service.reject(tenantId, approval.uuid(), "Again", "admin")
            }
            assertTrue(exception.message!!.contains("not pending"))
        }
    }
}
