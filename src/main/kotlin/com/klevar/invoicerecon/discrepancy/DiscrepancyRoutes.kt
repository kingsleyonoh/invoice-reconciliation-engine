package com.klevar.invoicerecon.discrepancy

import java.util.UUID

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

import com.klevar.invoicerecon.auth.tenant
import com.klevar.invoicerecon.shared.respondBadRequest
import com.klevar.invoicerecon.shared.respondNotFound

/**
 * Discrepancy REST API routes.
 *
 * Endpoints:
 * - GET /api/discrepancies — list discrepancies (paginated, filterable)
 * - GET /api/discrepancies/:id — get discrepancy by ID
 * - PATCH /api/discrepancies/:id — update discrepancy (resolve/waive/escalate)
 *
 * All endpoints require X-API-Key authentication.
 */
fun Route.discrepancyRoutes(discrepancyService: DiscrepancyService) {
    route("/api/discrepancies") {
        get {
            val tenant = call.tenant()
            val tenantId = UUID.fromString(tenant.id.toString())
            val status = call.parameters["status"]
            val severity = call.parameters["severity"]
            val type = call.parameters["type"]
            val invoiceId = call.parameters["invoice_id"]?.let {
                try { UUID.fromString(it) } catch (_: Exception) { null }
            }
            val cursor = call.parameters["cursor"]
            val pageSize = call.parameters["page_size"]?.toIntOrNull()

            val result = discrepancyService.list(
                tenantId = tenantId,
                status = status,
                severity = severity,
                type = type,
                invoiceId = invoiceId,
                cursor = cursor,
                pageSize = pageSize,
            )
            call.respond(HttpStatusCode.OK, result)
        }

        get("/{id}") {
            val tenant = call.tenant()
            val tenantId = UUID.fromString(tenant.id.toString())
            val discrepancyId = try {
                UUID.fromString(call.parameters["id"])
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_ID", "Invalid discrepancy ID format")
                return@get
            }

            val disc = discrepancyService.getById(tenantId, discrepancyId)
            if (disc == null) {
                call.respondNotFound(
                    "DISCREPANCY_NOT_FOUND", "Discrepancy not found",
                )
                return@get
            }
            call.respond(HttpStatusCode.OK, disc)
        }

        patch("/{id}") {
            val tenant = call.tenant()
            val tenantId = UUID.fromString(tenant.id.toString())
            val discrepancyId = try {
                UUID.fromString(call.parameters["id"])
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_ID", "Invalid discrepancy ID format")
                return@patch
            }

            val request = try {
                call.receive<UpdateDiscrepancyRequest>()
            } catch (e: Exception) {
                call.respondBadRequest(
                    "INVALID_REQUEST", "Invalid request body: ${e.message}",
                )
                return@patch
            }

            if (request.status !in DiscrepancyStatus.ALL) {
                call.respondBadRequest(
                    "INVALID_STATUS",
                    "Invalid status: ${request.status}. Valid: ${DiscrepancyStatus.ALL}",
                )
                return@patch
            }

            val updated = try {
                discrepancyService.updateStatus(
                    tenantId = tenantId,
                    id = discrepancyId,
                    newStatus = request.status,
                    notes = request.resolutionNotes,
                    resolvedBy = request.resolvedBy,
                )
            } catch (e: IllegalStateException) {
                call.respondBadRequest(
                    "INVALID_TRANSITION", e.message ?: "Invalid status transition",
                )
                return@patch
            }

            if (updated == null) {
                call.respondNotFound(
                    "DISCREPANCY_NOT_FOUND", "Discrepancy not found",
                )
                return@patch
            }
            call.respond(HttpStatusCode.OK, updated)
        }
    }
}
