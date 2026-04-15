package com.klevar.invoicerecon.discrepancy

import java.util.UUID

import kotlin.test.assertTrue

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
import com.klevar.invoicerecon.ecosystem.NatsPublisher
import com.klevar.invoicerecon.ecosystem.NotificationClient
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.invoice.createInvoiceTables
import com.klevar.invoicerecon.shared.AuditLogTable

/**
 * Tests for wiring DiscrepancyService -> NotificationClient and NatsPublisher.
 * Verifies escalation triggers notifications and NATS events.
 */
class DiscrepancyEcosystemWiringTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val invoiceId = UUID.randomUUID()

    private lateinit var mockNotificationClient: NotificationClient
    private lateinit var mockNatsPublisher: NatsPublisher
    private lateinit var service: DiscrepancyService

    @BeforeEach
    fun setup() {
        ensureDatabase()
        mockNotificationClient = mockk(relaxed = true)
        mockNatsPublisher = mockk(relaxed = true)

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
                it[TenantTable.name] = "Disc Wiring Test"
                it[TenantTable.apiKeyHash] = "hash_disc_wiring_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            exec(
                "INSERT INTO invoices (id, tenant_id, vendor_id, invoice_number, " +
                    "status, invoice_date, subtotal, tax_amount, total_amount, " +
                    "match_confidence, created_at, updated_at) VALUES " +
                    "('$invoiceId', '$tenantId', '$vendorId', 'INV-DISC-001', " +
                    "'matched', '2026-04-01', 50000, 5000, 55000, 0.850, now(), now())"
            )
        }
    }

    private fun createService(
        notificationEnabled: Boolean = false,
        natsEnabled: Boolean = false,
    ): DiscrepancyService {
        service = DiscrepancyService(
            notificationClient = if (notificationEnabled) mockNotificationClient else null,
            natsPublisher = if (natsEnabled) mockNatsPublisher else null,
        )
        return service
    }

    private suspend fun createHighSeverityDiscrepancy(): Discrepancy {
        return service.create(
            tenantId,
            CreateDiscrepancyRequest(
                invoiceId = invoiceId.toString(),
                type = DiscrepancyType.OVERCHARGE,
                severity = DiscrepancySeverity.HIGH,
                amountCents = 5000L,
                currency = "EUR",
                description = "Overcharged significantly",
            ),
        )
    }

    private suspend fun createCriticalSeverityDiscrepancy(): Discrepancy {
        return service.create(
            tenantId,
            CreateDiscrepancyRequest(
                invoiceId = invoiceId.toString(),
                type = DiscrepancyType.OVERCHARGE,
                severity = DiscrepancySeverity.CRITICAL,
                amountCents = 50000L,
                currency = "EUR",
                description = "Major overcharge detected",
            ),
        )
    }

    private suspend fun createLowSeverityDiscrepancy(): Discrepancy {
        return service.create(
            tenantId,
            CreateDiscrepancyRequest(
                invoiceId = invoiceId.toString(),
                type = DiscrepancyType.PRICE_MISMATCH,
                severity = DiscrepancySeverity.LOW,
                amountCents = 100L,
                currency = "EUR",
                description = "Minor price diff",
            ),
        )
    }

    @Nested
    inner class EscalationNotification {

        @Test
        fun `escalation sends notification for high severity discrepancy`() = runTest {
            createService(notificationEnabled = true)

            coEvery { mockNotificationClient.sendEvent(any(), any(), any()) } returns true

            val disc = createHighSeverityDiscrepancy()
            val escalated = service.escalateIfNeeded(tenantId, UUID.fromString(disc.id))

            assertTrue(escalated)
            coVerify {
                mockNotificationClient.sendEvent(
                    eq("invoice.discrepancy.detected"),
                    eq(tenantId),
                    any(),
                )
            }
        }

        @Test
        fun `escalation sends notification for critical severity discrepancy`() = runTest {
            createService(notificationEnabled = true)

            coEvery { mockNotificationClient.sendEvent(any(), any(), any()) } returns true

            val disc = createCriticalSeverityDiscrepancy()
            val escalated = service.escalateIfNeeded(tenantId, UUID.fromString(disc.id))

            assertTrue(escalated)
            coVerify {
                mockNotificationClient.sendEvent(
                    eq("invoice.discrepancy.detected"),
                    eq(tenantId),
                    any(),
                )
            }
        }

        @Test
        fun `does not send notification for low severity (not escalated)`() = runTest {
            createService(notificationEnabled = true)

            val disc = createLowSeverityDiscrepancy()
            service.escalateIfNeeded(tenantId, UUID.fromString(disc.id))

            coVerify(exactly = 0) {
                mockNotificationClient.sendEvent(any(), any(), any())
            }
        }

        @Test
        fun `does not send notification when hub is disabled`() = runTest {
            createService(notificationEnabled = false)

            val disc = createHighSeverityDiscrepancy()
            service.escalateIfNeeded(tenantId, UUID.fromString(disc.id))

            coVerify(exactly = 0) {
                mockNotificationClient.sendEvent(any(), any(), any())
            }
        }
    }

    @Nested
    inner class NatsWiring {

        @Test
        fun `escalation publishes NATS event for high severity`() = runTest {
            createService(natsEnabled = true)

            coEvery { mockNatsPublisher.publish(any(), any()) } returns true

            val disc = createHighSeverityDiscrepancy()
            service.escalateIfNeeded(tenantId, UUID.fromString(disc.id))

            coVerify {
                mockNatsPublisher.publish(
                    eq("invoice.discrepancy.detected"),
                    match { payload ->
                        payload.contains(tenantId.toString()) &&
                            payload.contains(invoiceId.toString())
                    },
                )
            }
        }

        @Test
        fun `does not publish NATS event for low severity (not escalated)`() = runTest {
            createService(natsEnabled = true)

            val disc = createLowSeverityDiscrepancy()
            service.escalateIfNeeded(tenantId, UUID.fromString(disc.id))

            coVerify(exactly = 0) {
                mockNatsPublisher.publish(any(), any())
            }
        }

        @Test
        fun `does not publish NATS event when disabled`() = runTest {
            createService(natsEnabled = false)

            val disc = createHighSeverityDiscrepancy()
            service.escalateIfNeeded(tenantId, UUID.fromString(disc.id))

            coVerify(exactly = 0) {
                mockNatsPublisher.publish(any(), any())
            }
        }
    }
}
