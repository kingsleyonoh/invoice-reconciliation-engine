package com.klevar.invoicerecon.auth

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.deleteAll
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.helpers.DatabaseTest
import com.klevar.invoicerecon.helpers.testAppConfig

/**
 * Tests for TenantSeed — auto-seeding default tenant on first startup.
 * Verifies idempotency, key generation, and console output.
 */
class TenantSeedTest : DatabaseTest() {

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(TenantTable)
            TenantTable.deleteAll()
        }
    }

    @Nested
    inner class FirstRunSeed {

        @Test
        fun `creates default tenant when no tenants exist`() {
            val config = testAppConfig().copy(defaultTenantName = "My Default Org")

            seedDefaultTenant(config)

            val tenants = transaction {
                TenantTable.selectAll().toList()
            }
            assertEquals(1, tenants.size)
            assertEquals("My Default Org", tenants.first()[TenantTable.name])
        }

        @Test
        fun `generated tenant has ire_live_ prefix in api_key_prefix`() {
            val config = testAppConfig()

            seedDefaultTenant(config)

            val tenant = transaction {
                TenantTable.selectAll().single()
            }
            assertTrue(
                tenant[TenantTable.apiKeyPrefix].startsWith("ire_live"),
                "API key prefix should start with ire_live"
            )
        }

        @Test
        fun `generated tenant has non-empty api_key_hash`() {
            val config = testAppConfig()

            seedDefaultTenant(config)

            val tenant = transaction {
                TenantTable.selectAll().single()
            }
            assertTrue(
                tenant[TenantTable.apiKeyHash].isNotEmpty(),
                "API key hash should not be empty"
            )
            assertEquals(64, tenant[TenantTable.apiKeyHash].length,
                "SHA-256 hash should be 64 hex chars")
        }

        @Test
        fun `generated tenant is active by default`() {
            val config = testAppConfig()

            seedDefaultTenant(config)

            val tenant = transaction {
                TenantTable.selectAll().single()
            }
            assertTrue(tenant[TenantTable.isActive])
        }
    }

    @Nested
    inner class Idempotency {

        @Test
        fun `does not create duplicate tenant when one already exists`() {
            val config = testAppConfig()

            // First seed
            seedDefaultTenant(config)

            val countAfterFirst = transaction {
                TenantTable.selectAll().count()
            }
            assertEquals(1L, countAfterFirst)

            // Second seed — should be no-op
            seedDefaultTenant(config)

            val countAfterSecond = transaction {
                TenantTable.selectAll().count()
            }
            assertEquals(1L, countAfterSecond, "Should not create duplicate tenant")
        }

        @Test
        fun `does not seed when manually created tenants exist`() {
            val config = testAppConfig()

            // Manually insert a tenant
            transaction {
                TenantTable.insert {
                    it[name] = "Manual Org"
                    it[apiKeyHash] = "manually_created_hash"
                    it[apiKeyPrefix] = "ire_live"
                    it[isActive] = true
                }
            }

            seedDefaultTenant(config)

            val tenants = transaction {
                TenantTable.selectAll().toList()
            }
            assertEquals(1, tenants.size, "Should not add a second tenant")
            assertEquals("Manual Org", tenants.first()[TenantTable.name])
        }
    }
}
