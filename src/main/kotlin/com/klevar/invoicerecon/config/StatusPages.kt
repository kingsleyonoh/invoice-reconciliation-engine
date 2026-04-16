package com.klevar.invoicerecon.config

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.statuspages.*
import io.ktor.server.response.*

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory

private val logger = LoggerFactory.getLogger("StatusPages")

/**
 * Canonical error body. Every API error uses this shape.
 *
 * [requestId] is populated when available so clients and operators can
 * correlate a failing call with server logs.
 */
@Serializable
data class ErrorDetail(
    val code: String,
    val message: String,
    @SerialName("request_id") val requestId: String? = null,
    val details: Map<String, String>? = null,
)

@Serializable
data class ErrorResponse(
    val error: ErrorDetail,
)

fun Application.configureStatusPages() {
    install(StatusPages) {
        exception<IllegalArgumentException> { call, cause ->
            logger.warn("Bad request: ${cause.message}")
            call.respond(
                HttpStatusCode.BadRequest,
                ErrorResponse(
                    ErrorDetail(
                        code = "BAD_REQUEST",
                        message = cause.message ?: "Invalid request",
                        requestId = call.requestId(),
                    )
                )
            )
        }

        exception<IllegalStateException> { call, cause ->
            logger.warn("Conflict or state error: ${cause.message}")
            call.respond(
                HttpStatusCode.Conflict,
                ErrorResponse(
                    ErrorDetail(
                        code = "CONFLICT",
                        message = cause.message ?: "Resource state conflict",
                        requestId = call.requestId(),
                    )
                )
            )
        }

        exception<NoSuchElementException> { call, cause ->
            logger.debug("Not found: ${cause.message}")
            call.respond(
                HttpStatusCode.NotFound,
                ErrorResponse(
                    ErrorDetail(
                        code = "NOT_FOUND",
                        message = cause.message ?: "Resource not found",
                        requestId = call.requestId(),
                    )
                )
            )
        }

        exception<Throwable> { call, cause ->
            logger.error("Unhandled exception", cause)
            call.respond(
                HttpStatusCode.InternalServerError,
                ErrorResponse(
                    ErrorDetail(
                        code = "INTERNAL_ERROR",
                        message = "An unexpected error occurred",
                        requestId = call.requestId(),
                    )
                )
            )
        }

        status(HttpStatusCode.NotFound) { call, status ->
            call.respond(
                status,
                ErrorResponse(
                    ErrorDetail(
                        code = "NOT_FOUND",
                        message = "The requested resource was not found",
                        requestId = call.requestId(),
                    )
                )
            )
        }
    }
}
