package com.klevar.invoicerecon.vendor

import java.util.UUID

import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.kotlin.datetime.timestampWithTimeZone

import com.klevar.invoicerecon.shared.jsonbText

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Exposed table definition for the vendors table.
 *
 * Maps to the vendors table created by Flyway V002.
 * FK constraint on tenant_id -> tenants(id) is managed by the migration.
 * Indexes: tenant, tenant_code (partial), tenant_name_trgm (gin, V010).
 */
object VendorTable : Table("vendors") {
    val id: Column<UUID> = uuid("id").autoGenerate()
    val tenantId: Column<UUID> = uuid("tenant_id")
    val name: Column<String> = varchar("name", 255)
    val code: Column<String?> = varchar("code", 50).nullable()
    val taxId: Column<String?> = varchar("tax_id", 50).nullable()
    val defaultCurrency: Column<String> = varchar("default_currency", 3).default("EUR")
    val paymentTermsDays: Column<Int> = integer("payment_terms_days").default(30)
    val metadata: Column<String> = jsonbText("metadata").default("{}")
    val isActive: Column<Boolean> = bool("is_active").default(true)
    val createdAt = timestampWithTimeZone("created_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }
    val updatedAt = timestampWithTimeZone("updated_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }

    override val primaryKey = PrimaryKey(id)
}

/**
 * Vendor domain data class used for in-memory representation and API responses.
 */
@Serializable
data class Vendor(
    val id: String,
    @SerialName("tenant_id") val tenantId: String,
    val name: String,
    val code: String? = null,
    @SerialName("tax_id") val taxId: String? = null,
    @SerialName("default_currency") val defaultCurrency: String = "EUR",
    @SerialName("payment_terms_days") val paymentTermsDays: Int = 30,
    val metadata: String = "{}",
    @SerialName("is_active") val isActive: Boolean = true,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

/**
 * Request DTO for creating a vendor.
 */
@Serializable
data class CreateVendorRequest(
    val name: String,
    val code: String? = null,
    @SerialName("tax_id") val taxId: String? = null,
    @SerialName("default_currency") val defaultCurrency: String? = null,
    @SerialName("payment_terms_days") val paymentTermsDays: Int? = null,
    val metadata: String? = null,
)

/**
 * Request DTO for updating a vendor.
 * All fields are optional — only specified fields are updated.
 */
@Serializable
data class UpdateVendorRequest(
    val name: String? = null,
    val code: String? = null,
    @SerialName("tax_id") val taxId: String? = null,
    @SerialName("default_currency") val defaultCurrency: String? = null,
    @SerialName("payment_terms_days") val paymentTermsDays: Int? = null,
    val metadata: String? = null,
    @SerialName("is_active") val isActive: Boolean? = null,
)
