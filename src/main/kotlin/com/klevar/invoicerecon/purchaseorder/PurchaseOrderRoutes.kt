package com.klevar.invoicerecon.purchaseorder

import java.util.UUID

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName

import com.klevar.invoicerecon.auth.tenant
import com.klevar.invoicerecon.config.ErrorDetail
import com.klevar.invoicerecon.config.ErrorResponse
import com.klevar.invoicerecon.shared.MAX_CSV_UPLOAD_BYTES
import com.klevar.invoicerecon.shared.enforceCsvUploadLimit
import com.klevar.invoicerecon.shared.readBytesLimited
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
/** Response DTO for successful CSV import. */
@Serializable
data class CsvImportResponse(
    val imported: Int,
)

fun Route.purchaseOrderRoutes(
    purchaseOrderService: PurchaseOrderService,
    csvImporter: PurchaseOrderCsvImporter = PurchaseOrderCsvImporter(purchaseOrderService),
) {
    route("/api/purchase-orders") {
        post("/import") {
            val tenant = call.tenant()
            val tenantId = tenant.id

            if (!call.enforceCsvUploadLimit()) return@post

            val multipart = call.receiveMultipart()
            var fileBytes: ByteArray? = null
            var oversized = false

            multipart.forEachPart { part ->
                try {
                    if (part is PartData.FileItem && part.name == "file" && !oversized) {
                        val read = part.streamProvider().use { it.readBytesLimited(MAX_CSV_UPLOAD_BYTES) }
                        if (read == null) {
                            oversized = true
                        } else {
                            fileBytes = read
                        }
                    }
                } finally {
                    part.dispose()
                }
            }

            if (oversized) {
                call.respond(
                    HttpStatusCode.PayloadTooLarge,
                    ErrorResponse(
                        ErrorDetail(
                            code = "PAYLOAD_TOO_LARGE",
                            message = "CSV upload exceeds $MAX_CSV_UPLOAD_BYTES bytes limit",
                        )
                    )
                )
                return@post
            }

            if (fileBytes == null || fileBytes!!.isEmpty()) {
                call.respondBadRequest("INVALID_REQUEST", "No file provided or file is empty")
                return@post
            }

            try {
                val result = csvImporter.import(tenantId, fileBytes!!.inputStream())
                call.respond(HttpStatusCode.OK, CsvImportResponse(imported = result.imported))
            } catch (e: CsvImportException) {
                val details = e.errors.associate { err ->
                    "row_${err.row}_${err.field}" to err.message
                }
                call.respond(
                    HttpStatusCode.BadRequest,
                    ErrorResponse(
                        ErrorDetail(
                            code = "IMPORT_FAILED",
                            message = "CSV import failed with ${e.errors.size} error(s)",
                            details = details,
                        )
                    )
                )
            } catch (e: IllegalArgumentException) {
                call.respond(
                    HttpStatusCode.BadRequest,
                    ErrorResponse(
                        ErrorDetail(
                            code = "IMPORT_FAILED",
                            message = e.message ?: "Import failed",
                        )
                    )
                )
            }
        }

        post {
            val tenant = call.tenant()
            val tenantId = tenant.id

            val request = try {
                call.receive<CreatePurchaseOrderRequest>()
            } catch (_: Exception) {
                call.respondBadRequest("INVALID_REQUEST", "Invalid request body")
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
            } catch (_: Exception) {
                call.respondBadRequest("INVALID_REQUEST", "Invalid request body")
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
