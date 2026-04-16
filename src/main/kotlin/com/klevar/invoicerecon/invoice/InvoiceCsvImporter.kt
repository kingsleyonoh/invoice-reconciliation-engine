package com.klevar.invoicerecon.invoice

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.UUID

import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.purchaseorder.CsvImportException
import com.klevar.invoicerecon.purchaseorder.CsvImportResult
import com.klevar.invoicerecon.purchaseorder.CsvRowError
import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Result of a successful invoice CSV import.
 */
data class InvoiceCsvImportResult(
    val imported: Int,
    val invoices: List<Invoice>,
)

private val INVOICE_CSV_COLUMNS = listOf(
    "invoice_number", "vendor_code", "invoice_date", "due_date",
    "currency", "po_reference", "item_code", "description",
    "quantity", "unit_price", "tax_rate",
)

/**
 * Atomic CSV import for invoices.
 * Parses CSV, groups lines by invoice_number, validates all rows,
 * auto-calculates line_total/subtotal/tax/total, runs duplicate detection,
 * and rejects entire file if any row fails validation.
 */
class InvoiceCsvImporter(
    private val invoiceService: InvoiceService,
) {

    private val logger = LoggerFactory.getLogger(InvoiceCsvImporter::class.java)

    /**
     * Imports invoices from a CSV input stream.
     * Atomic: if any row fails validation, the entire file is rejected.
     *
     * @throws CsvImportException if any validation errors are found
     * @throws IllegalArgumentException if CSV is empty or has no data rows
     */
    suspend fun import(tenantId: UUID, inputStream: InputStream): InvoiceCsvImportResult {
        val rows = parseCsv(inputStream)

        if (rows.isEmpty()) {
            throw IllegalArgumentException("CSV file contains no data rows")
        }

        // Phase 1: Validate all rows
        val errors = mutableListOf<CsvRowError>()
        val vendorCodeCache = mutableMapOf<String, UUID?>()

        for ((index, row) in rows.withIndex()) {
            val rowNum = index + 2
            validateRow(tenantId, row, rowNum, errors, vendorCodeCache)
        }

        if (errors.isNotEmpty()) {
            throw CsvImportException(errors)
        }

        // Phase 2: Group by invoice_number and create invoices
        val groupedByInvoice = rows.groupBy { it["invoice_number"]!! }
        val createdInvoices = mutableListOf<Invoice>()

        for ((invoiceNumber, invoiceRows) in groupedByInvoice) {
            val firstRow = invoiceRows.first()
            val vendorCode = firstRow["vendor_code"]!!
            val vendorUuid = vendorCodeCache[vendorCode]!!

            val lines = invoiceRows.mapIndexed { idx, row ->
                val qty = BigDecimal(row["quantity"]!!.trim())
                    .setScale(4, RoundingMode.HALF_UP)
                val unitPrice = row["unit_price"]!!.trim().toLong()
                val lineTotal = qty.multiply(BigDecimal(unitPrice)).toLong()

                InvoiceLineRequest(
                    lineNumber = idx + 1,
                    itemCode = row["item_code"]?.takeIf { it.isNotBlank() },
                    description = row["description"]!!.trim(),
                    quantity = qty.toPlainString(),
                    unitPrice = unitPrice,
                    lineTotal = lineTotal,
                )
            }

            val subtotal = lines.sumOf { it.lineTotal ?: 0L }
            val taxRate = parseTaxRate(firstRow["tax_rate"])
            val taxAmount = BigDecimal(subtotal)
                .multiply(taxRate)
                .setScale(0, RoundingMode.HALF_UP)
                .toLong()
            val totalAmount = subtotal + taxAmount

            val poReference = firstRow["po_reference"]?.trim()?.takeIf { it.isNotBlank() }

            // If no PO reference, try extraction from descriptions
            val resolvedPoRef = poReference
                ?: InvoicePoExtractor.extractPoReference(lines.map { it.description })

            val request = CreateInvoiceRequest(
                vendorId = vendorUuid.toString(),
                invoiceNumber = invoiceNumber.trim(),
                invoiceDate = firstRow["invoice_date"]!!.trim(),
                dueDate = firstRow["due_date"]?.trim()?.takeIf { it.isNotBlank() },
                currency = firstRow["currency"]?.trim()?.takeIf { it.isNotBlank() },
                subtotal = subtotal,
                taxAmount = taxAmount,
                totalAmount = totalAmount,
                poReference = resolvedPoRef,
                source = InvoiceSource.CSV,
                lines = lines,
            )

            try {
                val invoice = invoiceService.create(tenantId, request)
                createdInvoices.add(invoice)
            } catch (e: DuplicateInvoiceException) {
                throw CsvImportException(
                    listOf(
                        CsvRowError(
                            row = 0,
                            field = "invoice_number",
                            message = "Duplicate invoice: $invoiceNumber (${e.existingInvoiceId})",
                        )
                    )
                )
            }
        }

        logger.info("Invoice CSV import: {} invoices for tenant {}", createdInvoices.size, tenantId)
        return InvoiceCsvImportResult(imported = createdInvoices.size, invoices = createdInvoices)
    }

    private fun parseCsv(inputStream: InputStream): List<Map<String, String>> {
        val reader = BufferedReader(InputStreamReader(inputStream))
        val lines = reader.readLines().map { it.trim() }.filter { it.isNotBlank() }

        if (lines.isEmpty()) {
            throw IllegalArgumentException("CSV file is empty")
        }

        val header = lines.first().split(",").map { it.trim().lowercase() }
        for (col in INVOICE_CSV_COLUMNS) {
            if (col !in header) {
                throw IllegalArgumentException("Missing required CSV column: $col")
            }
        }

        return lines.drop(1).map { line ->
            val values = line.split(",").map { it.trim() }
            header.zip(values).toMap()
        }
    }

    private suspend fun validateRow(
        tenantId: UUID,
        row: Map<String, String>,
        rowNum: Int,
        errors: MutableList<CsvRowError>,
        vendorCodeCache: MutableMap<String, UUID?>,
    ) {
        val invoiceNumber = row["invoice_number"]?.trim() ?: ""
        if (invoiceNumber.isBlank()) {
            errors.add(CsvRowError(rowNum, "invoice_number", "Invoice number is required"))
        }

        val vendorCode = row["vendor_code"]?.trim() ?: ""
        if (vendorCode.isBlank()) {
            errors.add(CsvRowError(rowNum, "vendor_code", "Vendor code is required"))
        } else if (vendorCode !in vendorCodeCache) {
            val vendor = newSuspendedTransaction {
                VendorTable.selectAll()
                    .where {
                        (VendorTable.tenantId eq tenantId) and
                            (VendorTable.code eq vendorCode)
                    }
                    .singleOrNull()
            }
            vendorCodeCache[vendorCode] = vendor?.get(VendorTable.id)
            if (vendor == null) {
                errors.add(CsvRowError(rowNum, "vendor_code", "Vendor '$vendorCode' not found"))
            }
        } else if (vendorCodeCache[vendorCode] == null) {
            errors.add(CsvRowError(rowNum, "vendor_code", "Vendor '$vendorCode' not found"))
        }

        val invoiceDate = row["invoice_date"]?.trim() ?: ""
        if (invoiceDate.isBlank()) {
            errors.add(CsvRowError(rowNum, "invoice_date", "Invoice date is required"))
        } else {
            try {
                kotlinx.datetime.LocalDate.parse(invoiceDate)
            } catch (_: Exception) {
                errors.add(CsvRowError(rowNum, "invoice_date", "Invalid date format: $invoiceDate"))
            }
        }

        val description = row["description"]?.trim() ?: ""
        if (description.isBlank()) {
            errors.add(CsvRowError(rowNum, "description", "Description is required"))
        }

        val quantity = row["quantity"]?.trim() ?: ""
        if (quantity.isBlank()) {
            errors.add(CsvRowError(rowNum, "quantity", "Quantity is required"))
        } else {
            try {
                BigDecimal(quantity)
            } catch (_: NumberFormatException) {
                errors.add(CsvRowError(rowNum, "quantity", "Invalid quantity: $quantity"))
            }
        }

        val unitPrice = row["unit_price"]?.trim() ?: ""
        if (unitPrice.isBlank()) {
            errors.add(CsvRowError(rowNum, "unit_price", "Unit price is required"))
        } else {
            try {
                unitPrice.toLong()
            } catch (_: NumberFormatException) {
                errors.add(CsvRowError(rowNum, "unit_price", "Invalid unit price: $unitPrice"))
            }
        }

        val taxRate = row["tax_rate"]?.trim() ?: ""
        if (taxRate.isNotBlank()) {
            try {
                BigDecimal(taxRate)
            } catch (_: NumberFormatException) {
                errors.add(CsvRowError(rowNum, "tax_rate", "Invalid tax rate: $taxRate"))
            }
        }
    }

    private fun parseTaxRate(value: String?): BigDecimal {
        if (value.isNullOrBlank()) return BigDecimal.ZERO
        return try {
            BigDecimal(value.trim())
        } catch (_: NumberFormatException) {
            BigDecimal.ZERO
        }
    }
}
