package com.klevar.invoicerecon.purchaseorder

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.UUID

import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.vendor.VendorTable

/**
 * Result of a successful CSV import.
 */
data class CsvImportResult(
    val imported: Int,
    val purchaseOrders: List<PurchaseOrder>,
)

/**
 * Validation error for a single CSV row.
 */
data class CsvRowError(
    val row: Int,
    val field: String,
    val message: String,
)

/**
 * Exception thrown when CSV import validation fails.
 * Contains all row errors for the entire file.
 */
class CsvImportException(
    val errors: List<CsvRowError>,
) : IllegalArgumentException("CSV import failed with ${errors.size} error(s)")

private val CSV_COLUMNS = listOf(
    "po_number", "vendor_code", "issued_date", "expected_date",
    "currency", "item_code", "description", "quantity", "unit_price",
)

/**
 * Atomic CSV import for purchase orders.
 * Parses CSV, groups lines by po_number, validates all rows,
 * and rejects entire file if any row fails validation.
 */
class PurchaseOrderCsvImporter(
    private val purchaseOrderService: PurchaseOrderService,
) {

    private val logger = LoggerFactory.getLogger(PurchaseOrderCsvImporter::class.java)

    /**
     * Imports POs from a CSV input stream.
     * Atomic: if any row fails validation, the entire file is rejected.
     *
     * @throws CsvImportException if any validation errors are found
     * @throws IllegalArgumentException if CSV is empty or has no data rows
     */
    suspend fun import(tenantId: UUID, inputStream: InputStream): CsvImportResult {
        val rows = parseCsv(inputStream)

        if (rows.isEmpty()) {
            throw IllegalArgumentException("CSV file contains no data rows")
        }

        // Phase 1: Validate all rows, collecting all errors
        val errors = mutableListOf<CsvRowError>()
        val vendorCodeCache = mutableMapOf<String, UUID?>()

        for ((index, row) in rows.withIndex()) {
            val rowNum = index + 2 // +1 for header, +1 for 1-based indexing
            validateRow(tenantId, row, rowNum, errors, vendorCodeCache)
        }

        if (errors.isNotEmpty()) {
            throw CsvImportException(errors)
        }

        // Phase 2: Group by po_number and create POs atomically
        val groupedByPo = rows.groupBy { it["po_number"]!! }
        val createdPos = mutableListOf<PurchaseOrder>()

        for ((poNumber, poRows) in groupedByPo) {
            val firstRow = poRows.first()
            val vendorCode = firstRow["vendor_code"]!!
            val vendorUuid = vendorCodeCache[vendorCode]!!

            val lines = poRows.mapIndexed { idx, row ->
                PurchaseOrderLineRequest(
                    lineNumber = idx + 1,
                    itemCode = row["item_code"]?.takeIf { it.isNotBlank() },
                    description = row["description"]!!,
                    quantity = parseCsvQuantity(row["quantity"]!!),
                    unitPrice = row["unit_price"]!!.trim().toLong(),
                )
            }

            val request = CreatePurchaseOrderRequest(
                vendorId = vendorUuid.toString(),
                poNumber = poNumber,
                issuedDate = firstRow["issued_date"]!!.trim(),
                expectedDate = firstRow["expected_date"]?.trim()?.takeIf { it.isNotBlank() },
                currency = firstRow["currency"]?.trim()?.takeIf { it.isNotBlank() },
                lines = lines,
            )

            val po = purchaseOrderService.create(tenantId, request)
            createdPos.add(po)
        }

        logger.info("CSV import: {} POs created for tenant {}", createdPos.size, tenantId)
        return CsvImportResult(imported = createdPos.size, purchaseOrders = createdPos)
    }

    private fun parseCsv(inputStream: InputStream): List<Map<String, String>> {
        val reader = BufferedReader(InputStreamReader(inputStream))
        val lines = reader.readLines().map { it.trim() }.filter { it.isNotBlank() }

        if (lines.isEmpty()) {
            throw IllegalArgumentException("CSV file is empty")
        }

        val header = lines.first().split(",").map { it.trim().lowercase() }
        for (col in CSV_COLUMNS) {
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
        // Required fields
        val poNumber = row["po_number"]?.trim() ?: ""
        if (poNumber.isBlank()) {
            errors.add(CsvRowError(rowNum, "po_number", "PO number is required"))
        }

        val vendorCode = row["vendor_code"]?.trim() ?: ""
        if (vendorCode.isBlank()) {
            errors.add(CsvRowError(rowNum, "vendor_code", "Vendor code is required"))
        } else if (vendorCode !in vendorCodeCache) {
            // Lookup vendor by code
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

        val issuedDate = row["issued_date"]?.trim() ?: ""
        if (issuedDate.isBlank()) {
            errors.add(CsvRowError(rowNum, "issued_date", "Issued date is required"))
        } else {
            try {
                kotlinx.datetime.LocalDate.parse(issuedDate)
            } catch (_: Exception) {
                errors.add(CsvRowError(rowNum, "issued_date", "Invalid date format: $issuedDate"))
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
                java.math.BigDecimal(quantity)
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
    }

    private fun parseCsvQuantity(value: String): String {
        val bd = java.math.BigDecimal(value.trim())
        return bd.setScale(4, java.math.RoundingMode.HALF_UP).toPlainString()
    }
}
