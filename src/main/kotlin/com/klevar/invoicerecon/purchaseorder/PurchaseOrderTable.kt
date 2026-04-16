package com.klevar.invoicerecon.purchaseorder

import java.math.BigDecimal
import java.util.UUID

import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.kotlin.datetime.date
import org.jetbrains.exposed.sql.kotlin.datetime.timestampWithTimeZone

import com.klevar.invoicerecon.shared.jsonbText

import kotlinx.datetime.Clock
import kotlinx.datetime.LocalDate
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Exposed table definition for the purchase_orders table.
 *
 * Maps to the purchase_orders table created by Flyway V003.
 * FK constraints on tenant_id -> tenants(id) and vendor_id -> vendors(id)
 * are managed by the Flyway migration, not by Exposed.
 */
object PurchaseOrderTable : Table("purchase_orders") {
    val id: Column<UUID> = uuid("id").autoGenerate()
    val tenantId: Column<UUID> = uuid("tenant_id")
    val vendorId: Column<UUID> = uuid("vendor_id")
    val poNumber: Column<String> = varchar("po_number", 100)
    val status: Column<String> = varchar("status", 20).default("open")
    val issuedDate: Column<LocalDate> = date("issued_date")
    val expectedDate: Column<LocalDate?> = date("expected_date").nullable()
    val currency: Column<String> = varchar("currency", 3).default("EUR")
    val totalAmount: Column<Long> = long("total_amount")
    val notes: Column<String?> = text("notes").nullable()
    val metadata: Column<String> = jsonbText("metadata").default("{}")
    val createdAt = timestampWithTimeZone("created_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }
    val updatedAt = timestampWithTimeZone("updated_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }

    override val primaryKey = PrimaryKey(id)
}

/**
 * Exposed table definition for the purchase_order_lines table.
 *
 * Maps to the purchase_order_lines table created by Flyway V003.
 * FK on purchase_order_id -> purchase_orders(id) ON DELETE CASCADE.
 */
object PurchaseOrderLineTable : Table("purchase_order_lines") {
    val id: Column<UUID> = uuid("id").autoGenerate()
    val tenantId: Column<UUID> = uuid("tenant_id")
    val purchaseOrderId: Column<UUID> = uuid("purchase_order_id")
    val lineNumber: Column<Int> = integer("line_number")
    val itemCode: Column<String?> = varchar("item_code", 100).nullable()
    val description: Column<String> = varchar("description", 500)
    val quantity: Column<BigDecimal> = decimal("quantity", 12, 4)
    val unitPrice: Column<Long> = long("unit_price")
    val lineTotal: Column<Long> = long("line_total")
    val receivedQty: Column<BigDecimal> = decimal("received_qty", 12, 4).default(BigDecimal.ZERO)
    val invoicedQty: Column<BigDecimal> = decimal("invoiced_qty", 12, 4).default(BigDecimal.ZERO)
    val createdAt = timestampWithTimeZone("created_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }
    val updatedAt = timestampWithTimeZone("updated_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }

    override val primaryKey = PrimaryKey(id)
}

/** Valid purchase order statuses. */
object PurchaseOrderStatus {
    const val OPEN = "open"
    const val PARTIALLY_RECEIVED = "partially_received"
    const val FULLY_RECEIVED = "fully_received"
    const val CLOSED = "closed"
    const val CANCELLED = "cancelled"

    val ALL = setOf(OPEN, PARTIALLY_RECEIVED, FULLY_RECEIVED, CLOSED, CANCELLED)

    /** Valid status transitions: source -> set of allowed targets. */
    val VALID_TRANSITIONS: Map<String, Set<String>> = mapOf(
        OPEN to setOf(PARTIALLY_RECEIVED, CANCELLED),
        PARTIALLY_RECEIVED to setOf(FULLY_RECEIVED, CLOSED),
        FULLY_RECEIVED to setOf(CLOSED),
        CLOSED to emptySet(),
        CANCELLED to emptySet(),
    )

    /** Returns true if transitioning from [current] to [target] is allowed. */
    fun isValidTransition(current: String, target: String): Boolean {
        return VALID_TRANSITIONS[current]?.contains(target) == true
    }
}

/**
 * Purchase order domain data class with nested lines for API responses.
 */
@Serializable
data class PurchaseOrder(
    val id: String,
    @SerialName("tenant_id") val tenantId: String,
    @SerialName("vendor_id") val vendorId: String,
    @SerialName("po_number") val poNumber: String,
    val status: String,
    @SerialName("issued_date") val issuedDate: String,
    @SerialName("expected_date") val expectedDate: String? = null,
    val currency: String = "EUR",
    @SerialName("total_amount") val totalAmount: Long,
    val notes: String? = null,
    val metadata: String = "{}",
    val lines: List<PurchaseOrderLine> = emptyList(),
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

/**
 * Purchase order line domain data class for API responses.
 */
@Serializable
data class PurchaseOrderLine(
    val id: String,
    @SerialName("tenant_id") val tenantId: String,
    @SerialName("purchase_order_id") val purchaseOrderId: String,
    @SerialName("line_number") val lineNumber: Int,
    @SerialName("item_code") val itemCode: String? = null,
    val description: String,
    val quantity: String,
    @SerialName("unit_price") val unitPrice: Long,
    @SerialName("line_total") val lineTotal: Long,
    @SerialName("received_qty") val receivedQty: String = "0.0000",
    @SerialName("invoiced_qty") val invoicedQty: String = "0.0000",
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

/**
 * Request DTO for creating a purchase order with lines.
 */
@Serializable
data class CreatePurchaseOrderRequest(
    @SerialName("vendor_id") val vendorId: String,
    @SerialName("po_number") val poNumber: String,
    @SerialName("issued_date") val issuedDate: String,
    @SerialName("expected_date") val expectedDate: String? = null,
    val currency: String? = null,
    @SerialName("total_amount") val totalAmount: Long? = null,
    val notes: String? = null,
    val metadata: String? = null,
    val lines: List<PurchaseOrderLineRequest> = emptyList(),
)

/**
 * Request DTO for a single PO line within CreatePurchaseOrderRequest.
 */
@Serializable
data class PurchaseOrderLineRequest(
    @SerialName("line_number") val lineNumber: Int,
    @SerialName("item_code") val itemCode: String? = null,
    val description: String,
    val quantity: String,
    @SerialName("unit_price") val unitPrice: Long,
)

/**
 * Request DTO for updating a purchase order header (not lines).
 */
@Serializable
data class UpdatePurchaseOrderRequest(
    val status: String? = null,
    @SerialName("expected_date") val expectedDate: String? = null,
    val notes: String? = null,
    val metadata: String? = null,
)
