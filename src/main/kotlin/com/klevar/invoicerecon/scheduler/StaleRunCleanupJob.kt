package com.klevar.invoicerecon.scheduler

import kotlinx.datetime.Clock
import kotlinx.datetime.toJavaInstant

import org.jetbrains.exposed.sql.and
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction
import org.jetbrains.exposed.sql.update

import org.slf4j.LoggerFactory

import com.klevar.invoicerecon.matching.MatchRunTable
import com.klevar.invoicerecon.matching.RunStatus

/**
 * Scheduled job: finds stale match_runs and marks them as failed.
 *
 * Runs every 5 minutes (configured in Application.kt).
 * A run is considered stale if:
 *   - status = 'running'
 *   - started_at < (now - STALE_THRESHOLD_MINUTES)
 *
 * For each stale run:
 *   1. Sets status to 'failed'
 *   2. Sets error_message to "timeout — stale run cleaned up"
 *   3. Sets completed_at to now()
 *
 * Logs the count of cleaned up runs.
 */
class StaleRunCleanupJob(
    private val staleThresholdMinutes: Int = DEFAULT_STALE_THRESHOLD_MINUTES,
) {

    private val logger = LoggerFactory.getLogger(StaleRunCleanupJob::class.java)

    /**
     * Scans for stale running match runs and marks them as failed.
     */
    suspend fun execute() {
        logger.info("StaleRunCleanupJob started")

        try {
            val cleanedUp = cleanupStaleRuns()

            if (cleanedUp == 0) {
                logger.info("StaleRunCleanupJob: no stale runs found")
            } else {
                logger.info("StaleRunCleanupJob completed: {} stale runs cleaned up", cleanedUp)
            }
        } catch (e: Exception) {
            logger.error("StaleRunCleanupJob failed: {}", e.message, e)
        }
    }

    private suspend fun cleanupStaleRuns(): Int {
        return newSuspendedTransaction {
            val now = Clock.System.now().toJavaInstant().atOffset(java.time.ZoneOffset.UTC)
            val threshold = now.minusMinutes(staleThresholdMinutes.toLong())

            // Find stale running runs
            val staleRuns = MatchRunTable.selectAll()
                .where {
                    (MatchRunTable.status eq RunStatus.RUNNING)
                }
                .toList()
                .filter { row ->
                    row[MatchRunTable.startedAt].toInstant().isBefore(threshold.toInstant())
                }

            // Mark each as failed
            for (row in staleRuns) {
                val runId = row[MatchRunTable.id]
                MatchRunTable.update(
                    where = { MatchRunTable.id eq runId }
                ) {
                    it[status] = RunStatus.FAILED
                    it[errorMessage] = TIMEOUT_MESSAGE
                    it[completedAt] = now
                }
            }

            staleRuns.size
        }
    }

    companion object {
        private const val DEFAULT_STALE_THRESHOLD_MINUTES = 10
        internal const val TIMEOUT_MESSAGE = "timeout \u2014 stale run cleaned up"
    }
}
