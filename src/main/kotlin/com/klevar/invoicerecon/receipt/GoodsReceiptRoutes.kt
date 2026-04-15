package com.klevar.invoicerecon.receipt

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
 * Goods receipt REST API routes.
 *
 * Endpoints:
 * - POST /api/goods-receipts — create receipt with lines (triggers PO qty/status updates)
 * - GET /api/goods-receipts — paginated list with ?po_id= filter
 * - GET /api/goods-receipts/:id — detail with lines
 *
 * All endpoints require X-API-Key authentication.
 */
fun Route.goodsReceiptRoutes(goodsReceiptService: GoodsReceiptService) {
    route("/api/goods-receipts") {
        post {
            val tenant = call.tenant()
            val tenantId = tenant.id

            val request = try {
                call.receive<CreateGoodsReceiptRequest>()
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_REQUEST", "Invalid request body: ${e.message}")
                return@post
            }

            val receipt = try {
                goodsReceiptService.create(tenantId, request)
            } catch (e: IllegalArgumentException) {
                call.respondBadRequest("VALIDATION_ERROR", e.message ?: "Validation failed")
                return@post
            }

            call.respond(HttpStatusCode.Created, receipt)
        }

        get {
            val tenant = call.tenant()
            val tenantId = tenant.id
            val poId = call.parameters["po_id"]?.let {
                try {
                    UUID.fromString(it)
                } catch (e: Exception) {
                    call.respondBadRequest("INVALID_ID", "Invalid po_id format")
                    return@get
                }
            }
            val cursor = call.parameters["cursor"]
            val pageSize = call.parameters["page_size"]?.toIntOrNull()

            val result = goodsReceiptService.list(
                tenantId = tenantId,
                poId = poId,
                cursor = cursor,
                pageSize = pageSize,
            )
            call.respond(HttpStatusCode.OK, result)
        }

        get("/{id}") {
            val tenant = call.tenant()
            val tenantId = tenant.id
            val receiptId = try {
                UUID.fromString(call.parameters["id"])
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_ID", "Invalid goods receipt ID format")
                return@get
            }

            val receipt = goodsReceiptService.getById(tenantId, receiptId)
            if (receipt == null) {
                call.respondNotFound(
                    "GOODS_RECEIPT_NOT_FOUND",
                    "Goods receipt not found",
                )
                return@get
            }
            call.respond(HttpStatusCode.OK, receipt)
        }
    }
}
