package com.klevar.invoicerecon.purchaseorder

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
 * Purchase order REST API routes.
 *
 * Endpoints:
 * - POST /api/purchase-orders — create PO with lines
 * - GET /api/purchase-orders — paginated list with filters
 * - GET /api/purchase-orders/:id — detail with lines
 * - PUT /api/purchase-orders/:id — update PO header
 *
 * All endpoints require X-API-Key authentication.
 */
fun Route.purchaseOrderRoutes(purchaseOrderService: PurchaseOrderService) {
    route("/api/purchase-orders") {
        post {
            val tenant = call.tenant()
            val tenantId = tenant.id

            val request = try {
                call.receive<CreatePurchaseOrderRequest>()
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_REQUEST", "Invalid request body: ${e.message}")
                return@post
            }

            val po = try {
                purchaseOrderService.create(tenantId, request)
            } catch (e: IllegalArgumentException) {
                call.respondBadRequest("VALIDATION_ERROR", e.message ?: "Validation failed")
                return@post
            }

            call.respond(HttpStatusCode.Created, po)
        }

        get {
            val tenant = call.tenant()
            val tenantId = tenant.id
            val vendorId = call.parameters["vendor_id"]?.let {
                try {
                    UUID.fromString(it)
                } catch (e: Exception) {
                    call.respondBadRequest("INVALID_ID", "Invalid vendor_id format")
                    return@get
                }
            }
            val status = call.parameters["status"]
            val cursor = call.parameters["cursor"]
            val pageSize = call.parameters["page_size"]?.toIntOrNull()

            val result = purchaseOrderService.list(
                tenantId = tenantId,
                vendorId = vendorId,
                status = status,
                cursor = cursor,
                pageSize = pageSize,
            )
            call.respond(HttpStatusCode.OK, result)
        }

        get("/{id}") {
            val tenant = call.tenant()
            val tenantId = tenant.id
            val poId = try {
                UUID.fromString(call.parameters["id"])
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_ID", "Invalid purchase order ID format")
                return@get
            }

            val po = purchaseOrderService.getById(tenantId, poId)
            if (po == null) {
                call.respondNotFound(
                    "PURCHASE_ORDER_NOT_FOUND",
                    "Purchase order not found",
                )
                return@get
            }
            call.respond(HttpStatusCode.OK, po)
        }

        put("/{id}") {
            val tenant = call.tenant()
            val tenantId = tenant.id
            val poId = try {
                UUID.fromString(call.parameters["id"])
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_ID", "Invalid purchase order ID format")
                return@put
            }

            val request = try {
                call.receive<UpdatePurchaseOrderRequest>()
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_REQUEST", "Invalid request body: ${e.message}")
                return@put
            }

            val po = try {
                purchaseOrderService.update(tenantId, poId, request)
            } catch (e: IllegalArgumentException) {
                call.respondBadRequest("VALIDATION_ERROR", e.message ?: "Validation failed")
                return@put
            }

            if (po == null) {
                call.respondNotFound(
                    "PURCHASE_ORDER_NOT_FOUND",
                    "Purchase order not found",
                )
                return@put
            }
            call.respond(HttpStatusCode.OK, po)
        }
    }
}
