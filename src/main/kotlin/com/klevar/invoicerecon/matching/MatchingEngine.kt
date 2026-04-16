package com.klevar.invoicerecon.matching

import java.util.UUID

import kotlinx.datetime.LocalDate

import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.approval.ApprovalService
import com.klevar.invoicerecon.discrepancy.DiscrepancyService
import com.klevar.invoicerecon.ecosystem.NatsPublisher
import com.klevar.invoicerecon.ecosystem.NotificationClient
import com.klevar.invoicerecon.invoice.InvoiceStatus

/**
 * Orchestrator for the three-way matching engine (Phases 1-6).
 *
 * Entry point: [runMatching] processes pending invoices through all phases:
 *   1. PoResolver.resolve()         — PO match
 *   2. LineMatcher.matchLines()     — line matches
 *   3. ReceiptVerifier.verify()     — receipt verification
 *   4. ConfidenceScorer.score()     — confidence scores
 *   5. DiscrepancyDetector.detect() — discrepancies
 *   6. Status update                — matched/partial_match/unmatched
 *
 * Creates match_run record, stores match_results, updates invoice
 * status and match_confidence, and creates audit log entries.
 */
class MatchingEngine(
    private val poResolver: PoResolver = PoResolver(),
    private val lineMatcher: LineMatcher = LineMatcher(),
    private val receiptVerifier: ReceiptVerifier = ReceiptVerifier(),
    private val confidenceScorer: ConfidenceScorer = ConfidenceScorer(),
    private val discrepancyDetector: DiscrepancyDetector = DiscrepancyDetector(),
    private val maxInvoicesPerRun: Int = DEFAULT_MAX_INVOICES,
    private val natsPublisher: NatsPublisher? = null,
    private val notificationClient: NotificationClient? = null,
    private val discrepancyService: DiscrepancyService? = null,
    private val approvalService: ApprovalService? = null,
) {
    private val logger = LoggerFactory.getLogger(MatchingEngine::class.java)

    private val postProcessor = MatchingPostProcessor(discrepancyService, approvalService)

    /**
     * Main entry point for running the matching engine.
     *
     * @param tenantId Tenant scope
     * @param invoiceIds Specific invoices to match, or null for all pending
     * @param triggerSource How the run was triggered
     * @return MatchingResult with match_run_id and summary stats
     */
    suspend fun runMatching(
        tenantId: UUID,
        invoiceIds: List<UUID>?,
        triggerSource: String,
    ): MatchingResult {
        val startTime = System.currentTimeMillis()

        val matchRunId = newSuspendedTransaction {
            MatchingRepository.createMatchRun(tenantId, triggerSource)
        }

        try {
            val stats = processInvoices(tenantId, matchRunId, invoiceIds)
            val durationMs = (System.currentTimeMillis() - startTime).toInt()

            newSuspendedTransaction {
                MatchingRepository.completeMatchRun(matchRunId, stats, durationMs)
            }

            logger.info(
                "Match run {} completed: {} invoices, {} matched, {} unmatched, {}ms",
                matchRunId, stats.invoicesProcessed,
                stats.linesMatched, stats.linesUnmatched, durationMs,
            )

            return MatchingResult(
                matchRunId = matchRunId,
                invoicesProcessed = stats.invoicesProcessed,
                linesMatched = stats.linesMatched,
                linesUnmatched = stats.linesUnmatched,
                discrepanciesFound = stats.discrepanciesFound,
            )
        } catch (e: Exception) {
            val durationMs = (System.currentTimeMillis() - startTime).toInt()
            newSuspendedTransaction {
                MatchingRepository.failMatchRun(
                    matchRunId, e.message ?: "Unknown error", durationMs,
                )
            }
            logger.error("Match run {} failed: {}", matchRunId, e.message, e)
            throw e
        }
    }

    private suspend fun processInvoices(
        tenantId: UUID,
        matchRunId: UUID,
        invoiceIds: List<UUID>?,
    ): MatchStats {
        val invoices = newSuspendedTransaction {
            MatchingRepository.loadPendingInvoices(tenantId, invoiceIds)
        }

        var totalProcessed = 0
        var totalLinesMatched = 0
        var totalLinesUnmatched = 0
        var totalDiscrepancies = 0
        var confidenceSum = 0.0

        for (invoice in invoices.take(maxInvoicesPerRun)) {
            val result = processOneInvoice(tenantId, matchRunId, invoice)
            totalProcessed++
            totalLinesMatched += result.linesMatched
            totalLinesUnmatched += result.linesUnmatched
            totalDiscrepancies += result.discrepanciesFound
            confidenceSum += result.overallConfidence
        }

        val avgConfidence = if (totalProcessed > 0) {
            confidenceSum / totalProcessed
        } else {
            0.0
        }

        return MatchStats(
            invoicesProcessed = totalProcessed,
            linesMatched = totalLinesMatched,
            linesUnmatched = totalLinesUnmatched,
            discrepanciesFound = totalDiscrepancies,
            avgConfidence = avgConfidence,
        )
    }

    private suspend fun processOneInvoice(
        tenantId: UUID,
        matchRunId: UUID,
        invoice: InvoiceData,
    ): InvoiceMatchResult {
        newSuspendedTransaction {
            MatchingRepository.updateInvoiceStatus(
                tenantId, invoice.id, InvoiceStatus.PROCESSING,
            )
        }

        val poResolution = poResolver.resolve(
            tenantId = tenantId,
            poReference = invoice.poReference,
            vendorId = invoice.vendorId,
            invoiceAmount = invoice.totalAmount,
            invoiceDate = invoice.invoiceDate,
        )

        val invoiceLines = newSuspendedTransaction {
            MatchingRepository.loadInvoiceLines(tenantId, invoice.id)
        }

        val poLines = if (poResolution.poId != null) {
            newSuspendedTransaction {
                MatchingRepository.loadPoLines(tenantId, poResolution.poId)
            }
        } else {
            emptyList()
        }

        val lineMatches = lineMatcher.matchLines(invoiceLines, poLines)

        val receiptVerifications = mutableListOf<ReceiptVerification>()
        for (lm in lineMatches) {
            if (lm.poLine != null) {
                val rv = receiptVerifier.verify(
                    tenantId = tenantId,
                    poLineId = UUID.fromString(lm.poLine.id),
                    invoicedQuantity = lm.invoiceLine.quantity,
                    invoiceDate = invoice.invoiceDate,
                )
                receiptVerifications.add(rv)
            }
        }

        val confidenceScore = confidenceScorer.score(
            poResolution = poResolution,
            lineMatches = lineMatches,
            receiptVerifications = receiptVerifications,
        )

        val discrepancies = discrepancyDetector.detect(
            lineMatches = lineMatches,
            receiptVerifications = receiptVerifications,
            invoiceTotalCents = invoice.totalAmount,
            currency = invoice.currency,
            invoiceMetadata = invoice.metadata,
        )

        // Publish discrepancy events to NATS
        if (discrepancies.isNotEmpty()) {
            publishDiscrepancyEvents(tenantId, invoice.id, discrepancies, invoice.currency)
        }

        val matchedCount = lineMatches.count { it.poLine != null }
        val unmatchedCount = lineMatches.count { it.poLine == null }
        val newStatus = determineFinalStatus(matchedCount, unmatchedCount)

        newSuspendedTransaction {
            MatchingRepository.storeMatchResults(
                tenantId, matchRunId, lineMatches,
                receiptVerifications, confidenceScore,
            )
            MatchingRepository.updateInvoiceConfidence(
                tenantId, invoice.id, confidenceScore.overall,
            )
            MatchingRepository.updateInvoiceStatus(tenantId, invoice.id, newStatus)
            MatchingRepository.updatePoLineInvoicedQty(tenantId, lineMatches)
            MatchingRepository.logMatchDecision(
                tenantId, invoice.id, confidenceScore,
                matchedCount, unmatchedCount, discrepancies.size,
            )
        }

        // Persist discrepancies, escalate severe ones, and route for approval.
        // No-op when services are not wired (e.g., unit tests). Errors are
        // caught inside the post-processor so one bad invoice cannot fail
        // an entire match run.
        postProcessor.process(
            tenantId = tenantId,
            invoiceId = invoice.id,
            detected = discrepancies,
            overallConfidence = confidenceScore.overall,
        )

        return InvoiceMatchResult(
            linesMatched = matchedCount,
            linesUnmatched = unmatchedCount,
            discrepanciesFound = discrepancies.size,
            overallConfidence = confidenceScore.overall,
        )
    }

    /**
     * Publishes discrepancy detection events to NATS JetStream.
     * Skipped if natsPublisher is null (NATS disabled).
     */
    private suspend fun publishDiscrepancyEvents(
        tenantId: UUID,
        invoiceId: UUID,
        discrepancies: List<DetectedDiscrepancy>,
        currency: String,
    ) {
        val publisher = natsPublisher ?: return

        val payload = buildJsonObject {
            put("tenant_id", tenantId.toString())
            put("invoice_id", invoiceId.toString())
            put("discrepancy_count", discrepancies.size)
            put("currency", currency)
            put("discrepancies", kotlinx.serialization.json.buildJsonArray {
                discrepancies.forEach { disc ->
                    add(buildJsonObject {
                        put("type", disc.type)
                        put("severity", disc.severity)
                        put("amount_cents", disc.amountCents)
                        put("description", disc.description)
                    })
                }
            })
        }

        publisher.publish(
            subject = "invoice.discrepancy.detected",
            payload = payload.toString(),
        )
    }

    private fun determineFinalStatus(matchedCount: Int, unmatchedCount: Int): String {
        return when {
            unmatchedCount == 0 && matchedCount > 0 -> InvoiceStatus.MATCHED
            matchedCount > 0 && unmatchedCount > 0 -> InvoiceStatus.PARTIAL_MATCH
            else -> InvoiceStatus.UNMATCHED
        }
    }

    companion object {
        private const val DEFAULT_MAX_INVOICES = 100
    }
}

/** Internal data class for invoice during matching. */
internal data class InvoiceData(
    val id: UUID,
    val vendorId: UUID,
    val poReference: String?,
    val totalAmount: Long,
    val currency: String,
    val invoiceDate: LocalDate,
    val metadata: String,
)

/** Stats tracked during a match run. */
internal data class MatchStats(
    val invoicesProcessed: Int,
    val linesMatched: Int,
    val linesUnmatched: Int,
    val discrepanciesFound: Int,
    val avgConfidence: Double,
)

/** Result of a single invoice matching. */
internal data class InvoiceMatchResult(
    val linesMatched: Int,
    val linesUnmatched: Int,
    val discrepanciesFound: Int,
    val overallConfidence: Double,
)

/** Public result of a match run. */
data class MatchingResult(
    val matchRunId: UUID,
    val invoicesProcessed: Int,
    val linesMatched: Int,
    val linesUnmatched: Int,
    val discrepanciesFound: Int,
)
