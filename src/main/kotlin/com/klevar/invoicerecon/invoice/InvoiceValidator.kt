package com.klevar.invoicerecon.invoice

import java.math.BigDecimal
import java.util.UUID

import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json

import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll

/**
 * Validation logic for invoice creation: amount validation, line total
 * calculation, duplicate detection, and metadata construction.
 *
 * Extracted from InvoiceService to keep file sizes under 300 lines.
 * All functions that require a transaction context must be called
 * within a newSuspendedTransaction block.
 */
object InvoiceValidator {

    /**
     * Validates that subtotal + taxAmount == totalAmount within 1 cent tolerance.
     * Returns true if there is a 1-cent rounding mismatch (for flagging).
     *
     * @throws IllegalArgumentException if the difference exceeds 1 cent
     */
    fun validateTotalAmount(request: CreateInvoiceRequest): Boolean {
        val expectedTotal = request.subtotal + request.taxAmount
        val totalDiff = kotlin.math.abs(expectedTotal - request.totalAmount)
        require(totalDiff <= 1) {
            "Total amount (${request.totalAmount}) does not match " +
                "subtotal (${request.subtotal}) + tax (${request.taxAmount}) = $expectedTotal"
        }
        return totalDiff == 1L
    }

    /**
     * Calculates line totals and validates any provided lineTotal values.
     * Returns pairs of (line, calculatedTotal) for insertion.
     *
     * @throws IllegalArgumentException if a provided lineTotal differs from
     *   qty * unitPrice by more than 1 cent
     */
    fun calculateAndValidateLines(
        lines: List<InvoiceLineRequest>,
    ): List<Pair<InvoiceLineRequest, Long>> {
        return lines.map { line ->
            val qty = BigDecimal(line.quantity)
            val calculatedLineTotal = qty.multiply(BigDecimal(line.unitPrice)).toLong()

            if (line.lineTotal != null) {
                val lineDiff = kotlin.math.abs(calculatedLineTotal - line.lineTotal)
                require(lineDiff <= 1) {
                    "Line ${line.lineNumber}: line_total (${line.lineTotal}) does not match " +
                        "quantity (${line.quantity}) * unit_price (${line.unitPrice}) = $calculatedLineTotal"
                }
            }

            line to calculatedLineTotal
        }
    }

    /**
     * Finds an exact duplicate invoice (same tenant + vendor + invoice_number).
     * Must be called within a transaction context.
     *
     * @return The existing invoice ID as a string, or null if no duplicate
     */
    fun findExactDuplicate(tenantId: UUID, vendorId: UUID, invoiceNumber: String): String? {
        val existing = InvoiceTable.selectAll()
            .where {
                (InvoiceTable.tenantId eq tenantId) and
                    (InvoiceTable.vendorId eq vendorId) and
                    (InvoiceTable.invoiceNumber eq invoiceNumber.trim())
            }
            .singleOrNull()

        return existing?.let { it[InvoiceTable.id].toString() }
    }

    /**
     * Checks for a potential duplicate: same vendor + total_amount + invoice_date
     * within a 7-day window. Must be called within a transaction context.
     *
     * @return The existing invoice ID as a warning string, or null
     */
    fun checkPotentialDuplicate(
        tenantId: UUID,
        vendorId: UUID,
        totalAmount: Long,
        invoiceDate: LocalDate,
    ): String? {
        val windowStart = LocalDate.fromEpochDays(invoiceDate.toEpochDays() - 7)
        val windowEnd = LocalDate.fromEpochDays(invoiceDate.toEpochDays() + 7)

        val match = InvoiceTable.selectAll()
            .where {
                (InvoiceTable.tenantId eq tenantId) and
                    (InvoiceTable.vendorId eq vendorId) and
                    (InvoiceTable.totalAmount eq totalAmount) and
                    (InvoiceTable.invoiceDate greaterEq windowStart) and
                    (InvoiceTable.invoiceDate lessEq windowEnd)
            }
            .firstOrNull()

        return match?.let { it[InvoiceTable.id].toString() }
    }

    /**
     * Builds metadata JSON string, injecting tax_mismatch flag if needed.
     */
    fun buildMetadata(requestMetadata: String?, hasTaxMismatch: Boolean): String {
        if (!hasTaxMismatch) return requestMetadata ?: "{}"

        return try {
            val base = if (requestMetadata.isNullOrBlank()) "{}" else requestMetadata
            val element = Json.parseToJsonElement(base)
            val obj = element as kotlinx.serialization.json.JsonObject
            val parsed = obj.toMutableMap()
            parsed["tax_mismatch"] = kotlinx.serialization.json.JsonPrimitive(true)
            Json.encodeToString(
                kotlinx.serialization.json.JsonObject.serializer(),
                kotlinx.serialization.json.JsonObject(parsed),
            )
        } catch (e: Exception) {
            """{"tax_mismatch": true}"""
        }
    }
}
