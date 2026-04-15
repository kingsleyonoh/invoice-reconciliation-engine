package com.klevar.invoicerecon.discrepancy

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
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.createInvoiceTables
import com.klevar.invoicerecon.shared.AuditLogTable

/**
 * Tests for DiscrepancyService -- CRUD operations, status transitions,
 * resolution, waiving, escalation, and tenant isolation.
 */
class DiscrepancyServiceTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val tenantId2 = UUID.randomUUID()
    private val invoiceId = UUID.randomUUID()
    private val invoiceId2 = UUID.randomUUID()
    private lateinit var service: DiscrepancyService

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable, AuditLogTable)
            createInvoiceTables()
            createDiscrepancyTable()
            exec("DELETE FROM discrepancies")
            exec("DELETE FROM audit_log")
            exec("DELETE FROM invoice_lines")
            exec("DELETE FROM invoices")
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "Test Tenant"
                it[TenantTable.apiKeyHash] = "hash_disc_svc_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            TenantTable.insert {
                it[TenantTable.id] = tenantId2
                it[TenantTable.name] = "Other Tenant"
                it[TenantTable.apiKeyHash] = "hash_disc_svc_other_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "invoice_date, subtotal, tax_amount, total_amount, created_at, updated_at) VALUES " +
                    "('$invoiceId', '$tenantId', '${UUID.randomUUID()}', 'INV-001', " +
                    "'2026-04-01', 10000, 1000, 11000, now(), now())"
            )
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "invoice_date, subtotal, tax_amount, total_amount, created_at, updated_at) VALUES " +
                    "('$invoiceId2', '$tenantId2', '${UUID.randomUUID()}', 'INV-002', " +
                    "'2026-04-01', 20000, 2000, 22000, now(), now())"
            )
        }
        service = DiscrepancyService()
    }

    private fun makeRequest(
        invoiceId: UUID = this.invoiceId,
        type: String = DiscrepancyType.PRICE_MISMATCH,
        severity: String = DiscrepancySeverity.MEDIUM,
        amountCents: Long = 5000L,
        currency: String = "EUR",
        description: String = "Price mismatch: invoice=110.00 vs PO=100.00",
        matchResultId: String? = null,
    ): CreateDiscrepancyRequest = CreateDiscrepancyRequest(
        invoiceId = invoiceId.toString(),
        type = type,
        severity = severity,
        amountCents = amountCents,
        currency = currency,
        description = description,
        matchResultId = matchResultId,
    )

    private fun Discrepancy.uuid(): UUID = UUID.fromString(id)

    @Nested
    inner class Create {

        @Test
        fun `creates discrepancy with all fields`() = runTest {
            val request = makeRequest()

            val disc = service.create(tenantId, request)

            assertNotNull(disc.id)
            assertEquals(tenantId.toString(), disc.tenantId)
            assertEquals(invoiceId.toString(), disc.invoiceId)
            assertEquals(DiscrepancyType.PRICE_MISMATCH, disc.type)
            assertEquals(DiscrepancySeverity.MEDIUM, disc.severity)
            assertEquals(DiscrepancyStatus.OPEN, disc.status)
            assertEquals(5000L, disc.amountCents)
            assertEquals("EUR", disc.currency)
            assertNotNull(disc.createdAt)
            assertNotNull(disc.updatedAt)
        }

        @Test
        fun `create defaults status to open`() = runTest {
            val disc = service.create(tenantId, makeRequest())
            assertEquals(DiscrepancyStatus.OPEN, disc.status)
        }

        @Test
        fun `create with match_result_id`() = runTest {
            val matchResultId = UUID.randomUUID().toString()
            val disc = service.create(tenantId, makeRequest(matchResultId = matchResultId))
            assertEquals(matchResultId, disc.matchResultId)
        }

        @Test
        fun `create writes audit log entry`() = runTest {
            val disc = service.create(tenantId, makeRequest())

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq disc.uuid() }
                    .count()
            }
            assertEquals(1, auditCount)
        }

        @Test
        fun `create rejects invalid type`() = runTest {
            assertThrows<IllegalArgumentException> {
                service.create(tenantId, makeRequest(type = "invalid_type"))
            }
        }

        @Test
        fun `create rejects invalid severity`() = runTest {
            assertThrows<IllegalArgumentException> {
                service.create(tenantId, makeRequest(severity = "extreme"))
            }
        }

        @Test
        fun `create rejects blank description`() = runTest {
            assertThrows<IllegalArgumentException> {
                service.create(tenantId, makeRequest(description = ""))
            }
        }

        @Test
        fun `create rejects negative amount`() = runTest {
            assertThrows<IllegalArgumentException> {
                service.create(tenantId, makeRequest(amountCents = -100L))
            }
        }
    }

    @Nested
    inner class GetById {

        @Test
        fun `returns discrepancy when found`() = runTest {
            val created = service.create(tenantId, makeRequest())

            val found = service.getById(tenantId, created.uuid())

            assertNotNull(found)
            assertEquals(created.id, found.id)
            assertEquals(DiscrepancyType.PRICE_MISMATCH, found.type)
        }

        @Test
        fun `returns null when not found`() = runTest {
            val found = service.getById(tenantId, UUID.randomUUID())
            assertNull(found)
        }

        @Test
        fun `returns null for discrepancy belonging to different tenant`() = runTest {
            val created = service.create(tenantId, makeRequest())

            val found = service.getById(tenantId2, created.uuid())
            assertNull(found, "Tenant isolation: discrepancy should not be visible to other tenant")
        }
    }

    @Nested
    inner class ListDiscrepancies {

        @Test
        fun `lists discrepancies for tenant`() = runTest {
            service.create(tenantId, makeRequest())
            service.create(tenantId, makeRequest(type = DiscrepancyType.QUANTITY_MISMATCH))
            service.create(
                tenantId2,
                makeRequest(invoiceId = invoiceId2, type = DiscrepancyType.NO_PO),
            )

            val result = service.list(tenantId)

            assertEquals(2, result.items.size)
        }

        @Test
        fun `filters by status`() = runTest {
            service.create(tenantId, makeRequest())
            val toResolve = service.create(
                tenantId,
                makeRequest(type = DiscrepancyType.QUANTITY_MISMATCH),
            )
            service.resolve(tenantId, toResolve.uuid(), "Fixed", "admin")

            val openOnly = service.list(tenantId, status = DiscrepancyStatus.OPEN)
            assertEquals(1, openOnly.items.size)

            val resolvedOnly = service.list(tenantId, status = DiscrepancyStatus.RESOLVED)
            assertEquals(1, resolvedOnly.items.size)
        }

        @Test
        fun `filters by severity`() = runTest {
            service.create(tenantId, makeRequest(severity = DiscrepancySeverity.LOW))
            service.create(tenantId, makeRequest(severity = DiscrepancySeverity.HIGH))

            val highOnly = service.list(tenantId, severity = DiscrepancySeverity.HIGH)
            assertEquals(1, highOnly.items.size)
            assertEquals(DiscrepancySeverity.HIGH, highOnly.items.first().severity)
        }

        @Test
        fun `filters by type`() = runTest {
            service.create(tenantId, makeRequest(type = DiscrepancyType.PRICE_MISMATCH))
            service.create(tenantId, makeRequest(type = DiscrepancyType.NO_PO))

            val noPo = service.list(tenantId, type = DiscrepancyType.NO_PO)
            assertEquals(1, noPo.items.size)
            assertEquals(DiscrepancyType.NO_PO, noPo.items.first().type)
        }

        @Test
        fun `filters by invoiceId`() = runTest {
            service.create(tenantId, makeRequest())
            // Create a second invoice for tenantId to filter on
            val otherInvoiceId = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                        "invoice_date, subtotal, tax_amount, total_amount, created_at, updated_at) VALUES " +
                        "('$otherInvoiceId', '$tenantId', '${UUID.randomUUID()}', 'INV-003', " +
                        "'2026-04-01', 30000, 3000, 33000, now(), now())"
                )
            }
            service.create(tenantId, makeRequest(invoiceId = otherInvoiceId))

            val result = service.list(tenantId, invoiceId = invoiceId)
            assertEquals(1, result.items.size)
            assertEquals(invoiceId.toString(), result.items.first().invoiceId)
        }

        @Test
        fun `respects page size parameter`() = runTest {
            repeat(5) {
                service.create(tenantId, makeRequest())
            }

            val result = service.list(tenantId, pageSize = 3)

            assertEquals(3, result.items.size)
            assertTrue(result.hasMore)
            assertNotNull(result.nextCursor)
        }

        @Test
        fun `cursor-based pagination returns next page`() = runTest {
            repeat(5) {
                service.create(tenantId, makeRequest())
            }

            val page1 = service.list(tenantId, pageSize = 3)
            assertEquals(3, page1.items.size)
            assertTrue(page1.hasMore)

            val page2 = service.list(tenantId, cursor = page1.nextCursor, pageSize = 3)
            assertEquals(2, page2.items.size)
            assertTrue(!page2.hasMore)
            assertNull(page2.nextCursor)
        }
    }

    @Nested
    inner class StatusTransitions {

        @Test
        fun `open to under_review is valid`() = runTest {
            val disc = service.create(tenantId, makeRequest())
            val updated = service.updateStatus(
                tenantId, disc.uuid(), DiscrepancyStatus.UNDER_REVIEW,
            )
            assertNotNull(updated)
            assertEquals(DiscrepancyStatus.UNDER_REVIEW, updated.status)
        }

        @Test
        fun `open to escalated is valid`() = runTest {
            val disc = service.create(tenantId, makeRequest())
            val updated = service.updateStatus(
                tenantId, disc.uuid(), DiscrepancyStatus.ESCALATED,
            )
            assertNotNull(updated)
            assertEquals(DiscrepancyStatus.ESCALATED, updated.status)
        }

        @Test
        fun `under_review to resolved is valid`() = runTest {
            val disc = service.create(tenantId, makeRequest())
            service.updateStatus(tenantId, disc.uuid(), DiscrepancyStatus.UNDER_REVIEW)
            val updated = service.updateStatus(
                tenantId, disc.uuid(), DiscrepancyStatus.RESOLVED,
                notes = "Corrected", resolvedBy = "admin",
            )
            assertNotNull(updated)
            assertEquals(DiscrepancyStatus.RESOLVED, updated.status)
        }

        @Test
        fun `under_review to waived is valid`() = runTest {
            val disc = service.create(tenantId, makeRequest())
            service.updateStatus(tenantId, disc.uuid(), DiscrepancyStatus.UNDER_REVIEW)
            val updated = service.updateStatus(
                tenantId, disc.uuid(), DiscrepancyStatus.WAIVED,
                notes = "Within acceptable range", resolvedBy = "manager",
            )
            assertNotNull(updated)
            assertEquals(DiscrepancyStatus.WAIVED, updated.status)
        }

        @Test
        fun `escalated to resolved is valid`() = runTest {
            val disc = service.create(tenantId, makeRequest())
            service.updateStatus(tenantId, disc.uuid(), DiscrepancyStatus.ESCALATED)
            val updated = service.updateStatus(
                tenantId, disc.uuid(), DiscrepancyStatus.RESOLVED,
                notes = "Fixed by vendor", resolvedBy = "admin",
            )
            assertNotNull(updated)
            assertEquals(DiscrepancyStatus.RESOLVED, updated.status)
        }

        @Test
        fun `resolved to open is invalid`() = runTest {
            val disc = service.create(tenantId, makeRequest())
            service.resolve(tenantId, disc.uuid(), "Done", "admin")

            val exception = try {
                service.updateStatus(tenantId, disc.uuid(), DiscrepancyStatus.OPEN)
                null
            } catch (e: IllegalStateException) {
                e
            }
            assertNotNull(exception, "Should throw IllegalStateException for invalid transition")
            assertTrue(exception.message!!.contains("Invalid transition"))
        }

        @Test
        fun `waived to open is invalid`() = runTest {
            val disc = service.create(tenantId, makeRequest())
            service.waive(tenantId, disc.uuid(), "Acceptable", "manager")

            val exception = try {
                service.updateStatus(tenantId, disc.uuid(), DiscrepancyStatus.OPEN)
                null
            } catch (e: IllegalStateException) {
                e
            }
            assertNotNull(exception, "Should throw IllegalStateException for invalid transition")
            assertTrue(exception.message!!.contains("Invalid transition"))
        }

        @Test
        fun `updateStatus returns null for non-existent discrepancy`() = runTest {
            val result = service.updateStatus(
                tenantId, UUID.randomUUID(), DiscrepancyStatus.UNDER_REVIEW,
            )
            assertNull(result)
        }

        @Test
        fun `updateStatus respects tenant isolation`() = runTest {
            val disc = service.create(tenantId, makeRequest())
            val result = service.updateStatus(
                tenantId2, disc.uuid(), DiscrepancyStatus.UNDER_REVIEW,
            )
            assertNull(result, "Tenant isolation: cannot update another tenant's discrepancy")
        }
    }

    @Nested
    inner class Resolve {

        @Test
        fun `resolve sets status to resolved with notes and actor`() = runTest {
            val disc = service.create(tenantId, makeRequest())

            val resolved = service.resolve(tenantId, disc.uuid(), "Vendor credited us", "admin")

            assertNotNull(resolved)
            assertEquals(DiscrepancyStatus.RESOLVED, resolved.status)
            assertEquals("Vendor credited us", resolved.resolutionNotes)
            assertEquals("admin", resolved.resolvedBy)
            assertNotNull(resolved.resolvedAt)
        }

        @Test
        fun `resolve writes audit log`() = runTest {
            val disc = service.create(tenantId, makeRequest())
            service.resolve(tenantId, disc.uuid(), "Fixed", "admin")

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq disc.uuid() }
                    .count()
            }
            // 1 for create + 1 for resolve
            assertEquals(2, auditCount)
        }

        @Test
        fun `resolve returns null for non-existent discrepancy`() = runTest {
            val result = service.resolve(tenantId, UUID.randomUUID(), "Notes", "admin")
            assertNull(result)
        }
    }

    @Nested
    inner class Waive {

        @Test
        fun `waive sets status to waived with justification`() = runTest {
            val disc = service.create(tenantId, makeRequest())

            val waived = service.waive(tenantId, disc.uuid(), "Within tolerance", "manager")

            assertNotNull(waived)
            assertEquals(DiscrepancyStatus.WAIVED, waived.status)
            assertEquals("Within tolerance", waived.resolutionNotes)
            assertEquals("manager", waived.resolvedBy)
            assertNotNull(waived.resolvedAt)
        }

        @Test
        fun `waive writes audit log`() = runTest {
            val disc = service.create(tenantId, makeRequest())
            service.waive(tenantId, disc.uuid(), "OK", "manager")

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq disc.uuid() }
                    .count()
            }
            assertEquals(2, auditCount)
        }
    }

    @Nested
    inner class AutoWaiveForInvoice {

        @Test
        fun `auto-waive waives all open discrepancies for invoice`() = runTest {
            service.create(tenantId, makeRequest())
            service.create(tenantId, makeRequest(type = DiscrepancyType.QUANTITY_MISMATCH))

            val waived = service.autoWaiveForInvoice(tenantId, invoiceId, "approver-123")

            assertEquals(2, waived)
            val all = service.list(tenantId, invoiceId = invoiceId)
            assertTrue(all.items.all { it.status == DiscrepancyStatus.WAIVED })
            assertTrue(all.items.all { it.resolvedBy == "approver-123" })
        }

        @Test
        fun `auto-waive skips already resolved discrepancies`() = runTest {
            service.create(tenantId, makeRequest())
            val toResolve = service.create(
                tenantId,
                makeRequest(type = DiscrepancyType.QUANTITY_MISMATCH),
            )
            service.resolve(tenantId, toResolve.uuid(), "Fixed", "admin")

            val waived = service.autoWaiveForInvoice(tenantId, invoiceId, "approver-123")

            assertEquals(1, waived, "Should only waive the one open discrepancy")
        }

        @Test
        fun `auto-waive returns 0 when no open discrepancies`() = runTest {
            val count = service.autoWaiveForInvoice(tenantId, invoiceId, "approver-123")
            assertEquals(0, count)
        }
    }

    @Nested
    inner class EscalateIfNeeded {

        @Test
        fun `escalates high severity discrepancy`() = runTest {
            val disc = service.create(
                tenantId, makeRequest(severity = DiscrepancySeverity.HIGH),
            )

            val escalated = service.escalateIfNeeded(tenantId, disc.uuid())

            assertTrue(escalated)
            val found = service.getById(tenantId, disc.uuid())
            assertNotNull(found)
            assertEquals(DiscrepancyStatus.ESCALATED, found.status)
        }

        @Test
        fun `escalates critical severity discrepancy`() = runTest {
            val disc = service.create(
                tenantId, makeRequest(severity = DiscrepancySeverity.CRITICAL),
            )

            val escalated = service.escalateIfNeeded(tenantId, disc.uuid())

            assertTrue(escalated)
            val found = service.getById(tenantId, disc.uuid())
            assertNotNull(found)
            assertEquals(DiscrepancyStatus.ESCALATED, found.status)
        }

        @Test
        fun `does not escalate low severity discrepancy`() = runTest {
            val disc = service.create(
                tenantId, makeRequest(severity = DiscrepancySeverity.LOW),
            )

            val escalated = service.escalateIfNeeded(tenantId, disc.uuid())

            assertTrue(!escalated)
            val found = service.getById(tenantId, disc.uuid())
            assertNotNull(found)
            assertEquals(DiscrepancyStatus.OPEN, found.status)
        }

        @Test
        fun `does not escalate medium severity discrepancy`() = runTest {
            val disc = service.create(
                tenantId, makeRequest(severity = DiscrepancySeverity.MEDIUM),
            )

            val escalated = service.escalateIfNeeded(tenantId, disc.uuid())

            assertTrue(!escalated)
            val found = service.getById(tenantId, disc.uuid())
            assertNotNull(found)
            assertEquals(DiscrepancyStatus.OPEN, found.status)
        }

        @Test
        fun `does not escalate already resolved discrepancy`() = runTest {
            val disc = service.create(
                tenantId, makeRequest(severity = DiscrepancySeverity.HIGH),
            )
            service.resolve(tenantId, disc.uuid(), "Fixed", "admin")

            val escalated = service.escalateIfNeeded(tenantId, disc.uuid())

            assertTrue(!escalated, "Should not escalate already resolved discrepancy")
        }
    }
}
