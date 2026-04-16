package com.klevar.invoicerecon.scheduler

import java.util.UUID

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.ecosystem.ReconClient
import com.klevar.invoicerecon.invoice.InvoiceStatus
import com.klevar.invoicerecon.invoice.InvoiceTable

/**
 * Scheduled job: collects invoices transitioned to 'paid' in the last 24h
 * and pushes credit/debit transaction pairs to the Recon Engine.
 *
 * Runs daily at RECON_FEED_CRON (default 02:00 UTC).
 * Transforms each paid invoice into:
 *   - Credit transaction (invoice payment)
 *   - Debit transaction (matched PO)
 */
class ReconFeedJob(
    private val reconClient: ReconClient?,
    private val reconInvoiceSourceId: String = "",
    private val reconPoSourceId: String = "",
) {

    private val logger = LoggerFactory.getLogger(ReconFeedJob::class.java)

    /**
     * Collects recently paid invoices and batch-pushes to Recon Engine.
     */
    suspend fun execute() {
        logger.info("ReconFeedJob started")

        try {
            val paidInvoices = findRecentlyPaidInvoices()

            if (paidInvoices.isEmpty()) {
                logger.info("ReconFeedJob: no recently paid invoices found")
                return
            }

            val transactions = buildTransactionBatch(paidInvoices)

            reconClient?.ingestBatch(transactions)

            logger.info(
                "ReconFeedJob completed: {} invoices, {} transactions sent",
                paidInvoices.size, transactions.size,
            )
        } catch (e: Exception) {
            logger.error("ReconFeedJob failed: {}", e.message, e)
        }
    }

    private suspend fun findRecentlyPaidInvoices(): List<PaidInvoice> {
        val cutoff = Clock.System.now().minus(
            kotlin.time.Duration.parse("24h"),
        ).toJavaInstant().atOffset(java.time.ZoneOffset.UTC)

        return newSuspendedTransaction {
            InvoiceTable.selectAll()
                .where {
                    (InvoiceTable.status eq InvoiceStatus.PAID) and
                        (InvoiceTable.updatedAt greaterEq cutoff)
                }
                .map { row ->
                    PaidInvoice(
                        id = row[InvoiceTable.id],
                        tenantId = row[InvoiceTable.tenantId],
                        vendorId = row[InvoiceTable.vendorId],
                        invoiceNumber = row[InvoiceTable.invoiceNumber],
                        totalAmountCents = row[InvoiceTable.totalAmount],
                        currency = row[InvoiceTable.currency],
                        poReference = row[InvoiceTable.poReference],
                        invoiceDate = row[InvoiceTable.invoiceDate].toString(),
                    )
                }
        }
    }

    private fun buildTransactionBatch(invoices: List<PaidInvoice>): JsonArray {
        return buildJsonArray {
            for (invoice in invoices) {
                // Credit transaction (invoice payment)
                add(buildJsonObject {
                    put("external_id", "inv-${invoice.id}")
                    put("source_id", reconInvoiceSourceId)
                    put("amount_cents", invoice.totalAmountCents)
                    put("currency", invoice.currency)
                    put("type", "credit")
                    put("reference", invoice.invoiceNumber)
                    put("tenant_id", invoice.tenantId.toString())
                    put("date", invoice.invoiceDate)
                    put("metadata", buildJsonObject {
                        put("vendor_id", invoice.vendorId.toString())
                        put("po_reference", invoice.poReference ?: "")
                    }.toString())
                })

                // Debit transaction (matched PO)
                add(buildJsonObject {
                    put("external_id", "po-${invoice.id}")
                    put("source_id", reconPoSourceId)
                    put("amount_cents", invoice.totalAmountCents)
                    put("currency", invoice.currency)
                    put("type", "debit")
                    put("reference", invoice.poReference ?: invoice.invoiceNumber)
                    put("tenant_id", invoice.tenantId.toString())
                    put("date", invoice.invoiceDate)
                    put("metadata", buildJsonObject {
                        put("invoice_id", invoice.id.toString())
                        put("invoice_number", invoice.invoiceNumber)
                    }.toString())
                })
            }
        }
    }

    /** Internal data class for paid invoice query results. */
    private data class PaidInvoice(
        val id: UUID,
        val tenantId: UUID,
        val vendorId: UUID,
        val invoiceNumber: String,
        val totalAmountCents: Long,
        val currency: String,
        val poReference: String?,
        val invoiceDate: String,
    )
}
