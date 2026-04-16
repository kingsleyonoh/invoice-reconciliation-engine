package com.klevar.invoicerecon.reporting

import java.util.UUID

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

import kotlinx.datetime.LocalDate

import com.klevar.invoicerecon.auth.tenant
import com.klevar.invoicerecon.shared.respondBadRequest

/**
 * Report routes: aging, vendor performance, match summary.
 *
 * All endpoints require tenant auth via X-API-Key header.
 */
fun Route.reportRoutes(
    agingService: AgingReportService = AgingReportService(),
    vendorPerformanceService: VendorPerformanceReportService = VendorPerformanceReportService(),
    matchSummaryService: MatchSummaryReportService = MatchSummaryReportService(),
) {
    route("/api/reports") {

        /**
         * GET /api/reports/aging
         * Query params: vendor_id?, as_of? (date, default today)
         */
        get("/aging") {
            val tenant = call.tenant()

            val vendorId = call.parameters["vendor_id"]?.let {
                try {
                    UUID.fromString(it)
                } catch (e: IllegalArgumentException) {
                    call.respondBadRequest("INVALID_VENDOR_ID", "Invalid vendor_id format")
                    return@get
                }
            }

            val asOf = call.parameters["as_of"]?.let {
                try {
                    LocalDate.parse(it)
                } catch (e: Exception) {
                    call.respondBadRequest("INVALID_DATE", "Invalid as_of date format. Use YYYY-MM-DD")
                    return@get
                }
            }

            val report = if (asOf != null) {
                agingService.generate(tenant.id, vendorId, asOf)
            } else {
                agingService.generate(tenant.id, vendorId)
            }

            call.respond(HttpStatusCode.OK, report)
        }

        /**
         * GET /api/reports/vendor-performance
         * Query params: from?, to? (dates)
         */
        get("/vendor-performance") {
            val tenant = call.tenant()

            val from = call.parameters["from"]?.let {
                try {
                    LocalDate.parse(it)
                } catch (e: Exception) {
                    call.respondBadRequest("INVALID_DATE", "Invalid from date format. Use YYYY-MM-DD")
                    return@get
                }
            }

            val to = call.parameters["to"]?.let {
                try {
                    LocalDate.parse(it)
                } catch (e: Exception) {
                    call.respondBadRequest("INVALID_DATE", "Invalid to date format. Use YYYY-MM-DD")
                    return@get
                }
            }

            val report = vendorPerformanceService.generate(tenant.id, from, to)
            call.respond(HttpStatusCode.OK, report)
        }

        /**
         * GET /api/reports/match-summary
         * Query params: from?, to? (dates)
         */
        get("/match-summary") {
            val tenant = call.tenant()

            val from = call.parameters["from"]?.let {
                try {
                    LocalDate.parse(it)
                } catch (e: Exception) {
                    call.respondBadRequest("INVALID_DATE", "Invalid from date format. Use YYYY-MM-DD")
                    return@get
                }
            }

            val to = call.parameters["to"]?.let {
                try {
                    LocalDate.parse(it)
                } catch (e: Exception) {
                    call.respondBadRequest("INVALID_DATE", "Invalid to date format. Use YYYY-MM-DD")
                    return@get
                }
            }

            val report = matchSummaryService.generate(tenant.id, from, to)
            call.respond(HttpStatusCode.OK, report)
        }
    }
}
