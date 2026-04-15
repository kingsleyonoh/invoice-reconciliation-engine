package com.klevar.invoicerecon.scheduler

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.approval.ApprovalStatus
import com.klevar.invoicerecon.approval.ApprovalTable
import com.klevar.invoicerecon.approval.ApprovalType
import com.klevar.invoicerecon.approval.createApprovalTable
import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.ecosystem.NotificationClient
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.InvoiceLineTable
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.matching.MatchResultTable
import com.klevar.invoicerecon.matching.MatchRunTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderLineTable
import com.klevar.invoicerecon.purchaseorder.PurchaseOrderTable
import com.klevar.invoicerecon.receipt.GoodsReceiptLineTable
import com.klevar.invoicerecon.receipt.GoodsReceiptTable
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for ApprovalExpiryJob — finds expired pending approval requests,
 * marks them expired, creates new approval with extended deadline,
 * and sends notification.
 */
class ApprovalExpiryJobTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()
    private val testVendorId = UUID.randomUUID()
    private val testInvoiceId = UUID.randomUUID()
    private lateinit var mockNotificationClient: NotificationClient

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
            createApprovalTable()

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
                it[name] = "Expiry Test Tenant"
                it[apiKeyHash] = "hash_expiry_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            VendorTable.insert {
                it[id] = testVendorId
                it[tenantId] = testTenantId
                it[name] = "Expiry Vendor"
            }
            InvoiceTable.insert {
                it[id] = testInvoiceId
                it[tenantId] = testTenantId
                it[vendorId] = testVendorId
                it[invoiceNumber] = "INV-EXPIRY-001"
                it[status] = "pending"
                it[invoiceDate] = kotlinx.datetime.LocalDate(2026, 3, 1)
                it[currency] = "EUR"
                it[subtotal] = 50000L
                it[taxAmount] = 0L
                it[totalAmount] = 50000L
            }
        }
        mockNotificationClient = mockk()
    }

    /**
     * Inserts an approval_request using raw SQL to avoid Exposed 0.56 FK issues.
     */
    private fun insertApproval(
        id: UUID = UUID.randomUUID(),
        tenantId: UUID = testTenantId,
        invoiceId: UUID = testInvoiceId,
        status: String = ApprovalStatus.PENDING,
        approvalType: String = ApprovalType.STANDARD,
        amountCents: Long = 50000L,
        currency: String = "EUR",
        expiresAtSql: String = "now() - interval '1 hour'", // expired by default
    ): UUID {
        transaction {
            exec(
                """
                INSERT INTO approval_requests
                    (id, tenant_id, invoice_id, status, approval_type,
                     amount_cents, currency, requested_at, expires_at,
                     created_at, updated_at)
                VALUES
                    ('$id', '$tenantId', '$invoiceId', '$status', '$approvalType',
                     $amountCents, '$currency', now(), $expiresAtSql,
                     now(), now())
                """.trimIndent()
            )
        }
        return id
    }

    @Nested
    inner class ExpiredDetection {

        @Test
        fun `expires pending approval with past expires_at`() = runTest {
            val approvalId = insertApproval(
                expiresAtSql = "now() - interval '1 hour'",
            )

            coEvery {
                mockNotificationClient.sendEvent(any(), any(), any())
            } returns true

            val job = ApprovalExpiryJob(mockNotificationClient, expiryHours = 168)
            job.execute()

            val rows = transaction {
                ApprovalTable.selectAll()
                    .where { ApprovalTable.tenantId eq testTenantId }
                    .toList()
            }

            // Original should be expired
            val original = rows.find { it[ApprovalTable.id] == approvalId }
            assertNotNull(original)
            assertEquals(ApprovalStatus.EXPIRED, original[ApprovalTable.status])
        }

        @Test
        fun `creates new approval with extended deadline for expired one`() = runTest {
            val approvalId = insertApproval(
                expiresAtSql = "now() - interval '1 hour'",
            )

            coEvery {
                mockNotificationClient.sendEvent(any(), any(), any())
            } returns true

            val job = ApprovalExpiryJob(mockNotificationClient, expiryHours = 168)
            job.execute()

            val rows = transaction {
                ApprovalTable.selectAll()
                    .where { ApprovalTable.tenantId eq testTenantId }
                    .toList()
            }

            // Should have 2 rows: original (expired) + new (pending)
            assertEquals(2, rows.size)

            val newApproval = rows.find { it[ApprovalTable.id] != approvalId }
            assertNotNull(newApproval)
            assertEquals(ApprovalStatus.PENDING, newApproval[ApprovalTable.status])
            assertEquals(testInvoiceId, newApproval[ApprovalTable.invoiceId])
            assertEquals(50000L, newApproval[ApprovalTable.amountCents])
            assertNotNull(newApproval[ApprovalTable.expiresAt])
        }

        @Test
        fun `skips non-pending approvals`() = runTest {
            insertApproval(
                status = ApprovalStatus.APPROVED,
                expiresAtSql = "now() - interval '1 hour'",
            )

            val job = ApprovalExpiryJob(mockNotificationClient, expiryHours = 168)
            job.execute()

            val rows = transaction {
                ApprovalTable.selectAll()
                    .where { ApprovalTable.tenantId eq testTenantId }
                    .toList()
            }

            // No new row should be created
            assertEquals(1, rows.size)
            assertEquals(ApprovalStatus.APPROVED, rows[0][ApprovalTable.status])
        }

        @Test
        fun `skips pending approvals with future expires_at`() = runTest {
            insertApproval(
                expiresAtSql = "now() + interval '24 hours'",
            )

            val job = ApprovalExpiryJob(mockNotificationClient, expiryHours = 168)
            job.execute()

            val rows = transaction {
                ApprovalTable.selectAll()
                    .where { ApprovalTable.tenantId eq testTenantId }
                    .toList()
            }

            // Should still be pending, no new row
            assertEquals(1, rows.size)
            assertEquals(ApprovalStatus.PENDING, rows[0][ApprovalTable.status])
        }

        @Test
        fun `skips pending approvals with null expires_at`() = runTest {
            insertApproval(expiresAtSql = "NULL")

            val job = ApprovalExpiryJob(mockNotificationClient, expiryHours = 168)
            job.execute()

            val rows = transaction {
                ApprovalTable.selectAll()
                    .where { ApprovalTable.tenantId eq testTenantId }
                    .toList()
            }

            assertEquals(1, rows.size)
            assertEquals(ApprovalStatus.PENDING, rows[0][ApprovalTable.status])
        }
    }

    @Nested
    inner class NotificationSending {

        @Test
        fun `sends approval_expired notification for each expired approval`() = runTest {
            insertApproval(expiresAtSql = "now() - interval '1 hour'")

            coEvery {
                mockNotificationClient.sendEvent(any(), any(), any())
            } returns true

            val job = ApprovalExpiryJob(mockNotificationClient, expiryHours = 168)
            job.execute()

            coVerify(exactly = 1) {
                mockNotificationClient.sendEvent(
                    eq("invoice.approval_expired"),
                    eq(testTenantId),
                    any(),
                )
            }
        }

        @Test
        fun `notification payload includes approval and invoice details`() = runTest {
            insertApproval(expiresAtSql = "now() - interval '1 hour'")

            val payloadSlot = slot<JsonObject>()
            coEvery {
                mockNotificationClient.sendEvent(any(), any(), capture(payloadSlot))
            } returns true

            val job = ApprovalExpiryJob(mockNotificationClient, expiryHours = 168)
            job.execute()

            val payload = payloadSlot.captured
            assertTrue(payload.containsKey("invoice_id"))
            assertTrue(payload.containsKey("approval_id"))
            assertTrue(payload.containsKey("approval_type"))
        }

        @Test
        fun `no notification when no expired approvals`() = runTest {
            // No approvals inserted
            val job = ApprovalExpiryJob(mockNotificationClient, expiryHours = 168)
            job.execute()

            coVerify(exactly = 0) {
                mockNotificationClient.sendEvent(any(), any(), any())
            }
        }
    }

    @Nested
    inner class AuditLogging {

        @Test
        fun `creates audit log entry for expired approval`() = runTest {
            insertApproval(expiresAtSql = "now() - interval '1 hour'")

            coEvery {
                mockNotificationClient.sendEvent(any(), any(), any())
            } returns true

            val job = ApprovalExpiryJob(mockNotificationClient, expiryHours = 168)
            job.execute()

            val auditEntries = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.tenantId eq testTenantId }
                    .toList()
            }

            // Should have at least 1 audit entry for the expiry
            assertTrue(auditEntries.isNotEmpty())
            val expiryEntry = auditEntries.find { it[AuditLogTable.action] == "expired" }
            assertNotNull(expiryEntry)
            assertEquals("approval_request", expiryEntry[AuditLogTable.entityType])
        }
    }

    @Nested
    inner class MultiTenantIsolation {

        @Test
        fun `processes expired approvals across multiple tenants`() = runTest {
            val tenant2 = UUID.randomUUID()
            val vendor2 = UUID.randomUUID()
            val invoice2 = UUID.randomUUID()
            transaction {
                TenantTable.insert {
                    it[id] = tenant2
                    it[name] = "Second Expiry Tenant"
                    it[apiKeyHash] = "hash_t2_exp_${UUID.randomUUID()}"
                    it[apiKeyPrefix] = "ire_live"
                }
                VendorTable.insert {
                    it[id] = vendor2
                    it[tenantId] = tenant2
                    it[name] = "Second Vendor"
                }
                InvoiceTable.insert {
                    it[id] = invoice2
                    it[tenantId] = tenant2
                    it[vendorId] = vendor2
                    it[invoiceNumber] = "INV-T2-001"
                    it[status] = "pending"
                    it[invoiceDate] = kotlinx.datetime.LocalDate(2026, 3, 1)
                    it[currency] = "USD"
                    it[subtotal] = 30000L
                    it[taxAmount] = 0L
                    it[totalAmount] = 30000L
                }
            }

            insertApproval(expiresAtSql = "now() - interval '1 hour'")
            insertApproval(
                tenantId = tenant2,
                invoiceId = invoice2,
                amountCents = 30000L,
                currency = "USD",
                expiresAtSql = "now() - interval '2 hours'",
            )

            coEvery {
                mockNotificationClient.sendEvent(any(), any(), any())
            } returns true

            val job = ApprovalExpiryJob(mockNotificationClient, expiryHours = 168)
            job.execute()

            // Both tenants should have new approvals created
            val t1Rows = transaction {
                ApprovalTable.selectAll()
                    .where { ApprovalTable.tenantId eq testTenantId }
                    .toList()
            }
            val t2Rows = transaction {
                ApprovalTable.selectAll()
                    .where { ApprovalTable.tenantId eq tenant2 }
                    .toList()
            }

            assertEquals(2, t1Rows.size) // original expired + new pending
            assertEquals(2, t2Rows.size) // original expired + new pending
        }
    }

    @Nested
    inner class ErrorHandling {

        @Test
        fun `handles notification failure gracefully`() = runTest {
            insertApproval(expiresAtSql = "now() - interval '1 hour'")

            coEvery {
                mockNotificationClient.sendEvent(any(), any(), any())
            } throws RuntimeException("Notification Hub down")

            val job = ApprovalExpiryJob(mockNotificationClient, expiryHours = 168)
            // Should not throw
            job.execute()

            // Approval should still be expired even if notification fails
            val rows = transaction {
                ApprovalTable.selectAll()
                    .where { ApprovalTable.tenantId eq testTenantId }
                    .toList()
            }
            val original = rows.find { it[ApprovalTable.status] == ApprovalStatus.EXPIRED }
            assertNotNull(original)
        }

        @Test
        fun `handles null notification client gracefully`() = runTest {
            insertApproval(expiresAtSql = "now() - interval '1 hour'")

            val job = ApprovalExpiryJob(null, expiryHours = 168)
            // Should not throw
            job.execute()

            val rows = transaction {
                ApprovalTable.selectAll()
                    .where { ApprovalTable.tenantId eq testTenantId }
                    .toList()
            }
            assertEquals(2, rows.size) // original expired + new pending
        }
    }
}
