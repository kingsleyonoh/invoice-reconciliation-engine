package com.klevar.invoicerecon.receipt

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
 * Exposed table definition for the goods_receipts table.
 *
 * Maps to the goods_receipts table created by Flyway V004.
 * FK constraints on tenant_id -> tenants(id) and purchase_order_id -> purchase_orders(id)
 * are managed by the Flyway migration, not by Exposed.
 * UNIQUE (tenant_id, receipt_number) enforced at DB level.
 */
object GoodsReceiptTable : Table("goods_receipts") {
    val id: Column<UUID> = uuid("id").autoGenerate()
    val tenantId: Column<UUID> = uuid("tenant_id")
    val purchaseOrderId: Column<UUID> = uuid("purchase_order_id")
    val receiptNumber: Column<String> = varchar("receipt_number", 100)
    val receivedDate: Column<LocalDate> = date("received_date")
    val receivedBy: Column<String?> = varchar("received_by", 255).nullable()
    val notes: Column<String?> = text("notes").nullable()
    val metadata: Column<String> = jsonbText("metadata").default("{}")
    val createdAt = timestampWithTimeZone("created_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }
    val updatedAt = timestampWithTimeZone("updated_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }

    override val primaryKey = PrimaryKey(id)
}

/**
 * Exposed table definition for the goods_receipt_lines table.
 *
 * Maps to the goods_receipt_lines table created by Flyway V004.
 * FK on goods_receipt_id -> goods_receipts(id) ON DELETE CASCADE.
 * FK on po_line_id -> purchase_order_lines(id).
 */
object GoodsReceiptLineTable : Table("goods_receipt_lines") {
    val id: Column<UUID> = uuid("id").autoGenerate()
    val tenantId: Column<UUID> = uuid("tenant_id")
    val goodsReceiptId: Column<UUID> = uuid("goods_receipt_id")
    val poLineId: Column<UUID> = uuid("po_line_id")
    val quantity: Column<BigDecimal> = decimal("quantity", 12, 4)
    val notes: Column<String?> = text("notes").nullable()
    val createdAt = timestampWithTimeZone("created_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }
    val updatedAt = timestampWithTimeZone("updated_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }

    override val primaryKey = PrimaryKey(id)
}

/**
 * Goods receipt domain data class with nested lines for API responses.
 */
@Serializable
data class GoodsReceipt(
    val id: String,
    @SerialName("tenant_id") val tenantId: String,
    @SerialName("purchase_order_id") val purchaseOrderId: String,
    @SerialName("receipt_number") val receiptNumber: String,
    @SerialName("received_date") val receivedDate: String,
    @SerialName("received_by") val receivedBy: String? = null,
    val notes: String? = null,
    val metadata: String = "{}",
    val lines: List<GoodsReceiptLine> = emptyList(),
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

/**
 * Goods receipt line domain data class for API responses.
 */
@Serializable
data class GoodsReceiptLine(
    val id: String,
    @SerialName("tenant_id") val tenantId: String,
    @SerialName("goods_receipt_id") val goodsReceiptId: String,
    @SerialName("po_line_id") val poLineId: String,
    val quantity: String,
    val notes: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

/**
 * Request DTO for creating a goods receipt with lines.
 */
@Serializable
data class CreateGoodsReceiptRequest(
    @SerialName("purchase_order_id") val purchaseOrderId: String,
    @SerialName("receipt_number") val receiptNumber: String,
    @SerialName("received_date") val receivedDate: String,
    @SerialName("received_by") val receivedBy: String? = null,
    val notes: String? = null,
    val metadata: String? = null,
    val lines: List<GoodsReceiptLineRequest> = emptyList(),
)

/**
 * Request DTO for a single receipt line within CreateGoodsReceiptRequest.
 */
@Serializable
data class GoodsReceiptLineRequest(
    @SerialName("po_line_id") val poLineId: String,
    val quantity: String,
    val notes: String? = null,
)
