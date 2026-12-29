package com.klevar.invoicerecon.invoice

import java.util.UUID

import io.ktor.http.*
import io.ktor.http.content.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

import kotlinx.serialization.Serializable

import com.klevar.invoicerecon.auth.tenant
import com.klevar.invoicerecon.config.ErrorDetail
import com.klevar.invoicerecon.config.ErrorResponse
import com.klevar.invoicerecon.purchaseorder.CsvImportException
import com.klevar.invoicerecon.shared.MAX_CSV_UPLOAD_BYTES
import com.klevar.invoicerecon.shared.enforceCsvUploadLimit
import com.klevar.invoicerecon.shared.readBytesLimited
import com.klevar.invoicerecon.shared.respondBadRequest
import com.klevar.invoicerecon.shared.respondConflict
import com.klevar.invoicerecon.shared.respondNotFound

/**
 * Invoice REST API routes.
 *
 * Endpoints:
 * - POST /api/invoices — create invoice with lines
 * - POST /api/invoices/import — CSV import (multipart)
 * - GET /api/invoices — paginated list with filters
 * - GET /api/invoices/:id — detail with lines + match status
 * - PATCH /api/invoices/:id/status — update status
 *
 * All endpoints require X-API-Key authentication.
 */

/** Response DTO for successful invoice CSV import. */
@Serializable
data class InvoiceCsvImportResponse(
    val imported: Int,
)

fun Route.invoiceRoutes(
    invoiceService: InvoiceService,
    csvImporter: InvoiceCsvImporter = InvoiceCsvImporter(invoiceService),
) {
    route("/api/invoices") {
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
                call.respond(HttpStatusCode.OK, InvoiceCsvImportResponse(imported = result.imported))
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
                call.receive<CreateInvoiceRequest>()
            } catch (_: Exception) {
                call.respondBadRequest("INVALID_REQUEST", "Invalid request body")
                return@post
            }

            val invoice = try {
                invoiceService.create(tenantId, request)
            } catch (e: DuplicateInvoiceException) {
                call.respondConflict(
                    "DUPLICATE_INVOICE",
                    e.message ?: "Duplicate invoice",
                    mapOf("existing_id" to e.existingInvoiceId),
                )
                return@post
            } catch (e: IllegalArgumentException) {
                call.respondBadRequest("VALIDATION_ERROR", e.message ?: "Validation failed")
                return@post
            }

            call.respond(HttpStatusCode.Created, invoice)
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
            val from = call.parameters["from"]
            val to = call.parameters["to"]
            val cursor = call.parameters["cursor"]
            val pageSize = call.parameters["page_size"]?.toIntOrNull()

            val result = invoiceService.list(
                tenantId = tenantId,
                vendorId = vendorId,
                status = status,
                from = from,
                to = to,
                cursor = cursor,
                pageSize = pageSize,
            )
            call.respond(HttpStatusCode.OK, result)
        }

        get("/{id}") {
            val tenant = call.tenant()
            val tenantId = tenant.id
            val invoiceId = try {
                UUID.fromString(call.parameters["id"])
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_ID", "Invalid invoice ID format")
                return@get
            }

            val invoice = invoiceService.getById(tenantId, invoiceId)
            if (invoice == null) {
                call.respondNotFound("INVOICE_NOT_FOUND", "Invoice not found")
                return@get
            }
            call.respond(HttpStatusCode.OK, invoice)
        }

        patch("/{id}/status") {
            val tenant = call.tenant()
            val tenantId = tenant.id
            val invoiceId = try {
                UUID.fromString(call.parameters["id"])
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_ID", "Invalid invoice ID format")
                return@patch
            }

            val request = try {
                call.receive<UpdateInvoiceStatusRequest>()
            } catch (_: Exception) {
                call.respondBadRequest("INVALID_REQUEST", "Invalid request body")
                return@patch
            }

            val invoice = try {
                invoiceService.updateStatus(tenantId, invoiceId, request.status)
            } catch (e: NoSuchElementException) {
                call.respondNotFound("INVOICE_NOT_FOUND", e.message ?: "Invoice not found")
                return@patch
            } catch (e: IllegalStateException) {
                call.respondConflict(
                    "INVALID_STATUS_TRANSITION",
                    e.message ?: "Invalid status transition",
                )
                return@patch
            }

            call.respond(HttpStatusCode.OK, invoice)
        }
    }
}
