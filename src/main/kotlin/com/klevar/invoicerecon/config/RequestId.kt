package com.klevar.invoicerecon.config

import java.util.UUID

import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.util.*

import org.slf4j.MDC

/**
 * Request ID correlation plugin.
 *
 * Sets a unique ID on every call so logs, traces, and error responses
 * can be linked back to a single HTTP request.
 *
 * Behaviour:
 *   1. If the inbound request carries `X-Request-ID`, use that value.
 *   2. Otherwise generate a new UUID.
 *   3. Store it in call attributes for later retrieval via [ApplicationCall.requestId].
 *   4. Echo it back in the response as `X-Request-ID`.
 *   5. Push it into SLF4J MDC under the `requestId` key so logback patterns
 *      (`%X{requestId}`) include it.
 */

/** Header name used to receive and emit the request ID. */
const val REQUEST_ID_HEADER = "X-Request-ID"

/** MDC key. Matches `%X{requestId}` in logback.xml patterns. */
const val REQUEST_ID_MDC_KEY = "requestId"

private val RequestIdKey = AttributeKey<String>("requestId")

/**
 * Returns the request ID for the current call, generating one if missing.
 * Never returns null — guarantees correlation even if the plugin was skipped.
 */
fun ApplicationCall.requestId(): String {
    attributes.getOrNull(RequestIdKey)?.let { return it }
    val fresh = UUID.randomUUID().toString()
    attributes.put(RequestIdKey, fresh)
    return fresh
}

/**
 * Installs the request ID interceptor at the earliest pipeline phase.
 * Must be called before any handler that logs or responds.
 */
fun Application.configureRequestId() {
    intercept(ApplicationCallPipeline.Setup) {
        val inbound = call.request.header(REQUEST_ID_HEADER)?.trim()
        val requestId = if (!inbound.isNullOrEmpty()) inbound else UUID.randomUUID().toString()

        call.attributes.put(RequestIdKey, requestId)
        call.response.header(REQUEST_ID_HEADER, requestId)

        MDC.put(REQUEST_ID_MDC_KEY, requestId)
        try {
            proceed()
        } finally {
            MDC.remove(REQUEST_ID_MDC_KEY)
        }
    }
}
