package com.klevar.invoicerecon.scheduler

import java.util.UUID

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.ecosystem.RagClient
import com.klevar.invoicerecon.invoice.InvoiceStatus
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.shared.AmountUtils

/**
 * Scheduled job: collects invoices transitioned to 'approved' in the last 24h,
 * generates Markdown summaries, and uploads to the RAG Platform.
 *
 * Runs daily at RAG_FEED_CRON (default 03:00 UTC).
 * Each invoice is uploaded as a separate document.
 */
class RagFeedJob(
    private val ragClient: RagClient?,
) {

    private val logger = LoggerFactory.getLogger(RagFeedJob::class.java)

    /**
     * Collects recently approved invoices and uploads each to RAG Platform.
     * Errors on individual uploads do not block others.
     */
    suspend fun execute() {
        logger.info("RagFeedJob started")

        try {
            val approvedInvoices = findRecentlyApprovedInvoices()

            if (approvedInvoices.isEmpty()) {
                logger.info("RagFeedJob: no recently approved invoices found")
                return
            }

            var uploaded = 0
            var failed = 0

            for (invoice in approvedInvoices) {
                try {
                    val title = "Invoice ${invoice.invoiceNumber} Summary"
                    val content = generateMarkdownSummary(invoice)
                    val metadata = buildJsonObject {
                        put("entity_type", "invoice")
                        put("invoice_id", invoice.id.toString())
                        put("invoice_number", invoice.invoiceNumber)
                        put("vendor_id", invoice.vendorId.toString())
                        put("status", invoice.status)
                    }

                    ragClient?.uploadDocument(
                        tenantId = invoice.tenantId,
                        title = title,
                        content = content,
                        metadata = metadata,
                    )
                    uploaded++
                } catch (e: Exception) {
                    failed++
                    logger.error(
                        "RagFeedJob upload failed for invoice {}: {}",
                        invoice.id, e.message, e,
                    )
                }
            }

            logger.info(
                "RagFeedJob completed: {} approved, {} uploaded, {} failed",
                approvedInvoices.size, uploaded, failed,
            )
        } catch (e: Exception) {
            logger.error("RagFeedJob failed: {}", e.message, e)
        }
    }

    private suspend fun findRecentlyApprovedInvoices(): List<ApprovedInvoice> {
        val cutoff = Clock.System.now().minus(
            kotlin.time.Duration.parse("24h"),
        ).toJavaInstant().atOffset(java.time.ZoneOffset.UTC)

        return newSuspendedTransaction {
            InvoiceTable.selectAll()
                .where {
                    (InvoiceTable.status eq InvoiceStatus.APPROVED) and
                        (InvoiceTable.updatedAt greaterEq cutoff)
                }
                .map { row ->
                    ApprovedInvoice(
                        id = row[InvoiceTable.id],
                        tenantId = row[InvoiceTable.tenantId],
                        vendorId = row[InvoiceTable.vendorId],
                        invoiceNumber = row[InvoiceTable.invoiceNumber],
                        status = row[InvoiceTable.status],
                        invoiceDate = row[InvoiceTable.invoiceDate].toString(),
                        dueDate = row[InvoiceTable.dueDate]?.toString(),
                        currency = row[InvoiceTable.currency],
                        subtotal = row[InvoiceTable.subtotal],
                        taxAmount = row[InvoiceTable.taxAmount],
                        totalAmount = row[InvoiceTable.totalAmount],
                        poReference = row[InvoiceTable.poReference],
                        matchConfidence = row[InvoiceTable.matchConfidence]
                            ?.toPlainString(),
                    )
                }
        }
    }

    private fun generateMarkdownSummary(invoice: ApprovedInvoice): String {
        val formattedTotal = "${AmountUtils.fromCents(invoice.totalAmount)} ${invoice.currency}"
        val formattedSubtotal = "${AmountUtils.fromCents(invoice.subtotal)} ${invoice.currency}"
        val formattedTax = "${AmountUtils.fromCents(invoice.taxAmount)} ${invoice.currency}"

        return buildString {
            appendLine("# Invoice ${invoice.invoiceNumber}")
            appendLine()
            appendLine("## Details")
            appendLine("- **Invoice Number:** ${invoice.invoiceNumber}")
            appendLine("- **Status:** ${invoice.status}")
            appendLine("- **Invoice Date:** ${invoice.invoiceDate}")
            if (invoice.dueDate != null) {
                appendLine("- **Due Date:** ${invoice.dueDate}")
            }
            appendLine("- **Currency:** ${invoice.currency}")
            appendLine("- **Subtotal:** $formattedSubtotal")
            appendLine("- **Tax:** $formattedTax")
            appendLine("- **Total:** $formattedTotal")
            appendLine("- **Total (cents):** ${invoice.totalAmount}")
            if (invoice.poReference != null) {
                appendLine("- **PO Reference:** ${invoice.poReference}")
            }
            if (invoice.matchConfidence != null) {
                appendLine("- **Match Confidence:** ${invoice.matchConfidence}")
            }
            appendLine()
            appendLine("## IDs")
            appendLine("- **Invoice ID:** ${invoice.id}")
            appendLine("- **Vendor ID:** ${invoice.vendorId}")
            appendLine("- **Tenant ID:** ${invoice.tenantId}")
        }
    }

    /** Internal data class for approved invoice query results. */
    private data class ApprovedInvoice(
        val id: UUID,
        val tenantId: UUID,
        val vendorId: UUID,
        val invoiceNumber: String,
        val status: String,
        val invoiceDate: String,
        val dueDate: String?,
        val currency: String,
        val subtotal: Long,
        val taxAmount: Long,
        val totalAmount: Long,
        val poReference: String?,
        val matchConfidence: String?,
    )
}
