package com.klevar.invoicerecon.vendor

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
 * Vendor REST API routes.
 *
 * Endpoints:
 * - POST /api/vendors — create vendor
 * - GET /api/vendors — list vendors (paginated, searchable)
 * - GET /api/vendors/:id — get vendor by ID
 * - PUT /api/vendors/:id — update vendor
 *
 * All endpoints require X-API-Key authentication.
 */
fun Route.vendorRoutes(vendorService: VendorService) {
    route("/api/vendors") {
        post {
            val tenant = call.tenant()
            val request = try {
                call.receive<CreateVendorRequest>()
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_REQUEST", "Invalid request body: ${e.message}")
                return@post
            }

            if (request.name.isBlank()) {
                call.respondBadRequest("INVALID_REQUEST", "Vendor name must not be blank")
                return@post
            }

            val vendor = vendorService.create(UUID.fromString(tenant.id.toString()), request)
            call.respond(HttpStatusCode.Created, vendor)
        }

        get {
            val tenant = call.tenant()
            val tenantId = UUID.fromString(tenant.id.toString())
            val search = call.parameters["search"]
            val active = call.parameters["active"]?.toBooleanStrictOrNull()
            val cursor = call.parameters["cursor"]
            val pageSize = call.parameters["page_size"]?.toIntOrNull()

            val result = vendorService.list(
                tenantId = tenantId,
                search = search,
                active = active,
                cursor = cursor,
                pageSize = pageSize,
            )
            call.respond(HttpStatusCode.OK, result)
        }

        get("/{id}") {
            val tenant = call.tenant()
            val tenantId = UUID.fromString(tenant.id.toString())
            val vendorId = try {
                UUID.fromString(call.parameters["id"])
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_ID", "Invalid vendor ID format")
                return@get
            }

            val vendor = vendorService.getById(tenantId, vendorId)
            if (vendor == null) {
                call.respondNotFound("VENDOR_NOT_FOUND", "Vendor not found")
                return@get
            }
            call.respond(HttpStatusCode.OK, vendor)
        }

        put("/{id}") {
            val tenant = call.tenant()
            val tenantId = UUID.fromString(tenant.id.toString())
            val vendorId = try {
                UUID.fromString(call.parameters["id"])
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_ID", "Invalid vendor ID format")
                return@put
            }

            val request = try {
                call.receive<UpdateVendorRequest>()
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_REQUEST", "Invalid request body: ${e.message}")
                return@put
            }

            val vendor = vendorService.update(tenantId, vendorId, request)
            if (vendor == null) {
                call.respondNotFound("VENDOR_NOT_FOUND", "Vendor not found")
                return@put
            }
            call.respond(HttpStatusCode.OK, vendor)
        }
    }
}
