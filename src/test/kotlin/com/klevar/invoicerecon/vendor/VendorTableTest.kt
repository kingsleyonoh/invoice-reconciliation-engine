package com.klevar.invoicerecon.vendor

import java.util.UUID

import kotlin.test.assertEquals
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

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.helpers.DatabaseTest

/**
 * Tests for VendorTable -- Exposed table object mapping to vendors DB table.
 * Verifies field storage, defaults, uniqueness, and FK constraints.
 */
class VendorTableTest : DatabaseTest() {

    private val testTenantId = UUID.randomUUID()

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable, VendorTable)
            VendorTable.deleteAll()
            TenantTable.deleteAll()
            // Seed a tenant for FK references
            TenantTable.insert {
                it[id] = testTenantId
                it[name] = "Test Tenant"
                it[apiKeyHash] = "hash_vendor_test_${UUID.randomUUID()}"
                it[apiKeyPrefix] = "ire_live"
            }
        }
    }

    @Nested
    inner class InsertAndRead {

        @Test
        fun `inserts vendor with all fields and reads back correctly`() {
            val vendorId = UUID.randomUUID()

            transaction {
                VendorTable.insert {
                    it[id] = vendorId
                    it[VendorTable.tenantId] = testTenantId
                    it[name] = "ACME Corporation"
                    it[code] = "ACME-001"
                    it[taxId] = "US123456789"
                    it[defaultCurrency] = "USD"
                    it[paymentTermsDays] = 45
                    it[metadata] = """{"region": "north-america"}"""
                    it[isActive] = true
                }
            }

            val rows = transaction {
                VendorTable.selectAll()
                    .where { VendorTable.id eq vendorId }
                    .toList()
            }
            assertEquals(1, rows.size)
            val row = rows.first()
            assertEquals(testTenantId, row[VendorTable.tenantId])
            assertEquals("ACME Corporation", row[VendorTable.name])
            assertEquals("ACME-001", row[VendorTable.code])
            assertEquals("US123456789", row[VendorTable.taxId])
            assertEquals("USD", row[VendorTable.defaultCurrency])
            assertEquals(45, row[VendorTable.paymentTermsDays])
            assertEquals("""{"region": "north-america"}""", row[VendorTable.metadata])
            assertTrue(row[VendorTable.isActive])
        }

        @Test
        fun `inserts vendor with nullable fields as null`() {
            val vendorId = UUID.randomUUID()

            transaction {
                VendorTable.insert {
                    it[id] = vendorId
                    it[VendorTable.tenantId] = testTenantId
                    it[name] = "Minimal Vendor"
                }
            }

            val row = transaction {
                VendorTable.selectAll()
                    .where { VendorTable.id eq vendorId }
                    .single()
            }
            assertEquals("Minimal Vendor", row[VendorTable.name])
            assertEquals(null, row[VendorTable.code])
            assertEquals(null, row[VendorTable.taxId])
        }
    }

    @Nested
    inner class Defaults {

        @Test
        fun `defaults is_active to true`() {
            val vendorId = UUID.randomUUID()

            transaction {
                VendorTable.insert {
                    it[id] = vendorId
                    it[VendorTable.tenantId] = testTenantId
                    it[name] = "Default Active Vendor"
                }
            }

            val row = transaction {
                VendorTable.selectAll()
                    .where { VendorTable.id eq vendorId }
                    .single()
            }
            assertTrue(row[VendorTable.isActive])
        }

        @Test
        fun `defaults default_currency to EUR`() {
            val vendorId = UUID.randomUUID()

            transaction {
                VendorTable.insert {
                    it[id] = vendorId
                    it[VendorTable.tenantId] = testTenantId
                    it[name] = "Default Currency Vendor"
                }
            }

            val row = transaction {
                VendorTable.selectAll()
                    .where { VendorTable.id eq vendorId }
                    .single()
            }
            assertEquals("EUR", row[VendorTable.defaultCurrency])
        }

        @Test
        fun `defaults payment_terms_days to 30`() {
            val vendorId = UUID.randomUUID()

            transaction {
                VendorTable.insert {
                    it[id] = vendorId
                    it[VendorTable.tenantId] = testTenantId
                    it[name] = "Default Terms Vendor"
                }
            }

            val row = transaction {
                VendorTable.selectAll()
                    .where { VendorTable.id eq vendorId }
                    .single()
            }
            assertEquals(30, row[VendorTable.paymentTermsDays])
        }

        @Test
        fun `defaults metadata to empty JSON object`() {
            val vendorId = UUID.randomUUID()

            transaction {
                VendorTable.insert {
                    it[id] = vendorId
                    it[VendorTable.tenantId] = testTenantId
                    it[name] = "Default Metadata Vendor"
                }
            }

            val row = transaction {
                VendorTable.selectAll()
                    .where { VendorTable.id eq vendorId }
                    .single()
            }
            assertEquals("{}", row[VendorTable.metadata])
        }
    }

    @Nested
    inner class AutoGeneratedFields {

        @Test
        fun `created_at is auto-populated`() {
            val vendorId = UUID.randomUUID()

            transaction {
                VendorTable.insert {
                    it[id] = vendorId
                    it[VendorTable.tenantId] = testTenantId
                    it[name] = "Timestamp Vendor"
                }
            }

            val row = transaction {
                VendorTable.selectAll()
                    .where { VendorTable.id eq vendorId }
                    .single()
            }
            assertNotNull(row[VendorTable.createdAt])
        }

        @Test
        fun `updated_at is auto-populated`() {
            val vendorId = UUID.randomUUID()

            transaction {
                VendorTable.insert {
                    it[id] = vendorId
                    it[VendorTable.tenantId] = testTenantId
                    it[name] = "UpdatedAt Vendor"
                }
            }

            val row = transaction {
                VendorTable.selectAll()
                    .where { VendorTable.id eq vendorId }
                    .single()
            }
            assertNotNull(row[VendorTable.updatedAt])
        }
    }

    @Nested
    inner class MultipleInserts {

        @Test
        fun `same code in different tenants is allowed`() {
            val tenantId2 = UUID.randomUUID()
            transaction {
                TenantTable.insert {
                    it[id] = tenantId2
                    it[name] = "Tenant 2"
                    it[apiKeyHash] = "hash_tenant2_${UUID.randomUUID()}"
                    it[apiKeyPrefix] = "ire_live"
                }
            }

            transaction {
                VendorTable.insert {
                    it[VendorTable.tenantId] = testTenantId
                    it[name] = "Vendor Tenant 1"
                    it[code] = "SHARED-CODE"
                }
                VendorTable.insert {
                    it[VendorTable.tenantId] = tenantId2
                    it[name] = "Vendor Tenant 2"
                    it[code] = "SHARED-CODE"
                }
            }

            val count = transaction {
                VendorTable.selectAll()
                    .where { VendorTable.code eq "SHARED-CODE" }
                    .count()
            }
            assertEquals(2, count)
        }

        @Test
        fun `multiple vendors with null code in same tenant is allowed`() {
            transaction {
                VendorTable.insert {
                    it[VendorTable.tenantId] = testTenantId
                    it[name] = "No Code Vendor A"
                }
                VendorTable.insert {
                    it[VendorTable.tenantId] = testTenantId
                    it[name] = "No Code Vendor B"
                }
            }

            val count = transaction {
                VendorTable.selectAll()
                    .where { VendorTable.tenantId eq testTenantId }
                    .count()
            }
            assertEquals(2, count)
        }
    }
}
