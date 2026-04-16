package com.klevar.invoicerecon.invoice

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.double
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

import org.slf4j.LoggerFactory

/**
 * Normalizes external invoice payloads (QuickBooks, Xero) into
 * CreateInvoiceRequest objects ready for InvoiceService.create().
 *
 * QuickBooks normalization:
 *   TxnDate -> invoice_date, TotalAmt -> total_amount (* 100),
 *   DocNumber -> invoice_number, VendorRef.value -> vendor lookup,
 *   Line[DetailType=ItemBasedExpenseLineDetail] -> invoice lines
 *
 * Xero normalization:
 *   Date -> invoice_date, Total -> total_amount (* 100),
 *   InvoiceNumber -> invoice_number, Contact.Name -> vendor lookup,
 *   LineItems -> invoice lines
 */
object InvoiceNormalizer {

    private val logger = LoggerFactory.getLogger(InvoiceNormalizer::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * Detects the source type from the payload structure.
     * @return "quickbooks", "xero", or null if unrecognized
     */
    fun detectSource(payload: String): String? {
        val obj = json.parseToJsonElement(payload).jsonObject
        return when {
            obj.containsKey("TxnDate") || obj.containsKey("DocNumber") -> "quickbooks"
            obj.containsKey("InvoiceNumber") || obj.containsKey("Contact") -> "xero"
            else -> null
        }
    }

    /**
     * Normalizes a QuickBooks invoice payload to CreateInvoiceRequest.
     *
     * @throws IllegalArgumentException if required fields are missing
     */
    fun normalizeQuickBooks(payload: String): CreateInvoiceRequest {
        val obj = json.parseToJsonElement(payload).jsonObject

        val docNumber = obj["DocNumber"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("QuickBooks payload missing DocNumber")
        val txnDate = obj["TxnDate"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("QuickBooks payload missing TxnDate")
        val totalAmt = obj["TotalAmt"]?.jsonPrimitive?.doubleOrNull
            ?: throw IllegalArgumentException("QuickBooks payload missing TotalAmt")
        val vendorRef = obj["VendorRef"]?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("QuickBooks payload missing VendorRef.value")

        val dueDate = obj["DueDate"]?.jsonPrimitive?.contentOrNull
        val currency = obj["CurrencyRef"]?.jsonObject?.get("value")?.jsonPrimitive?.contentOrNull

        val lineItems = obj["Line"]?.jsonArray
            ?.filter { it.jsonObject["DetailType"]?.jsonPrimitive?.contentOrNull == "ItemBasedExpenseLineDetail" }
            ?: emptyList()

        val lines = lineItems.mapIndexed { idx, lineElement ->
            val line = lineElement.jsonObject
            val detail = line["ItemBasedExpenseLineDetail"]?.jsonObject
            val itemRef = detail?.get("ItemRef")?.jsonObject?.get("name")?.jsonPrimitive?.contentOrNull

            val qty = detail?.get("Qty")?.jsonPrimitive?.doubleOrNull ?: 0.0
            val unitPrice = detail?.get("UnitPrice")?.jsonPrimitive?.doubleOrNull ?: 0.0
            val description = line["Description"]?.jsonPrimitive?.contentOrNull ?: "Line ${idx + 1}"

            InvoiceLineRequest(
                lineNumber = idx + 1,
                itemCode = itemRef,
                description = description,
                quantity = qty.toInt().toString(),
                unitPrice = (unitPrice * 100).toLong(),
            )
        }

        require(lines.isNotEmpty()) { "QuickBooks payload has no item-based expense lines" }

        val subtotalCents = lines.sumOf { it.unitPrice * it.quantity.toLong() }
        val totalCents = (totalAmt * 100).toLong()
        val taxCents = totalCents - subtotalCents

        logger.debug("Normalized QuickBooks invoice: {} with {} lines", docNumber, lines.size)

        return CreateInvoiceRequest(
            vendorId = vendorRef,
            invoiceNumber = docNumber,
            invoiceDate = txnDate,
            dueDate = dueDate,
            currency = currency,
            subtotal = subtotalCents,
            taxAmount = maxOf(taxCents, 0L),
            totalAmount = totalCents,
            source = InvoiceSource.QUICKBOOKS,
            rawPayload = payload,
            lines = lines,
        )
    }

    /**
     * Normalizes a Xero invoice payload to CreateInvoiceRequest.
     *
     * @throws IllegalArgumentException if required fields are missing
     */
    fun normalizeXero(payload: String): CreateInvoiceRequest {
        val obj = json.parseToJsonElement(payload).jsonObject

        val invoiceNumber = obj["InvoiceNumber"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Xero payload missing InvoiceNumber")
        val date = obj["Date"]?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Xero payload missing Date")
        val total = obj["Total"]?.jsonPrimitive?.doubleOrNull
            ?: throw IllegalArgumentException("Xero payload missing Total")
        val subTotal = obj["SubTotal"]?.jsonPrimitive?.doubleOrNull
            ?: throw IllegalArgumentException("Xero payload missing SubTotal")
        val totalTax = obj["TotalTax"]?.jsonPrimitive?.doubleOrNull ?: 0.0
        val contactName = obj["Contact"]?.jsonObject?.get("Name")?.jsonPrimitive?.contentOrNull
            ?: throw IllegalArgumentException("Xero payload missing Contact.Name")

        val dueDate = obj["DueDate"]?.jsonPrimitive?.contentOrNull
        val currency = obj["CurrencyCode"]?.jsonPrimitive?.contentOrNull

        val lineItems = obj["LineItems"]?.jsonArray ?: emptyList()

        val lines = lineItems.mapIndexed { idx, lineElement ->
            val line = lineElement.jsonObject
            val itemCode = line["ItemCode"]?.jsonPrimitive?.contentOrNull
            val description = line["Description"]?.jsonPrimitive?.contentOrNull ?: "Line ${idx + 1}"
            val qty = line["Quantity"]?.jsonPrimitive?.doubleOrNull ?: 0.0
            val unitAmount = line["UnitAmount"]?.jsonPrimitive?.doubleOrNull ?: 0.0

            InvoiceLineRequest(
                lineNumber = idx + 1,
                itemCode = itemCode,
                description = description,
                quantity = qty.toInt().toString(),
                unitPrice = (unitAmount * 100).toLong(),
            )
        }

        require(lines.isNotEmpty()) { "Xero payload has no line items" }

        logger.debug("Normalized Xero invoice: {} with {} lines", invoiceNumber, lines.size)

        return CreateInvoiceRequest(
            vendorId = contactName,
            invoiceNumber = invoiceNumber,
            invoiceDate = date,
            dueDate = dueDate,
            currency = currency,
            subtotal = (subTotal * 100).toLong(),
            taxAmount = (totalTax * 100).toLong(),
            totalAmount = (total * 100).toLong(),
            source = InvoiceSource.XERO,
            rawPayload = payload,
            lines = lines,
        )
    }
}
