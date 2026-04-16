package com.klevar.invoicerecon.shared

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*

import com.klevar.invoicerecon.config.ErrorDetail
import com.klevar.invoicerecon.config.ErrorResponse
import com.klevar.invoicerecon.config.requestId

/**
 * Standard error response helpers.
 *
 * All API errors follow the format: `{ "error": { "code": "...", "message": "...", "details": { ... } } }`
 * The canonical types are defined in config/StatusPages.kt; these helpers simplify
 * ad-hoc error responses inside route handlers.
 *
 * Pattern:
 *   call.respondBadRequest("INVALID_AMOUNT", "Amount must be positive")
 *   call.respondNotFound("VENDOR_NOT_FOUND", "Vendor with id 123 not found")
 *   call.respondConflict("DUPLICATE_INVOICE", "Invoice already exists", mapOf("existing_id" to existingId))
 */

/**
 * Respond with 400 Bad Request.
 */
suspend fun ApplicationCall.respondBadRequest(
    code: String,
    message: String,
    details: Map<String, String>? = null,
) {
    respond(
        HttpStatusCode.BadRequest,
        ErrorResponse(ErrorDetail(code = code, message = message, requestId = requestId(), details = details))
    )
}

/**
 * Respond with 404 Not Found.
 */
suspend fun ApplicationCall.respondNotFound(
    code: String,
    message: String,
    details: Map<String, String>? = null,
) {
    respond(
        HttpStatusCode.NotFound,
        ErrorResponse(ErrorDetail(code = code, message = message, requestId = requestId(), details = details))
    )
}

/**
 * Respond with 409 Conflict.
 */
suspend fun ApplicationCall.respondConflict(
    code: String,
    message: String,
    details: Map<String, String>? = null,
) {
    respond(
        HttpStatusCode.Conflict,
        ErrorResponse(ErrorDetail(code = code, message = message, requestId = requestId(), details = details))
    )
}

/**
 * Respond with 403 Forbidden.
 */
suspend fun ApplicationCall.respondForbidden(
    code: String,
    message: String,
    details: Map<String, String>? = null,
) {
    respond(
        HttpStatusCode.Forbidden,
        ErrorResponse(ErrorDetail(code = code, message = message, requestId = requestId(), details = details))
    )
}

/**
 * Respond with 401 Unauthorized.
 */
suspend fun ApplicationCall.respondUnauthorized(
    code: String = "UNAUTHORIZED",
    message: String = "Authentication required",
) {
    respond(
        HttpStatusCode.Unauthorized,
        ErrorResponse(ErrorDetail(code = code, message = message, requestId = requestId()))
    )
}

/**
 * Respond with 422 Unprocessable Entity (validation errors).
 */
suspend fun ApplicationCall.respondValidationError(
    message: String,
    fieldErrors: Map<String, String>,
) {
    respond(
        HttpStatusCode.UnprocessableEntity,
        ErrorResponse(
            ErrorDetail(
                code = "VALIDATION_ERROR",
                message = message,
                requestId = requestId(),
                details = fieldErrors,
            )
        )
    )
}
