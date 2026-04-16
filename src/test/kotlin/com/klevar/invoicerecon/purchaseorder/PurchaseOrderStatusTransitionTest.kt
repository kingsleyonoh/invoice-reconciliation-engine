package com.klevar.invoicerecon.purchaseorder

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import kotlinx.coroutines.test.runTest

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for PO status transitions -- enforces valid state machine:
 * open -> partially_received, open -> cancelled,
 * partially_received -> fully_received, partially_received -> closed,
 * fully_received -> closed.
 */
class PurchaseOrderStatusTransitionTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private lateinit var service: PurchaseOrderService

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(
                TenantTable, VendorTable,
                PurchaseOrderTable, PurchaseOrderLineTable,
                AuditLogTable,
            )
            AuditLogTable.deleteAll()
            PurchaseOrderLineTable.deleteAll()
            PurchaseOrderTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "Status Transition Tenant"
                it[TenantTable.apiKeyHash] = "hash_status_${UUID.randomUUID()}"
                it[TenantTable.apiKeyPrefix] = "ire_live"
            }
            exec(
                "INSERT INTO vendors (id, tenant_id, name, created_at, updated_at) VALUES " +
                    "('$vendorId', '$tenantId', 'Status Test Vendor', now(), now())"
            )
        }
        service = PurchaseOrderService()
    }

    private suspend fun createOpenPo(poNumber: String = "PO-ST-${UUID.randomUUID().toString().take(8)}"): PurchaseOrder {
        return service.create(
            tenantId,
            CreatePurchaseOrderRequest(
                vendorId = vendorId.toString(),
                poNumber = poNumber,
                issuedDate = "2026-04-01",
                lines = listOf(
                    PurchaseOrderLineRequest(
                        lineNumber = 1,
                        description = "Widget",
                        quantity = "10.0000",
                        unitPrice = 5000L,
                    ),
                ),
            ),
        )
    }

    @Nested
    inner class ValidTransitions {

        @Test
        fun `open to partially_received is valid`() = runTest {
            val po = createOpenPo()
            val updated = service.updateStatus(
                tenantId, UUID.fromString(po.id), PurchaseOrderStatus.PARTIALLY_RECEIVED,
            )
            assertEquals(PurchaseOrderStatus.PARTIALLY_RECEIVED, updated.status)
        }

        @Test
        fun `open to cancelled is valid`() = runTest {
            val po = createOpenPo()
            val updated = service.updateStatus(
                tenantId, UUID.fromString(po.id), PurchaseOrderStatus.CANCELLED,
            )
            assertEquals(PurchaseOrderStatus.CANCELLED, updated.status)
        }

        @Test
        fun `partially_received to fully_received is valid`() = runTest {
            val po = createOpenPo()
            service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.PARTIALLY_RECEIVED)
            val updated = service.updateStatus(
                tenantId, UUID.fromString(po.id), PurchaseOrderStatus.FULLY_RECEIVED,
            )
            assertEquals(PurchaseOrderStatus.FULLY_RECEIVED, updated.status)
        }

        @Test
        fun `partially_received to closed is valid`() = runTest {
            val po = createOpenPo()
            service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.PARTIALLY_RECEIVED)
            val updated = service.updateStatus(
                tenantId, UUID.fromString(po.id), PurchaseOrderStatus.CLOSED,
            )
            assertEquals(PurchaseOrderStatus.CLOSED, updated.status)
        }

        @Test
        fun `fully_received to closed is valid`() = runTest {
            val po = createOpenPo()
            service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.PARTIALLY_RECEIVED)
            service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.FULLY_RECEIVED)
            val updated = service.updateStatus(
                tenantId, UUID.fromString(po.id), PurchaseOrderStatus.CLOSED,
            )
            assertEquals(PurchaseOrderStatus.CLOSED, updated.status)
        }
    }

    @Nested
    inner class InvalidTransitions {

        @Test
        fun `open to fully_received is invalid`() = runTest {
            val po = createOpenPo()
            val exception = assertFailsWith<IllegalStateException> {
                service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.FULLY_RECEIVED)
            }
            assertTrue(exception.message!!.contains("transition", ignoreCase = true))
        }

        @Test
        fun `open to closed is invalid`() = runTest {
            val po = createOpenPo()
            val exception = assertFailsWith<IllegalStateException> {
                service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.CLOSED)
            }
            assertTrue(exception.message!!.contains("transition", ignoreCase = true))
        }

        @Test
        fun `cancelled to open is invalid`() = runTest {
            val po = createOpenPo()
            service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.CANCELLED)
            val exception = assertFailsWith<IllegalStateException> {
                service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.OPEN)
            }
            assertTrue(exception.message!!.contains("transition", ignoreCase = true))
        }

        @Test
        fun `closed to open is invalid`() = runTest {
            val po = createOpenPo()
            service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.PARTIALLY_RECEIVED)
            service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.CLOSED)
            val exception = assertFailsWith<IllegalStateException> {
                service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.OPEN)
            }
            assertTrue(exception.message!!.contains("transition", ignoreCase = true))
        }

        @Test
        fun `fully_received to partially_received is invalid`() = runTest {
            val po = createOpenPo()
            service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.PARTIALLY_RECEIVED)
            service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.FULLY_RECEIVED)
            val exception = assertFailsWith<IllegalStateException> {
                service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.PARTIALLY_RECEIVED)
            }
            assertTrue(exception.message!!.contains("transition", ignoreCase = true))
        }

        @Test
        fun `same status transition is invalid`() = runTest {
            val po = createOpenPo()
            val exception = assertFailsWith<IllegalStateException> {
                service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.OPEN)
            }
            assertTrue(exception.message!!.contains("transition", ignoreCase = true))
        }
    }

    @Nested
    inner class AuditAndTenantIsolation {

        @Test
        fun `status transition writes audit log with old and new status`() = runTest {
            val po = createOpenPo()
            service.updateStatus(tenantId, UUID.fromString(po.id), PurchaseOrderStatus.PARTIALLY_RECEIVED)

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq UUID.fromString(po.id) }
                    .count()
            }
            // 1 for create + 1 for status_changed
            assertEquals(2, auditCount)
        }

        @Test
        fun `updateStatus returns not found for other tenant PO`() = runTest {
            val po = createOpenPo()
            val otherTenantId = UUID.randomUUID()
            transaction {
                TenantTable.insert {
                    it[TenantTable.id] = otherTenantId
                    it[TenantTable.name] = "Other Tenant"
                    it[TenantTable.apiKeyHash] = "hash_other_${UUID.randomUUID()}"
                    it[TenantTable.apiKeyPrefix] = "ire_live"
                }
            }

            val exception = assertFailsWith<NoSuchElementException> {
                service.updateStatus(otherTenantId, UUID.fromString(po.id), PurchaseOrderStatus.CANCELLED)
            }
            assertTrue(exception.message!!.contains("not found", ignoreCase = true))
        }

        @Test
        fun `updateStatus returns not found for non-existent PO`() = runTest {
            val exception = assertFailsWith<NoSuchElementException> {
                service.updateStatus(tenantId, UUID.randomUUID(), PurchaseOrderStatus.CANCELLED)
            }
            assertTrue(exception.message!!.contains("not found", ignoreCase = true))
        }
    }
}
