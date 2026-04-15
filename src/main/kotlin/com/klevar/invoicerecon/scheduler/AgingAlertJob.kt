package com.klevar.invoicerecon.scheduler

import java.util.UUID

import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.todayIn
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.ecosystem.NotificationClient
import com.klevar.invoicerecon.invoice.InvoiceStatus
import com.klevar.invoicerecon.invoice.InvoiceTable

/**
 * Scheduled job: scans for overdue invoices and sends notifications.
 *
 * Runs daily at AGING_ALERT_CRON (default 08:00 UTC).
 * Finds invoices with due_date < today and non-terminal status,
 * then sends "invoice.overdue" events to the Notification Hub.
 */
class AgingAlertJob(
    private val notificationClient: NotificationClient?,
) {

    private val logger = LoggerFactory.getLogger(AgingAlertJob::class.java)

    /** Non-terminal statuses eligible for overdue alerts. */
    private val activeStatuses = setOf(
        InvoiceStatus.PENDING,
        InvoiceStatus.PROCESSING,
        InvoiceStatus.MATCHED,
        InvoiceStatus.PARTIAL_MATCH,
        InvoiceStatus.UNMATCHED,
    )

    /**
     * Scans for overdue invoices and sends notification for each.
     * Errors on individual notifications do not block others.
     */
    suspend fun execute() {
        logger.info("AgingAlertJob started")

        try {
            val today = Clock.System.todayIn(TimeZone.UTC)
            val overdueInvoices = findOverdueInvoices(today)

            if (overdueInvoices.isEmpty()) {
                logger.info("AgingAlertJob: no overdue invoices found")
                return
            }

            var notified = 0
            var failed = 0

            for (invoice in overdueInvoices) {
                try {
                    val payload = buildJsonObject {
                        put("invoice_id", invoice.id.toString())
                        put("invoice_number", invoice.invoiceNumber)
                        put("due_date", invoice.dueDate)
                        put("status", invoice.status)
                        put("total_amount_cents", invoice.totalAmountCents)
                        put("currency", invoice.currency)
                    }

                    notificationClient?.sendEvent(
                        eventType = EVENT_TYPE,
                        tenantId = invoice.tenantId,
                        payload = payload,
                    )
                    notified++
                } catch (e: Exception) {
                    failed++
                    logger.error(
                        "AgingAlertJob notification failed for invoice {}: {}",
                        invoice.id, e.message, e,
                    )
                }
            }

            logger.info(
                "AgingAlertJob completed: {} overdue, {} notified, {} failed",
                overdueInvoices.size, notified, failed,
            )
        } catch (e: Exception) {
            logger.error("AgingAlertJob failed: {}", e.message, e)
        }
    }

    private suspend fun findOverdueInvoices(
        today: kotlinx.datetime.LocalDate,
    ): List<OverdueInvoice> {
        return newSuspendedTransaction {
            InvoiceTable.selectAll()
                .where {
                    (InvoiceTable.dueDate less today)
                }
                .toList()
                .filter { row ->
                    row[InvoiceTable.dueDate] != null &&
                        row[InvoiceTable.status] in activeStatuses
                }
                .map { row ->
                    OverdueInvoice(
                        id = row[InvoiceTable.id],
                        tenantId = row[InvoiceTable.tenantId],
                        invoiceNumber = row[InvoiceTable.invoiceNumber],
                        dueDate = row[InvoiceTable.dueDate].toString(),
                        status = row[InvoiceTable.status],
                        totalAmountCents = row[InvoiceTable.totalAmount],
                        currency = row[InvoiceTable.currency],
                    )
                }
        }
    }

    /** Internal data class for overdue invoice query results. */
    private data class OverdueInvoice(
        val id: UUID,
        val tenantId: UUID,
        val invoiceNumber: String,
        val dueDate: String,
        val status: String,
        val totalAmountCents: Long,
        val currency: String,
    )

    companion object {
        private const val EVENT_TYPE = "invoice.overdue"
    }
}
