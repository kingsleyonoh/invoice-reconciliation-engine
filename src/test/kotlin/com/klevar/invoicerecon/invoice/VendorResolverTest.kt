package com.klevar.invoicerecon.invoice

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction

import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import kotlinx.coroutines.runBlocking

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.shared.AuditLogTable
import com.klevar.invoicerecon.vendor.VendorService
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Tests for VendorResolver -- multi-strategy vendor lookup during invoice ingestion.
 * Strategies: exact code -> tax_id -> fuzzy name match -> auto-create inactive vendor.
 */
class VendorResolverTest : DatabaseTest() {

    private val tenantId = UUID.randomUUID()
    private val vendorId = UUID.randomUUID()
    private val vendorService = VendorService()
    private lateinit var resolver: VendorResolver

    @BeforeEach
    fun setup() {
        ensureDatabase()
        resolver = VendorResolver(vendorService)
        transaction {
            SchemaUtils.create(TenantTable, VendorTable, AuditLogTable)
            AuditLogTable.deleteAll()
            VendorTable.deleteAll()
            TenantTable.deleteAll()
            TenantTable.insert {
                it[TenantTable.id] = tenantId
                it[TenantTable.name] = "VendorResolver Test Tenant"
                it[TenantTable.apiKeyHash] = "test-hash-vr"
                it[TenantTable.apiKeyPrefix] = "ire_test"
                it[TenantTable.isActive] = true
            }
            exec(
                "INSERT INTO vendors (id, tenant_id, name, code, tax_id, is_active, created_at, updated_at) VALUES " +
                    "('$vendorId', '$tenantId', 'Acme Corporation', 'ACME-001', 'TAX-123456', true, now(), now())"
            )
        }
    }

    @Nested
    inner class ExactCodeMatch {

        @Test
        fun `resolves vendor by exact code match`() = runBlocking {
            val result = resolver.resolveVendor(tenantId, code = "ACME-001")
            assertEquals(vendorId.toString(), result.id)
            assertTrue(result.isActive)
        }

        @Test
        fun `returns null code match for non-existent code`() = runBlocking {
            val result = resolver.resolveVendor(tenantId, code = "NONEXIST")
            // Should fall through to auto-create
            assertFalse(result.isActive)
        }
    }

    @Nested
    inner class TaxIdMatch {

        @Test
        fun `resolves vendor by tax_id when code is absent`() = runBlocking {
            val result = resolver.resolveVendor(tenantId, taxId = "TAX-123456")
            assertEquals(vendorId.toString(), result.id)
        }

        @Test
        fun `resolves vendor by tax_id when code does not match`() = runBlocking {
            val result = resolver.resolveVendor(tenantId, code = "WRONG-CODE", taxId = "TAX-123456")
            assertEquals(vendorId.toString(), result.id)
        }
    }

    @Nested
    inner class FuzzyNameMatch {

        @Test
        fun `resolves vendor by fuzzy name match above 0_90 threshold`() = runBlocking {
            // "Acme Corporaton" (typo) should fuzzy-match "Acme Corporation" > 0.90
            val result = resolver.resolveVendor(tenantId, name = "Acme Corporaton")
            assertEquals(vendorId.toString(), result.id)
        }

        @Test
        fun `does not match names below 0_90 threshold`() = runBlocking {
            // A very different name should not fuzzy-match
            val result = resolver.resolveVendor(tenantId, name = "Totally Different Company XYZ")
            assertFalse(result.isActive) // should auto-create
        }
    }

    @Nested
    inner class AutoCreateVendor {

        @Test
        fun `auto-creates inactive vendor when no match found`() = runBlocking {
            val result = resolver.resolveVendor(
                tenantId,
                code = "NEW-VENDOR",
                name = "Brand New Vendor LLC"
            )
            assertNotNull(result.id)
            assertFalse(result.isActive)
            assertEquals("Brand New Vendor LLC", result.name)
        }

        @Test
        fun `auto-created vendor has code set`() = runBlocking {
            val result = resolver.resolveVendor(
                tenantId,
                code = "NEW-V2",
                name = "New Vendor Two"
            )
            assertEquals("NEW-V2", result.code)
            assertFalse(result.isActive)
        }

        @Test
        fun `auto-creates vendor with name when only name provided`() = runBlocking {
            val result = resolver.resolveVendor(
                tenantId,
                name = "Unknown Vendor That Does Not Exist"
            )
            assertFalse(result.isActive)
            assertEquals("Unknown Vendor That Does Not Exist", result.name)
        }

        @Test
        fun `auto-creates vendor when all strategies fail`() = runBlocking {
            val result = resolver.resolveVendor(
                tenantId,
                code = "NOPE",
                taxId = "NOPE-TAX",
                name = "Absolutely No Match Possible ZZZZ"
            )
            assertFalse(result.isActive)
        }
    }

    @Nested
    inner class StrategyPriority {

        @Test
        fun `code match takes priority over tax_id and name`() = runBlocking {
            // Create a second vendor with a similar name but different code
            val vendorId2 = UUID.randomUUID()
            transaction {
                exec(
                    "INSERT INTO vendors (id, tenant_id, name, code, tax_id, is_active, created_at, updated_at) VALUES " +
                        "('$vendorId2', '$tenantId', 'Acme Corp', 'ACME-002', 'TAX-999', true, now(), now())"
                )
            }
            val result = resolver.resolveVendor(
                tenantId,
                code = "ACME-001",
                taxId = "TAX-999",
                name = "Acme Corp"
            )
            assertEquals(vendorId.toString(), result.id) // matched by code, not taxId
        }
    }
}
