package com.klevar.invoicerecon.invoice

import java.math.BigDecimal
import java.util.UUID

import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.ResultRow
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
 * Exposed table definition for the invoices table.
 *
 * Maps to the invoices table created by Flyway V005.
 * FK constraints on tenant_id -> tenants(id) and vendor_id -> vendors(id)
 * are managed by the Flyway migration, not by Exposed.
 * UNIQUE constraint on (tenant_id, vendor_id, invoice_number).
 */
object InvoiceTable : Table("invoices") {
    val id: Column<UUID> = uuid("id").autoGenerate()
    val tenantId: Column<UUID> = uuid("tenant_id")
    val vendorId: Column<UUID> = uuid("vendor_id")
    val invoiceNumber: Column<String> = varchar("invoice_number", 100)
    val status: Column<String> = varchar("status", 20).default("pending")
    val invoiceDate: Column<LocalDate> = date("invoice_date")
    val dueDate: Column<LocalDate?> = date("due_date").nullable()
    val currency: Column<String> = varchar("currency", 3).default("EUR")
    val subtotal: Column<Long> = long("subtotal")
    val taxAmount: Column<Long> = long("tax_amount").default(0L)
    val totalAmount: Column<Long> = long("total_amount")
    val poReference: Column<String?> = varchar("po_reference", 100).nullable()
    val sourceType: Column<String> = varchar("source", 20).default("api")
    val matchConfidence: Column<BigDecimal?> = decimal("match_confidence", 4, 3).nullable()
    val rawPayload: Column<String?> = jsonbText("raw_payload").nullable()
    val metadata: Column<String> = jsonbText("metadata").default("{}")
    val createdAt = timestampWithTimeZone("created_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }
    val updatedAt = timestampWithTimeZone("updated_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }

    override val primaryKey = PrimaryKey(id)
}

/**
 * Exposed table definition for the invoice_lines table.
 *
 * Maps to the invoice_lines table created by Flyway V005.
 * FK on invoice_id -> invoices(id) ON DELETE CASCADE.
 * UNIQUE constraint on (tenant_id, invoice_id, line_number).
 */
object InvoiceLineTable : Table("invoice_lines") {
    val id: Column<UUID> = uuid("id").autoGenerate()
    val tenantId: Column<UUID> = uuid("tenant_id")
    val invoiceId: Column<UUID> = uuid("invoice_id")
    val lineNumber: Column<Int> = integer("line_number")
    val itemCode: Column<String?> = varchar("item_code", 100).nullable()
    val description: Column<String> = varchar("description", 500)
    val quantity: Column<BigDecimal> = decimal("quantity", 12, 4)
    val unitPrice: Column<Long> = long("unit_price")
    val lineTotal: Column<Long> = long("line_total")
    val poLineReference: Column<String?> = varchar("po_line_reference", 100).nullable()
    val createdAt = timestampWithTimeZone("created_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }
    val updatedAt = timestampWithTimeZone("updated_at")
        .clientDefault { Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC) }

    override val primaryKey = PrimaryKey(id)
}

/** Valid invoice statuses matching the CHECK constraint in V005. */
object InvoiceStatus {
    const val PENDING = "pending"
    const val PROCESSING = "processing"
    const val MATCHED = "matched"
    const val PARTIAL_MATCH = "partial_match"
    const val UNMATCHED = "unmatched"
    const val APPROVED = "approved"
    const val REJECTED = "rejected"
    const val PAID = "paid"

    val ALL = setOf(
        PENDING, PROCESSING, MATCHED, PARTIAL_MATCH,
        UNMATCHED, APPROVED, REJECTED, PAID,
    )

    /** Valid status transitions: source -> set of allowed targets. */
    val VALID_TRANSITIONS: Map<String, Set<String>> = mapOf(
        PENDING to setOf(PROCESSING),
        PROCESSING to setOf(MATCHED, PARTIAL_MATCH, UNMATCHED),
        MATCHED to setOf(APPROVED, REJECTED),
        PARTIAL_MATCH to setOf(APPROVED, REJECTED, PROCESSING),
        UNMATCHED to setOf(PROCESSING, REJECTED),
        APPROVED to setOf(PAID),
        REJECTED to emptySet(),
        PAID to emptySet(),
    )

    fun isValidTransition(current: String, target: String): Boolean {
        return VALID_TRANSITIONS[current]?.contains(target) == true
    }
}

/** Valid invoice sources matching the CHECK constraint in V005. */
object InvoiceSource {
    const val API = "api"
    const val CSV = "csv"
    const val QUICKBOOKS = "quickbooks"
    const val XERO = "xero"
    const val WEBHOOK = "webhook"

    val ALL = setOf(API, CSV, QUICKBOOKS, XERO, WEBHOOK)
}

/** Invoice domain data class with nested lines for API responses. */
@Serializable
data class Invoice(
    val id: String,
    @SerialName("tenant_id") val tenantId: String,
    @SerialName("vendor_id") val vendorId: String,
    @SerialName("invoice_number") val invoiceNumber: String,
    val status: String,
    @SerialName("invoice_date") val invoiceDate: String,
    @SerialName("due_date") val dueDate: String? = null,
    val currency: String = "EUR",
    val subtotal: Long,
    @SerialName("tax_amount") val taxAmount: Long,
    @SerialName("total_amount") val totalAmount: Long,
    @SerialName("po_reference") val poReference: String? = null,
    val source: String = "api",
    @SerialName("match_confidence") val matchConfidence: String? = null,
    val metadata: String? = "{}",
    val lines: List<InvoiceLine> = emptyList(),
    @SerialName("potential_duplicate") val potentialDuplicate: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

/** Invoice line domain data class for API responses. */
@Serializable
data class InvoiceLine(
    val id: String,
    @SerialName("tenant_id") val tenantId: String,
    @SerialName("invoice_id") val invoiceId: String,
    @SerialName("line_number") val lineNumber: Int,
    @SerialName("item_code") val itemCode: String? = null,
    val description: String,
    val quantity: String,
    @SerialName("unit_price") val unitPrice: Long,
    @SerialName("line_total") val lineTotal: Long,
    @SerialName("po_line_reference") val poLineReference: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

/** Request DTO for creating an invoice with lines. */
@Serializable
data class CreateInvoiceRequest(
    @SerialName("vendor_id") val vendorId: String,
    @SerialName("invoice_number") val invoiceNumber: String,
    @SerialName("invoice_date") val invoiceDate: String,
    @SerialName("due_date") val dueDate: String? = null,
    val currency: String? = null,
    val subtotal: Long,
    @SerialName("tax_amount") val taxAmount: Long = 0L,
    @SerialName("total_amount") val totalAmount: Long,
    @SerialName("po_reference") val poReference: String? = null,
    val source: String? = null,
    @SerialName("raw_payload") val rawPayload: String? = null,
    val metadata: String? = null,
    val lines: List<InvoiceLineRequest> = emptyList(),
)

/** Request DTO for a single invoice line within CreateInvoiceRequest. */
@Serializable
data class InvoiceLineRequest(
    @SerialName("line_number") val lineNumber: Int,
    @SerialName("item_code") val itemCode: String? = null,
    val description: String,
    val quantity: String,
    @SerialName("unit_price") val unitPrice: Long,
    @SerialName("line_total") val lineTotal: Long? = null,
    @SerialName("po_line_reference") val poLineReference: String? = null,
)

/** Request DTO for updating invoice status. */
@Serializable
data class UpdateInvoiceStatusRequest(
    val status: String,
)

/** Exception for duplicate invoice detection, carries the existing ID. */
class DuplicateInvoiceException(
    val existingInvoiceId: String,
    message: String = "Duplicate invoice",
) : RuntimeException(message)

/** Maps ResultRow to Invoice, optionally with lines. */
internal fun ResultRow.toInvoice(
    lines: List<InvoiceLine> = emptyList(),
    potentialDuplicate: String? = null,
): Invoice = Invoice(
    id = this[InvoiceTable.id].toString(),
    tenantId = this[InvoiceTable.tenantId].toString(),
    vendorId = this[InvoiceTable.vendorId].toString(),
    invoiceNumber = this[InvoiceTable.invoiceNumber],
    status = this[InvoiceTable.status],
    invoiceDate = this[InvoiceTable.invoiceDate].toString(),
    dueDate = this[InvoiceTable.dueDate]?.toString(),
    currency = this[InvoiceTable.currency],
    subtotal = this[InvoiceTable.subtotal],
    taxAmount = this[InvoiceTable.taxAmount],
    totalAmount = this[InvoiceTable.totalAmount],
    poReference = this[InvoiceTable.poReference],
    source = this[InvoiceTable.sourceType],
    matchConfidence = this[InvoiceTable.matchConfidence]?.toPlainString(),
    metadata = this[InvoiceTable.metadata],
    lines = lines,
    potentialDuplicate = potentialDuplicate,
    createdAt = this[InvoiceTable.createdAt].toInstant().toString(),
    updatedAt = this[InvoiceTable.updatedAt].toInstant().toString(),
)

/** Maps ResultRow to InvoiceLine. */
internal fun ResultRow.toInvoiceLine(): InvoiceLine = InvoiceLine(
    id = this[InvoiceLineTable.id].toString(),
    tenantId = this[InvoiceLineTable.tenantId].toString(),
    invoiceId = this[InvoiceLineTable.invoiceId].toString(),
    lineNumber = this[InvoiceLineTable.lineNumber],
    itemCode = this[InvoiceLineTable.itemCode],
    description = this[InvoiceLineTable.description],
    quantity = this[InvoiceLineTable.quantity].toPlainString(),
    unitPrice = this[InvoiceLineTable.unitPrice],
    lineTotal = this[InvoiceLineTable.lineTotal],
    poLineReference = this[InvoiceLineTable.poLineReference],
    createdAt = this[InvoiceLineTable.createdAt].toInstant().toString(),
    updatedAt = this[InvoiceLineTable.updatedAt].toInstant().toString(),
)
