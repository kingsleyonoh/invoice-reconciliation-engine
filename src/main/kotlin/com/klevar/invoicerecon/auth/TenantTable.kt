package com.klevar.invoicerecon.auth

import java.util.UUID

import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.kotlin.datetime.timestampWithTimeZone

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

import com.klevar.invoicerecon.shared.jsonbText

/**
 * Exposed table definition for the tenants table.
 *
 * System table — no tenant_id column (self-referencing).
 * Maps to the tenants table created by Flyway V001.
 */
object TenantTable : Table("tenants") {
    val id: Column<UUID> = uuid("id").autoGenerate()
    val name: Column<String> = varchar("name", 255)
    val apiKeyHash: Column<String> = varchar("api_key_hash", 255).uniqueIndex()
    val apiKeyPrefix: Column<String> = varchar("api_key_prefix", 12)
    val isActive: Column<Boolean> = bool("is_active").default(true)
    val settings: Column<String> = jsonbText("settings").default("{}")
    val createdAt = timestampWithTimeZone("created_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }
    val updatedAt = timestampWithTimeZone("updated_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }

    override val primaryKey = PrimaryKey(id)
}

/**
 * Tenant data class used for in-memory representation.
 */
data class Tenant(
    val id: UUID,
    val name: String,
    val apiKeyPrefix: String,
    val isActive: Boolean,
    val settings: String,
)

/**
 * Serializable request/response DTOs for tenant API endpoints.
 */
@Serializable
data class TenantRegisterRequest(
    val name: String,
)

@Serializable
data class TenantRegisterResponse(
    val id: String,
    val name: String,
    val apiKey: String,
)

@Serializable
data class TenantProfileResponse(
    val id: String,
    val name: String,
    val apiKeyPrefix: String,
    val isActive: Boolean,
    val settings: kotlinx.serialization.json.JsonElement? = null,
    val createdAt: String,
)

@Serializable
data class TenantSettingsRequest(
    val settings: JsonObject,
)

@Serializable
data class TenantSettingsResponse(
    val id: String,
    val settings: kotlinx.serialization.json.JsonElement,
    val updatedAt: String,
)
