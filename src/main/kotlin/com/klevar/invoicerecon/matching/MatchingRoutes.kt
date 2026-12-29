package com.klevar.invoicerecon.matching

import java.util.UUID

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*

import kotlinx.datetime.Instant
import kotlinx.datetime.toJavaInstant
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import org.jetbrains.exposed.sql.SortOrder
import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.andWhere
import org.jetbrains.exposed.sql.or
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

import com.klevar.invoicerecon.auth.tenant
import com.klevar.invoicerecon.shared.CursorData
import com.klevar.invoicerecon.shared.PageResult
import com.klevar.invoicerecon.shared.Pagination
import com.klevar.invoicerecon.shared.respondBadRequest
import com.klevar.invoicerecon.shared.respondNotFound

/**
 * Matching REST API routes.
 *
 * Endpoints:
 * - POST /api/match/run — trigger matching
 * - GET /api/match/runs — paginated list of match runs
 * - GET /api/match/runs/:id — match run detail with results
 */
private const val MAX_INVOICE_IDS_PER_RUN = 500

fun Route.matchingRoutes(matchingEngine: MatchingEngine) {
    route("/api/match") {
        post("/run") {
            val tenant = call.tenant()
            val tenantId = UUID.fromString(tenant.id.toString())

            val request = try {
                call.receive<TriggerMatchRequest>()
            } catch (_: Exception) {
                call.respondBadRequest("INVALID_REQUEST", "Invalid request body")
                return@post
            }

            if (request.invoiceIds != null && request.invoiceIds.size > MAX_INVOICE_IDS_PER_RUN) {
                call.respondBadRequest(
                    "PAYLOAD_TOO_LARGE",
                    "invoice_ids must contain at most $MAX_INVOICE_IDS_PER_RUN items",
                )
                return@post
            }

            val invoiceIds = request.invoiceIds?.map { idStr ->
                try {
                    UUID.fromString(idStr)
                } catch (e: Exception) {
                    call.respondBadRequest(
                        "INVALID_ID",
                        "Invalid invoice ID format: $idStr",
                    )
                    return@post
                }
            }

            val result = matchingEngine.runMatching(
                tenantId = tenantId,
                invoiceIds = invoiceIds,
                triggerSource = TriggerSource.API,
            )

            call.respond(
                HttpStatusCode.OK,
                TriggerMatchResponse(matchRunId = result.matchRunId.toString()),
            )
        }

        get("/runs") {
            val tenant = call.tenant()
            val tenantId = UUID.fromString(tenant.id.toString())
            val status = call.parameters["status"]
            val cursor = call.parameters["cursor"]
            val pageSize = call.parameters["page_size"]?.toIntOrNull()

            val result = listMatchRuns(tenantId, status, cursor, pageSize)
            call.respond(HttpStatusCode.OK, result)
        }

        get("/runs/{id}") {
            val tenant = call.tenant()
            val tenantId = UUID.fromString(tenant.id.toString())

            val runId = try {
                UUID.fromString(call.parameters["id"])
            } catch (e: Exception) {
                call.respondBadRequest("INVALID_ID", "Invalid match run ID format")
                return@get
            }

            val detail = getMatchRunDetail(tenantId, runId)
            if (detail == null) {
                call.respondNotFound(
                    "MATCH_RUN_NOT_FOUND",
                    "Match run not found",
                )
                return@get
            }
            call.respond(HttpStatusCode.OK, detail)
        }
    }
}

/** Lists match runs with optional status filter and cursor pagination. */
private suspend fun listMatchRuns(
    tenantId: UUID,
    status: String?,
    cursor: String?,
    pageSize: Int?,
): PageResult<MatchRun> {
    val size = Pagination.clampPageSize(pageSize)
    val cursorData: CursorData? = Pagination.decodeCursorOrNull(cursor)

    return newSuspendedTransaction {
        val query = MatchRunTable.selectAll()
            .where { MatchRunTable.tenantId eq tenantId }

        if (!status.isNullOrBlank()) {
            query.andWhere { MatchRunTable.status eq status }
        }

        if (cursorData != null) {
            val cursorInstant = cursorData.createdAt.toJavaInstant()
                .atOffset(java.time.ZoneOffset.UTC)
            val cursorId = UUID.fromString(cursorData.id)
            query.andWhere {
                (MatchRunTable.createdAt less cursorInstant) or
                    ((MatchRunTable.createdAt eq cursorInstant) and
                        (MatchRunTable.id less cursorId))
            }
        }

        query.orderBy(MatchRunTable.createdAt, SortOrder.DESC)
            .orderBy(MatchRunTable.id, SortOrder.DESC)
            .limit(size + 1)

        val rows = query.toList()
        val hasMore = rows.size > size
        val items = rows.take(size).map { row ->
            MatchRun(
                id = row[MatchRunTable.id].toString(),
                tenantId = row[MatchRunTable.tenantId].toString(),
                status = row[MatchRunTable.status],
                triggerSource = row[MatchRunTable.triggerSource],
                invoicesProcessed = row[MatchRunTable.invoicesProcessed],
                linesMatched = row[MatchRunTable.linesMatched],
                linesUnmatched = row[MatchRunTable.linesUnmatched],
                discrepanciesFound = row[MatchRunTable.discrepanciesFound],
                avgConfidence = row[MatchRunTable.avgConfidence]?.toPlainString(),
                durationMs = row[MatchRunTable.durationMs],
                errorMessage = row[MatchRunTable.errorMessage],
                startedAt = row[MatchRunTable.startedAt].toInstant().toString(),
                completedAt = row[MatchRunTable.completedAt]?.toInstant()?.toString(),
                createdAt = row[MatchRunTable.createdAt].toInstant().toString(),
            )
        }

        val nextCursor = if (hasMore && items.isNotEmpty()) {
            val last = items.last()
            Pagination.encodeCursor(
                createdAt = Instant.parse(last.createdAt),
                id = last.id,
            )
        } else null

        PageResult(items = items, nextCursor = nextCursor, hasMore = hasMore)
    }
}

/** Gets a match run with all its match results. */
private suspend fun getMatchRunDetail(
    tenantId: UUID,
    runId: UUID,
): MatchRunDetail? = newSuspendedTransaction {
    val runRow = MatchRunTable.selectAll()
        .where {
            (MatchRunTable.id eq runId) and (MatchRunTable.tenantId eq tenantId)
        }
        .singleOrNull() ?: return@newSuspendedTransaction null

    val matchResults = MatchResultTable.selectAll()
        .where {
            (MatchResultTable.matchRunId eq runId) and
                (MatchResultTable.tenantId eq tenantId)
        }
        .map { row ->
            MatchResult(
                id = row[MatchResultTable.id].toString(),
                tenantId = row[MatchResultTable.tenantId].toString(),
                matchRunId = row[MatchResultTable.matchRunId].toString(),
                invoiceLineId = row[MatchResultTable.invoiceLineId].toString(),
                poLineId = row[MatchResultTable.poLineId]?.toString(),
                receiptLineId = row[MatchResultTable.receiptLineId]?.toString(),
                matchType = row[MatchResultTable.matchType],
                confidence = row[MatchResultTable.confidence].toPlainString(),
                scoreBreakdown = row[MatchResultTable.scoreBreakdown],
                quantityDelta = row[MatchResultTable.quantityDelta].toPlainString(),
                priceDelta = row[MatchResultTable.priceDelta],
                amountDelta = row[MatchResultTable.amountDelta],
                createdAt = row[MatchResultTable.createdAt].toInstant().toString(),
                updatedAt = row[MatchResultTable.updatedAt].toInstant().toString(),
            )
        }

    MatchRunDetail(
        id = runRow[MatchRunTable.id].toString(),
        tenantId = runRow[MatchRunTable.tenantId].toString(),
        status = runRow[MatchRunTable.status],
        triggerSource = runRow[MatchRunTable.triggerSource],
        invoicesProcessed = runRow[MatchRunTable.invoicesProcessed],
        linesMatched = runRow[MatchRunTable.linesMatched],
        linesUnmatched = runRow[MatchRunTable.linesUnmatched],
        discrepanciesFound = runRow[MatchRunTable.discrepanciesFound],
        avgConfidence = runRow[MatchRunTable.avgConfidence]?.toPlainString(),
        durationMs = runRow[MatchRunTable.durationMs],
        errorMessage = runRow[MatchRunTable.errorMessage],
        startedAt = runRow[MatchRunTable.startedAt].toInstant().toString(),
        completedAt = runRow[MatchRunTable.completedAt]?.toInstant()?.toString(),
        createdAt = runRow[MatchRunTable.createdAt].toInstant().toString(),
        matchResults = matchResults,
    )
}

// -- Request/Response DTOs --

@Serializable
data class TriggerMatchRequest(
    @SerialName("invoice_ids") val invoiceIds: List<String>? = null,
)

@Serializable
data class TriggerMatchResponse(
    @SerialName("match_run_id") val matchRunId: String,
)

@Serializable
data class MatchRunDetail(
    val id: String,
    @SerialName("tenant_id") val tenantId: String,
    val status: String,
    @SerialName("trigger_source") val triggerSource: String,
    @SerialName("invoices_processed") val invoicesProcessed: Int,
    @SerialName("lines_matched") val linesMatched: Int,
    @SerialName("lines_unmatched") val linesUnmatched: Int,
    @SerialName("discrepancies_found") val discrepanciesFound: Int,
    @SerialName("avg_confidence") val avgConfidence: String? = null,
    @SerialName("duration_ms") val durationMs: Int? = null,
    @SerialName("error_message") val errorMessage: String? = null,
    @SerialName("started_at") val startedAt: String,
    @SerialName("completed_at") val completedAt: String? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("match_results") val matchResults: List<MatchResult> = emptyList(),
)
