package com.klevar.invoicerecon.scheduler

import java.util.UUID

import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.auth.TenantTable
import com.klevar.invoicerecon.invoice.InvoiceStatus
import com.klevar.invoicerecon.invoice.InvoiceTable
import com.klevar.invoicerecon.matching.MatchingEngine

/**
 * Scheduled job: finds pending invoices and runs the matching engine.
 *
 * Executes every MATCHING_SCHEDULE_MINUTES (default 30).
 * Groups pending invoices by tenant and runs matching per tenant.
 * Max [maxPerRun] invoices per tenant per execution (default 100).
 */
class MatchingJob(
    private val matchingEngine: MatchingEngine,
    private val maxPerRun: Int = DEFAULT_MAX_PER_RUN,
) {

    private val logger = LoggerFactory.getLogger(MatchingJob::class.java)

    /**
     * Finds all tenants with pending invoices and runs matching for each.
     * Errors on one tenant do not block others.
     */
    suspend fun execute() {
        logger.info("MatchingJob started")

        try {
            val tenantInvoices = findPendingInvoicesByTenant()

            if (tenantInvoices.isEmpty()) {
                logger.info("MatchingJob: no pending invoices found")
                return
            }

            var totalProcessed = 0
            var totalMatched = 0

            for ((tenantId, invoiceIds) in tenantInvoices) {
                try {
                    val batch = invoiceIds.take(maxPerRun)
                    val result = matchingEngine.runMatching(
                        tenantId = tenantId,
                        invoiceIds = batch,
                        triggerSource = TRIGGER_SOURCE,
                    )
                    totalProcessed += result.invoicesProcessed
                    totalMatched += result.linesMatched

                    logger.info(
                        "MatchingJob tenant {}: {} invoices, {} matched",
                        tenantId, result.invoicesProcessed, result.linesMatched,
                    )
                } catch (e: Exception) {
                    logger.error(
                        "MatchingJob failed for tenant {}: {}",
                        tenantId, e.message, e,
                    )
                }
            }

            logger.info(
                "MatchingJob completed: {} invoices processed, {} lines matched",
                totalProcessed, totalMatched,
            )
        } catch (e: Exception) {
            logger.error("MatchingJob failed: {}", e.message, e)
        }
    }

    /**
     * Queries all pending invoices grouped by tenant_id.
     * Returns a map of tenantId -> list of invoice IDs.
     */
    private suspend fun findPendingInvoicesByTenant(): Map<UUID, List<UUID>> {
        return newSuspendedTransaction {
            val tenantIds = TenantTable.selectAll()
                .map { it[TenantTable.id] }

            val result = mutableMapOf<UUID, List<UUID>>()

            for (tenantId in tenantIds) {
                val invoiceIds = InvoiceTable.selectAll()
                    .where {
                        (InvoiceTable.tenantId eq tenantId) and
                            (InvoiceTable.status eq InvoiceStatus.PENDING)
                    }
                    .map { it[InvoiceTable.id] }

                if (invoiceIds.isNotEmpty()) {
                    result[tenantId] = invoiceIds
                }
            }
            result
        }
    }

    companion object {
        private const val DEFAULT_MAX_PER_RUN = 100
        private const val TRIGGER_SOURCE = "scheduled"
    }
}
