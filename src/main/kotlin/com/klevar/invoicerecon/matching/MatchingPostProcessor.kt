package com.klevar.invoicerecon.matching

import java.util.UUID

import kotlinx.coroutines.supervisorScope

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.approval.ApprovalService
import com.klevar.invoicerecon.discrepancy.CreateDiscrepancyRequest
import com.klevar.invoicerecon.discrepancy.Discrepancy
import com.klevar.invoicerecon.discrepancy.DiscrepancyService
import com.klevar.invoicerecon.discrepancy.DiscrepancySeverity

/**
 * Post-match processing: persists detected discrepancies, escalates the
 * severe ones, and routes invoices for approval.
 *
 * Extracted from MatchingEngine to keep that file focused on phases 1-6.
 * Both dependencies are optional — when null the processor is a no-op,
 * which keeps existing unit tests and non-production wiring working.
 *
 * Errors thrown by either service are caught and logged so that a single
 * failing invoice does not abort an entire match run.
 */
internal class MatchingPostProcessor(
    private val discrepancyService: DiscrepancyService?,
    private val approvalService: ApprovalService?,
) {
    private val logger = LoggerFactory.getLogger(MatchingPostProcessor::class.java)

    /**
     * Persists the given detected discrepancies for the invoice and routes
     * the invoice through the approval service.
     *
     * Safe to call when either dependency is null — each phase is skipped
     * independently. Any exception is caught and logged.
     */
    suspend fun process(
        tenantId: UUID,
        invoiceId: UUID,
        detected: List<DetectedDiscrepancy>,
        overallConfidence: Double,
    ) {
        // supervisorScope isolates child coroutine failures from the request
        // scope — Exposed's newSuspendedTransaction launches work on a child
        // coroutine whose failure would otherwise cancel the enclosing scope
        // even after our catch logs the error.
        supervisorScope {
            try {
                val persisted = persistDiscrepancies(tenantId, invoiceId, detected)
                routeForApproval(tenantId, invoiceId, overallConfidence, persisted)
            } catch (e: Exception) {
                logger.error(
                    "Post-match processing failed for invoice {} (tenant {}): {}",
                    invoiceId, tenantId, e.message, e,
                )
            }
        }
    }

    private suspend fun persistDiscrepancies(
        tenantId: UUID,
        invoiceId: UUID,
        detected: List<DetectedDiscrepancy>,
    ): List<Discrepancy> {
        val service = discrepancyService ?: return emptyList()
        if (detected.isEmpty()) return emptyList()

        val persisted = mutableListOf<Discrepancy>()
        for (d in detected) {
            val created = service.create(
                tenantId,
                CreateDiscrepancyRequest(
                    invoiceId = invoiceId.toString(),
                    type = d.type,
                    severity = d.severity,
                    amountCents = d.amountCents,
                    currency = d.currency,
                    description = d.description,
                    matchResultId = null,
                ),
            )
            persisted.add(created)

            if (d.severity == DiscrepancySeverity.HIGH ||
                d.severity == DiscrepancySeverity.CRITICAL
            ) {
                service.escalateIfNeeded(tenantId, UUID.fromString(created.id))
            }
        }
        return persisted
    }

    private suspend fun routeForApproval(
        tenantId: UUID,
        invoiceId: UUID,
        overallConfidence: Double,
        discrepancies: List<Discrepancy>,
    ) {
        val service = approvalService ?: return
        service.routeForApproval(
            tenantId = tenantId,
            invoiceId = invoiceId,
            matchConfidence = overallConfidence,
            discrepancies = discrepancies,
        )
    }
}
