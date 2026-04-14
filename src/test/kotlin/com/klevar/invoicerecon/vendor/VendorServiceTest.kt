package com.klevar.invoicerecon.vendor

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

import kotlinx.coroutines.test.runTest

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.shared.AuditLogTable

/**
 * Tests for VendorService -- CRUD operations, fuzzy search,
 * cursor-based pagination, and tenant isolation.
 */
class VendorServiceTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val tenantId2 = UUID.randomUUID()
    private lateinit var service: VendorService

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable, VendorTable, AuditLogTable)
            AuditLogTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()
            TenantTable.insert {
                it[id] = tenantId
                it[name] = "Test Tenant"
                it[apiKeyHash] = "hash_svc_test_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
            TenantTable.insert {
                it[id] = tenantId2
                it[name] = "Other Tenant"
                it[apiKeyHash] = "hash_svc_other_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
        }
        service = VendorService()
    }

    /** Helper to convert Vendor.id (String) to UUID for service calls. */
    private fun Vendor.uuid(): UUID = UUID.fromString(id)

    @Nested
    inner class Create {

        @Test
        fun `creates vendor with all fields`() = runTest {
            val request = CreateVendorRequest(
                name = "ACME Corp",
                code = "ACME-001",
                taxId = "US123456789",
                defaultCurrency = "USD",
                paymentTermsDays = 45,
                metadata = """{"region": "NA"}""",
            )

            val vendor = service.create(tenantId, request)

            assertNotNull(vendor.id)
            assertEquals("ACME Corp", vendor.name)
            assertEquals("ACME-001", vendor.code)
            assertEquals("US123456789", vendor.taxId)
            assertEquals("USD", vendor.defaultCurrency)
            assertEquals(45, vendor.paymentTermsDays)
            assertEquals("""{"region": "NA"}""", vendor.metadata)
            assertTrue(vendor.isActive)
            assertNotNull(vendor.createdAt)
            assertNotNull(vendor.updatedAt)
        }

        @Test
        fun `creates vendor with defaults when optional fields omitted`() = runTest {
            val request = CreateVendorRequest(name = "Minimal Vendor")

            val vendor = service.create(tenantId, request)

            assertEquals("Minimal Vendor", vendor.name)
            assertNull(vendor.code)
            assertNull(vendor.taxId)
            assertEquals("EUR", vendor.defaultCurrency)
            assertEquals(30, vendor.paymentTermsDays)
            assertEquals("{}", vendor.metadata)
            assertTrue(vendor.isActive)
        }

        @Test
        fun `create writes audit log entry`() = runTest {
            val request = CreateVendorRequest(name = "Audited Vendor")

            val vendor = service.create(tenantId, request)

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq vendor.uuid() }
                    .count()
            }
            assertEquals(1, auditCount)
        }
    }

    @Nested
    inner class GetById {

        @Test
        fun `returns vendor when found`() = runTest {
            val created = service.create(tenantId, CreateVendorRequest(name = "Findable"))

            val found = service.getById(tenantId, created.uuid())

            assertNotNull(found)
            assertEquals(created.id, found.id)
            assertEquals("Findable", found.name)
        }

        @Test
        fun `returns null when vendor does not exist`() = runTest {
            val found = service.getById(tenantId, UUID.randomUUID())
            assertNull(found)
        }

        @Test
        fun `returns null for vendor belonging to different tenant`() = runTest {
            val created = service.create(tenantId, CreateVendorRequest(name = "Tenant1 Vendor"))

            val found = service.getById(tenantId2, created.uuid())
            assertNull(found, "Tenant isolation: vendor should not be visible to other tenant")
        }
    }

    @Nested
    inner class Update {

        @Test
        fun `updates vendor fields`() = runTest {
            val created = service.create(tenantId, CreateVendorRequest(
                name = "Old Name",
                code = "OLD-001",
            ))

            val updated = service.update(tenantId, created.uuid(), UpdateVendorRequest(
                name = "New Name",
                code = "NEW-001",
                defaultCurrency = "GBP",
                paymentTermsDays = 60,
            ))

            assertNotNull(updated)
            assertEquals("New Name", updated.name)
            assertEquals("NEW-001", updated.code)
            assertEquals("GBP", updated.defaultCurrency)
            assertEquals(60, updated.paymentTermsDays)
        }

        @Test
        fun `returns null when updating non-existent vendor`() = runTest {
            val updated = service.update(
                tenantId,
                UUID.randomUUID(),
                UpdateVendorRequest(name = "Ghost"),
            )
            assertNull(updated)
        }

        @Test
        fun `returns null when updating vendor from different tenant`() = runTest {
            val created = service.create(tenantId, CreateVendorRequest(name = "Original"))

            val updated = service.update(tenantId2, created.uuid(), UpdateVendorRequest(
                name = "Hijacked",
            ))
            assertNull(updated, "Tenant isolation: cannot update another tenant's vendor")
        }

        @Test
        fun `update writes audit log entry`() = runTest {
            val created = service.create(tenantId, CreateVendorRequest(name = "Audit Update"))

            service.update(tenantId, created.uuid(), UpdateVendorRequest(name = "Updated Name"))

            val auditCount = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq created.uuid() }
                    .count()
            }
            // 1 for create + 1 for update
            assertEquals(2, auditCount)
        }

        @Test
        fun `partial update only modifies specified fields`() = runTest {
            val created = service.create(tenantId, CreateVendorRequest(
                name = "Partial",
                code = "PART-001",
                defaultCurrency = "USD",
                paymentTermsDays = 45,
            ))

            val updated = service.update(tenantId, created.uuid(), UpdateVendorRequest(
                name = "Partial Updated",
            ))

            assertNotNull(updated)
            assertEquals("Partial Updated", updated.name)
            assertEquals("PART-001", updated.code)
            assertEquals("USD", updated.defaultCurrency)
            assertEquals(45, updated.paymentTermsDays)
        }
    }

    @Nested
    inner class ListVendors {

        @Test
        fun `lists vendors for tenant`() = runTest {
            service.create(tenantId, CreateVendorRequest(name = "Vendor A"))
            service.create(tenantId, CreateVendorRequest(name = "Vendor B"))
            service.create(tenantId2, CreateVendorRequest(name = "Other Tenant Vendor"))

            val result = service.list(tenantId)

            assertEquals(2, result.items.size)
            assertTrue(result.items.all { it.name.startsWith("Vendor") })
        }

        @Test
        fun `respects page size parameter`() = runTest {
            repeat(5) { i ->
                service.create(tenantId, CreateVendorRequest(name = "Vendor $i"))
            }

            val result = service.list(tenantId, pageSize = 3)

            assertEquals(3, result.items.size)
            assertTrue(result.hasMore)
            assertNotNull(result.nextCursor)
        }

        @Test
        fun `cursor-based pagination returns next page`() = runTest {
            repeat(5) { i ->
                service.create(tenantId, CreateVendorRequest(name = "Vendor $i"))
            }

            val page1 = service.list(tenantId, pageSize = 3)
            assertEquals(3, page1.items.size)
            assertTrue(page1.hasMore)

            val page2 = service.list(tenantId, cursor = page1.nextCursor, pageSize = 3)
            assertEquals(2, page2.items.size)
            assertTrue(!page2.hasMore)
            assertNull(page2.nextCursor)
        }

        @Test
        fun `filters by active status`() = runTest {
            service.create(tenantId, CreateVendorRequest(name = "Active Vendor"))
            val inactive = service.create(tenantId, CreateVendorRequest(name = "Inactive Vendor"))
            service.update(tenantId, inactive.uuid(), UpdateVendorRequest(isActive = false))

            val activeOnly = service.list(tenantId, active = true)
            assertEquals(1, activeOnly.items.size)
            assertEquals("Active Vendor", activeOnly.items.first().name)

            val inactiveOnly = service.list(tenantId, active = false)
            assertEquals(1, inactiveOnly.items.size)
            assertEquals("Inactive Vendor", inactiveOnly.items.first().name)
        }

        @Test
        fun `filters by search term on name`() = runTest {
            service.create(tenantId, CreateVendorRequest(name = "ACME Corporation"))
            service.create(tenantId, CreateVendorRequest(name = "Beta Industries"))

            val result = service.list(tenantId, search = "ACME")

            assertEquals(1, result.items.size)
            assertEquals("ACME Corporation", result.items.first().name)
        }
    }

    @Nested
    inner class FindByCode {

        @Test
        fun `finds vendor by code within tenant`() = runTest {
            service.create(tenantId, CreateVendorRequest(name = "Code Vendor", code = "CV-001"))

            val found = service.findByCode(tenantId, "CV-001")
            assertNotNull(found)
            assertEquals("Code Vendor", found.name)
        }

        @Test
        fun `returns null for non-existent code`() = runTest {
            val found = service.findByCode(tenantId, "MISSING")
            assertNull(found)
        }

        @Test
        fun `respects tenant isolation for code lookup`() = runTest {
            service.create(tenantId, CreateVendorRequest(name = "My Vendor", code = "ISO-001"))

            val found = service.findByCode(tenantId2, "ISO-001")
            assertNull(found, "Tenant isolation: code lookup scoped by tenant")
        }
    }

    @Nested
    inner class FindByTaxId {

        @Test
        fun `finds vendor by tax ID within tenant`() = runTest {
            service.create(tenantId, CreateVendorRequest(
                name = "Tax Vendor",
                taxId = "TAX-123",
            ))

            val found = service.findByTaxId(tenantId, "TAX-123")
            assertNotNull(found)
            assertEquals("Tax Vendor", found.name)
        }

        @Test
        fun `returns null for non-existent tax ID`() = runTest {
            val found = service.findByTaxId(tenantId, "MISSING")
            assertNull(found)
        }

        @Test
        fun `respects tenant isolation for tax ID lookup`() = runTest {
            service.create(tenantId, CreateVendorRequest(
                name = "Taxed Vendor",
                taxId = "TAX-ISO",
            ))

            val found = service.findByTaxId(tenantId2, "TAX-ISO")
            assertNull(found, "Tenant isolation: tax ID lookup scoped by tenant")
        }
    }

    @Nested
    inner class FuzzySearch {

        @Test
        fun `fuzzy search finds similar vendor names`() = runTest {
            service.create(tenantId, CreateVendorRequest(name = "ACME Corporation"))
            service.create(tenantId, CreateVendorRequest(name = "Beta Industries"))

            val results = service.fuzzySearch(tenantId, "Acme Corp")

            assertTrue(results.isNotEmpty(), "Fuzzy search should find similar names")
            assertEquals("ACME Corporation", results.first().name)
        }

        @Test
        fun `fuzzy search respects tenant isolation`() = runTest {
            service.create(tenantId, CreateVendorRequest(name = "ACME Corporation"))
            service.create(tenantId2, CreateVendorRequest(name = "ACME Industries"))

            val results = service.fuzzySearch(tenantId, "ACME")

            assertTrue(results.all { it.tenantId == tenantId.toString() })
        }
    }
}
