package com.klevar.invoicerecon.shared

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*

import com.klevar.invoicerecon.config.ErrorDetail
import com.klevar.invoicerecon.config.ErrorResponse

/**
 * Maximum allowed size for CSV upload requests.
 * 10 MB is ~200k rows of typical invoice/PO data — well above legitimate use.
 */
const val MAX_CSV_UPLOAD_BYTES: Long = 10L * 1024L * 1024L

/**
 * Checks the Content-Length header against [MAX_CSV_UPLOAD_BYTES].
 *
 * Returns true if the request is within the limit (caller should proceed).
 * Returns false and responds with 413 Payload Too Large if oversized.
 *
 * Content-Length spoofing is mitigated because streaming readers will
 * still stop at the transport-level limit; this check is the first line
 * of defense against cheap DoS attempts.
 *
 * Usage:
 *   post("/import") {
 *       if (!call.enforceCsvUploadLimit()) return@post
 *       val multipart = call.receiveMultipart()
 *       ...
 *   }
 */
suspend fun ApplicationCall.enforceCsvUploadLimit(
    maxBytes: Long = MAX_CSV_UPLOAD_BYTES,
): Boolean {
    val contentLength = request.headers[HttpHeaders.ContentLength]?.toLongOrNull() ?: 0L
    if (contentLength > maxBytes) {
        respond(
            HttpStatusCode.PayloadTooLarge,
            ErrorResponse(
                ErrorDetail(
                    code = "PAYLOAD_TOO_LARGE",
                    message = "CSV upload exceeds $maxBytes bytes limit",
                )
            )
        )
        return false
    }
    return true
}
