package com.klevar.invoicerecon.approval

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.config.AppConfig
import com.klevar.invoicerecon.discrepancy.CreateDiscrepancyRequest
import com.klevar.invoicerecon.discrepancy.DiscrepancyService
import com.klevar.invoicerecon.discrepancy.DiscrepancySeverity
import com.klevar.invoicerecon.discrepancy.DiscrepancyType
import com.klevar.invoicerecon.discrepancy.createDiscrepancyTable
import com.klevar.invoicerecon.ecosystem.NotificationClient
import com.klevar.invoicerecon.ecosystem.WorkflowClient
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.testAppConfig
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.invoice.createInvoiceTables
import com.klevar.invoicerecon.shared.AuditLogTable

/**
 * Tests for wiring ApprovalService -> WorkflowClient and NotificationClient.
 * Uses MockK for ecosystem clients since they are external HTTP services.
 */
class ApprovalEcosystemWiringTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val invoiceId = UUID.randomUUID()

    private lateinit var mockWorkflowClient: WorkflowClient
    private lateinit var mockNotificationClient: NotificationClient
    private lateinit var discrepancyService: DiscrepancyService
    private lateinit var service: ApprovalService

    @BeforeEach
    fun setup() {
        ensureDatabase()
        mockWorkflowClient = mockk(relaxed = true)
        mockNotificationClient = mockk(relaxed = true)
        discrepancyService = DiscrepancyService()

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
                it[TenantTable.name] = "Wiring Test Tenant"
                it[TenantTable.apiKeyHash] = "hash_wiring_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
        }
    }

    private fun createService(config: AppConfig = testAppConfig()): ApprovalService {
        service = ApprovalService(
            config = config,
            discrepancyService = discrepancyService,
            workflowClient = mockWorkflowClient,
            notificationClient = mockNotificationClient,
        )
        return service
    }

    private fun insertBigInvoice(id: UUID = UUID.randomUUID()): UUID {
        transaction {
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "status, invoice_date, subtotal, tax_amount, total_amount, " +
                    "match_confidence, created_at, updated_at) VALUES " +
                    "('$id', '$tenantId', '$vendorId', 'INV-${id.toString().take(8)}', " +
                    "'matched', '2026-04-01', 50000, 5000, 55000, 0.850, now(), now())"
            )
        }
        return id
    }

    private fun insertSmallInvoice(id: UUID = invoiceId): UUID {
        transaction {
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "status, invoice_date, subtotal, tax_amount, total_amount, " +
                    "match_confidence, created_at, updated_at) VALUES " +
                    "('$id', '$tenantId', '$vendorId', 'INV-SMALL', " +
                    "'matched', '2026-04-01', 8000, 800, 8800, 0.980, now(), now())"
            )
        }
        return id
    }

    @Nested
    inner class WorkflowWiring {

        @Test
        fun `standard approval triggers workflow with approval workflow ID`() = runTest {
            val config = testAppConfig().copy(
                workflowEngineEnabled = true,
                workflowApprovalId = "wf-standard-approval",
            )
            createService(config)

            val invId = insertBigInvoice()
            val disc = discrepancyService.create(
                tenantId,
                CreateDiscrepancyRequest(
                    invoiceId = invId.toString(),
                    type = DiscrepancyType.PRICE_MISMATCH,
                    severity = DiscrepancySeverity.LOW,
                    amountCents = 200L,
                    currency = "EUR",
                    description = "Small diff",
                ),
            )

            coEvery { mockWorkflowClient.triggerWorkflow(any(), any()) } returns "exec-std-001"

            val result = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invId,
                matchConfidence = 0.85,
                discrepancies = listOf(disc),
            )

            assertEquals(ApprovalType.STANDARD, result.approvalType)
            coVerify {
                mockWorkflowClient.triggerWorkflow(
                    eq("wf-standard-approval"),
                    any(),
                )
            }
        }

        @Test
        fun `escalated approval triggers workflow with escalation workflow ID`() = runTest {
            val config = testAppConfig().copy(
                workflowEngineEnabled = true,
                workflowEscalationId = "wf-escalation",
            )
            createService(config)

            val invId = insertBigInvoice()

            coEvery { mockWorkflowClient.triggerWorkflow(any(), any()) } returns "exec-esc-001"

            val result = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )

            assertEquals(ApprovalType.ESCALATED, result.approvalType)
            coVerify {
                mockWorkflowClient.triggerWorkflow(
                    eq("wf-escalation"),
                    any(),
                )
            }
        }

        @Test
        fun `stores workflow execution_id in approval record`() = runTest {
            val config = testAppConfig().copy(
                workflowEngineEnabled = true,
                workflowApprovalId = "wf-standard-approval",
            )
            createService(config)

            val invId = insertBigInvoice()
            val disc = discrepancyService.create(
                tenantId,
                CreateDiscrepancyRequest(
                    invoiceId = invId.toString(),
                    type = DiscrepancyType.PRICE_MISMATCH,
                    severity = DiscrepancySeverity.LOW,
                    amountCents = 200L,
                    currency = "EUR",
                    description = "Small diff",
                ),
            )

            coEvery { mockWorkflowClient.triggerWorkflow(any(), any()) } returns "exec-stored-123"

            val result = service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invId,
                matchConfidence = 0.85,
                discrepancies = listOf(disc),
            )

            assertEquals("exec-stored-123", result.workflowExecutionId)
        }

        @Test
        fun `does not call workflow when engine is disabled`() = runTest {
            val config = testAppConfig().copy(workflowEngineEnabled = false)
            createService(config)

            val invId = insertBigInvoice()

            service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )

            coVerify(exactly = 0) {
                mockWorkflowClient.triggerWorkflow(any(), any())
            }
        }

        @Test
        fun `does not call workflow for auto-approved requests`() = runTest {
            val config = testAppConfig().copy(workflowEngineEnabled = true)
            createService(config)

            insertSmallInvoice()

            service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invoiceId,
                matchConfidence = 0.80,
                discrepancies = emptyList(),
            )

            coVerify(exactly = 0) {
                mockWorkflowClient.triggerWorkflow(any(), any())
            }
        }
    }

    @Nested
    inner class NotificationWiring {

        @Test
        fun `auto-approved sends auto_approved notification`() = runTest {
            val config = testAppConfig().copy(notificationHubEnabled = true)
            createService(config)

            insertSmallInvoice()

            coEvery { mockNotificationClient.sendEvent(any(), any(), any()) } returns true

            service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invoiceId,
                matchConfidence = 0.80,
                discrepancies = emptyList(),
            )

            coVerify {
                mockNotificationClient.sendEvent(
                    eq("invoice.auto_approved"),
                    eq(tenantId),
                    any(),
                )
            }
        }

        @Test
        fun `standard approval sends approval_requested notification`() = runTest {
            val config = testAppConfig().copy(notificationHubEnabled = true)
            createService(config)

            val invId = insertBigInvoice()
            val disc = discrepancyService.create(
                tenantId,
                CreateDiscrepancyRequest(
                    invoiceId = invId.toString(),
                    type = DiscrepancyType.PRICE_MISMATCH,
                    severity = DiscrepancySeverity.LOW,
                    amountCents = 200L,
                    currency = "EUR",
                    description = "Small diff",
                ),
            )

            coEvery { mockNotificationClient.sendEvent(any(), any(), any()) } returns true

            service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invId,
                matchConfidence = 0.85,
                discrepancies = listOf(disc),
            )

            coVerify {
                mockNotificationClient.sendEvent(
                    eq("invoice.approval_requested"),
                    eq(tenantId),
                    any(),
                )
            }
        }

        @Test
        fun `escalated approval sends approval_requested notification`() = runTest {
            val config = testAppConfig().copy(notificationHubEnabled = true)
            createService(config)

            val invId = insertBigInvoice()

            coEvery { mockNotificationClient.sendEvent(any(), any(), any()) } returns true

            service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invId,
                matchConfidence = 0.60,
                discrepancies = emptyList(),
            )

            coVerify {
                mockNotificationClient.sendEvent(
                    eq("invoice.approval_requested"),
                    eq(tenantId),
                    any(),
                )
            }
        }

        @Test
        fun `does not send notification when hub is disabled`() = runTest {
            val config = testAppConfig().copy(notificationHubEnabled = false)
            createService(config)

            insertSmallInvoice()

            service.routeForApproval(
                tenantId = tenantId,
                invoiceId = invoiceId,
                matchConfidence = 0.80,
                discrepancies = emptyList(),
            )

            coVerify(exactly = 0) {
                mockNotificationClient.sendEvent(any(), any(), any())
            }
        }
    }
}
