package com.klevar.invoicerecon.shared

import java.util.UUID

import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.transaction
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

import com.klevar.invoicerecon.helpers.DatabaseTest

/**
 * Tests for AuditLogger — append-only audit log writer using Testcontainers PostgreSQL.
 * Verifies insert, field storage, auto-timestamps, and multi-entry queries.
 */
class AuditLoggerTest : DatabaseTest() {

    @BeforeEach
    fun setup() {
        ensureDatabase()
        transaction {
            SchemaUtils.create(AuditLogTable)
        }
    }

    private val testTenantId = UUID.randomUUID()
    private val testEntityId = UUID.randomUUID()

    @Nested
    inner class InsertAuditEntry {

        @Test
        fun `inserts audit entry with all fields`() {
            transaction {
                AuditLogger.logAction(
                    tenantId = testTenantId,
                    entityType = "invoice",
                    entityId = testEntityId,
                    action = "created",
                    actor = "system",
                    oldValues = """{"status": "draft"}""",
                    newValues = """{"status": "pending"}""",
                    metadata = """{"source": "api"}""",
                )
            }

            val rows = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq testEntityId }
                    .toList()
            }
            assertEquals(1, rows.size)

            val row = rows.first()
            assertEquals(testTenantId, row[AuditLogTable.tenantId])
            assertEquals("invoice", row[AuditLogTable.entityType])
            assertEquals(testEntityId, row[AuditLogTable.entityId])
            assertEquals("created", row[AuditLogTable.action])
            assertEquals("system", row[AuditLogTable.actor])
            assertEquals("""{"status": "draft"}""", row[AuditLogTable.oldValues])
            assertEquals("""{"status": "pending"}""", row[AuditLogTable.newValues])
            assertEquals("""{"source": "api"}""", row[AuditLogTable.metadata])
        }

        @Test
        fun `inserts audit entry with nullable fields as null`() {
            transaction {
                AuditLogger.logAction(
                    tenantId = testTenantId,
                    entityType = "vendor",
                    entityId = testEntityId,
                    action = "deleted",
                    actor = null,
                    oldValues = null,
                    newValues = null,
                    metadata = null,
                )
            }

            val rows = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq testEntityId }
                    .toList()
            }
            assertEquals(1, rows.size)

            val row = rows.first()
            assertEquals("vendor", row[AuditLogTable.entityType])
            assertEquals("deleted", row[AuditLogTable.action])
            assertEquals(null, row[AuditLogTable.actor])
            assertEquals(null, row[AuditLogTable.oldValues])
            assertEquals(null, row[AuditLogTable.newValues])
            assertEquals(null, row[AuditLogTable.metadata])
        }
    }

    @Nested
    inner class CreatedAtAutoPopulated {

        @Test
        fun `created_at is auto-populated`() {
            transaction {
                AuditLogger.logAction(
                    tenantId = testTenantId,
                    entityType = "invoice",
                    entityId = testEntityId,
                    action = "updated",
                )
            }

            val rows = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq testEntityId }
                    .toList()
            }
            assertEquals(1, rows.size)
            assertNotNull(rows.first()[AuditLogTable.createdAt])
        }
    }

    @Nested
    inner class MultipleEntries {

        @Test
        fun `multiple entries for same entity are preserved`() {
            transaction {
                AuditLogger.logAction(
                    tenantId = testTenantId,
                    entityType = "invoice",
                    entityId = testEntityId,
                    action = "created",
                    actor = "user-1",
                )
                AuditLogger.logAction(
                    tenantId = testTenantId,
                    entityType = "invoice",
                    entityId = testEntityId,
                    action = "updated",
                    actor = "user-2",
                )
                AuditLogger.logAction(
                    tenantId = testTenantId,
                    entityType = "invoice",
                    entityId = testEntityId,
                    action = "approved",
                    actor = "user-3",
                )
            }

            val rows = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq testEntityId }
                    .toList()
            }
            assertEquals(3, rows.size)

            val actions = rows.map { it[AuditLogTable.action] }
            assertTrue(actions.contains("created"))
            assertTrue(actions.contains("updated"))
            assertTrue(actions.contains("approved"))
        }
    }

    @Nested
    inner class QueryByEntity {

        @Test
        fun `query entries by entity type and id`() {
            val otherEntityId = UUID.randomUUID()

            transaction {
                AuditLogger.logAction(
                    tenantId = testTenantId,
                    entityType = "invoice",
                    entityId = testEntityId,
                    action = "created",
                )
                AuditLogger.logAction(
                    tenantId = testTenantId,
                    entityType = "vendor",
                    entityId = otherEntityId,
                    action = "created",
                )
            }

            val invoiceEntries = transaction {
                AuditLogTable.selectAll()
                    .where {
                        (AuditLogTable.entityType eq "invoice") and
                            (AuditLogTable.entityId eq testEntityId)
                    }
                    .toList()
            }
            assertEquals(1, invoiceEntries.size)
            assertEquals("invoice", invoiceEntries.first()[AuditLogTable.entityType])
        }
    }

    @Nested
    inner class TenantIsolation {

        @Test
        fun `audit entries are scoped by tenant_id`() {
            val otherTenantId = UUID.randomUUID()
            val sharedEntityId = UUID.randomUUID()

            transaction {
                AuditLogger.logAction(
                    tenantId = testTenantId,
                    entityType = "invoice",
                    entityId = sharedEntityId,
                    action = "created",
                    actor = "tenant-a",
                )
                AuditLogger.logAction(
                    tenantId = otherTenantId,
                    entityType = "invoice",
                    entityId = sharedEntityId,
                    action = "created",
                    actor = "tenant-b",
                )
            }

            val tenantAEntries = transaction {
                AuditLogTable.selectAll()
                    .where {
                        (AuditLogTable.tenantId eq testTenantId) and
                            (AuditLogTable.entityId eq sharedEntityId)
                    }
                    .toList()
            }
            assertEquals(1, tenantAEntries.size)
            assertEquals("tenant-a", tenantAEntries.first()[AuditLogTable.actor])
        }
    }

    @Nested
    inner class IdAutoGenerated {

        @Test
        fun `each entry gets a unique id`() {
            transaction {
                AuditLogger.logAction(
                    tenantId = testTenantId,
                    entityType = "invoice",
                    entityId = testEntityId,
                    action = "first",
                )
                AuditLogger.logAction(
                    tenantId = testTenantId,
                    entityType = "invoice",
                    entityId = testEntityId,
                    action = "second",
                )
            }

            val rows = transaction {
                AuditLogTable.selectAll()
                    .where { AuditLogTable.entityId eq testEntityId }
                    .toList()
            }
            assertEquals(2, rows.size)
            val ids = rows.map { it[AuditLogTable.id] }
            assertEquals(2, ids.toSet().size, "IDs should be unique")
        }
    }
}
