package com.klevar.invoicerecon.approval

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
 * Approval REST API routes.
 *
 * Endpoints:
 * - GET /api/approvals — paginated list with ?status= filter
 * - GET /api/approvals/:id — detail
 * - POST /api/approvals/:id/approve — approve with optional reason
 * - POST /api/approvals/:id/reject — reject with optional reason
 *
 * All endpoints require X-API-Key authentication.
 */
fun Route.approvalRoutes(approvalService: ApprovalService) {
    route("/api/approvals") {
        get {
            val tenant = call.tenant()
            val tenantId = UUID.fromString(tenant.id.toString())
            val status = call.parameters["status"]
            val cursor = call.parameters["cursor"]
            val pageSize = call.parameters["page_size"]?.toIntOrNull()

            val result = approvalService.list(
                tenantId = tenantId,
                status = status,
                cursor = cursor,
                pageSize = pageSize,
            )
            call.respond(HttpStatusCode.OK, result)
        }

        get("/{id}") {
            val tenant = call.tenant()
            val tenantId = UUID.fromString(tenant.id.toString())
            val approvalId = try {
                UUID.fromString(call.parameters["id"])
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_ID", "Invalid approval ID format")
                return@get
            }

            val approval = approvalService.getById(tenantId, approvalId)
            if (approval == null) {
                call.respondNotFound("APPROVAL_NOT_FOUND", "Approval request not found")
                return@get
            }
            call.respond(HttpStatusCode.OK, approval)
        }

        post("/{id}/approve") {
            val tenant = call.tenant()
            val tenantId = UUID.fromString(tenant.id.toString())
            val approvalId = try {
                UUID.fromString(call.parameters["id"])
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_ID", "Invalid approval ID format")
                return@post
            }

            val action = try {
                call.receive<ApproveAction>()
            } catch (e: Exception) {
                call.respondBadRequest(
                    "INVALID_REQUEST", "Invalid request body: ${e.message}",
                )
                return@post
            }

            val approved = try {
                approvalService.approve(
                    tenantId = tenantId,
                    approvalId = approvalId,
                    reason = action.reason,
                    decidedBy = action.decidedBy,
                )
            } catch (e: IllegalStateException) {
                call.respondBadRequest(
                    "INVALID_STATE", e.message ?: "Cannot approve this request",
                )
                return@post
            }

            if (approved == null) {
                call.respondNotFound("APPROVAL_NOT_FOUND", "Approval request not found")
                return@post
            }
            call.respond(HttpStatusCode.OK, approved)
        }

        post("/{id}/reject") {
            val tenant = call.tenant()
            val tenantId = UUID.fromString(tenant.id.toString())
            val approvalId = try {
                UUID.fromString(call.parameters["id"])
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_ID", "Invalid approval ID format")
                return@post
            }

            val action = try {
                call.receive<RejectAction>()
            } catch (e: Exception) {
                call.respondBadRequest(
                    "INVALID_REQUEST", "Invalid request body: ${e.message}",
                )
                return@post
            }

            val rejected = try {
                approvalService.reject(
                    tenantId = tenantId,
                    approvalId = approvalId,
                    reason = action.reason,
                    decidedBy = action.decidedBy,
                )
            } catch (e: IllegalStateException) {
                call.respondBadRequest(
                    "INVALID_STATE", e.message ?: "Cannot reject this request",
                )
                return@post
            }

            if (rejected == null) {
                call.respondNotFound("APPROVAL_NOT_FOUND", "Approval request not found")
                return@post
            }
            call.respond(HttpStatusCode.OK, rejected)
        }
    }
}
