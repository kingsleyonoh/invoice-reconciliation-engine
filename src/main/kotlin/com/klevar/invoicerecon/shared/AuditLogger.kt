package com.klevar.invoicerecon.shared

import java.util.UUID

import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.insert
import org.jetbrains.exposed.sql.kotlin.datetime.timestampWithTimeZone

import com.klevar.invoicerecon.shared.jsonbText

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant

import org.slf4j.LoggerFactory

/**
 * Exposed table definition for the audit_log table.
 *
 * Append-only: only INSERT operations are permitted. No UPDATE or DELETE.
 * The actual database table will be created by Flyway migration V009.
 * This object is used by Exposed DSL for type-safe queries and inserts.
 */
object AuditLogTable : Table("audit_log") {
    val id: Column<UUID> = uuid("id").autoGenerate()
    val tenantId: Column<UUID> = uuid("tenant_id")
    val entityType: Column<String> = varchar("entity_type", 50)
    val entityId: Column<UUID> = uuid("entity_id")
    val action: Column<String> = varchar("action", 50)
    val actor: Column<String?> = varchar("actor", 255).nullable()
    val oldValues: Column<String?> = jsonbText("old_values").nullable()
    val newValues: Column<String?> = jsonbText("new_values").nullable()
    val metadata: Column<String?> = jsonbText("metadata").nullable()
    val createdAt = timestampWithTimeZone("created_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }

    override val primaryKey = PrimaryKey(id)
}

/**
 * Append-only audit log writer.
 *
 * Writes to the audit_log table. Only INSERT operations — no UPDATE or DELETE.
 * Must be called within an Exposed transaction block (regular or suspended).
 *
 * Usage:
 *   transaction {
 *       AuditLogger.logAction(
 *           tenantId = tenantId,
 *           entityType = "invoice",
 *           entityId = invoiceId,
 *           action = "status_changed",
 *           actor = "user-123",
 *           oldValues = """{"status": "pending"}""",
 *           newValues = """{"status": "approved"}""",
 *       )
 *   }
 */
object AuditLogger {

    private val logger = LoggerFactory.getLogger(AuditLogger::class.java)

    /**
     * Inserts an append-only audit log entry.
     *
     * Must be called within an Exposed transaction scope.
     *
     * @param tenantId The tenant this entry belongs to
     * @param entityType The type of entity (e.g., "invoice", "vendor", "purchase_order")
     * @param entityId The UUID of the entity
     * @param action The action performed (e.g., "created", "updated", "approved")
     * @param actor The actor who performed the action (e.g., user ID, "system")
     * @param oldValues JSON string of the previous values (nullable)
     * @param newValues JSON string of the new values (nullable)
     * @param metadata Additional JSON metadata (nullable)
     */
    fun logAction(
        tenantId: UUID,
        entityType: String,
        entityId: UUID,
        action: String,
        actor: String? = null,
        oldValues: String? = null,
        newValues: String? = null,
        metadata: String? = null,
    ) {
        AuditLogTable.insert {
            it[AuditLogTable.tenantId] = tenantId
            it[AuditLogTable.entityType] = entityType
            it[AuditLogTable.entityId] = entityId
            it[AuditLogTable.action] = action
            it[AuditLogTable.actor] = actor
            it[AuditLogTable.oldValues] = oldValues
            it[AuditLogTable.newValues] = newValues
            it[AuditLogTable.metadata] = metadata
        }

        logger.debug(
            "Audit: tenant={} entity={}:{} action={} actor={}",
            tenantId, entityType, entityId, action, actor
        )
    }
}
