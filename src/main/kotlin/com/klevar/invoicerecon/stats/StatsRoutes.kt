package com.klevar.invoicerecon.stats

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

import com.klevar.invoicerecon.auth.tenant

/**
 * Stats route: GET /api/stats
 *
 * Returns operational dashboard metrics for the authenticated tenant.
 */
fun Route.statsRoutes(
    statsService: StatsService = StatsService(),
) {
    /**
     * GET /api/stats
     * Response: { pending_invoices, match_rate_percent, open_discrepancies,
     *            avg_processing_ms, overdue_count, window_7d, window_30d }
     */
    get("/api/stats") {
        val tenant = call.tenant()
        val stats = statsService.generate(tenant.id)
        call.respond(HttpStatusCode.OK, stats)
    }
}
