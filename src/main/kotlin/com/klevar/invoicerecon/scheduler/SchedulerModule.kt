package com.klevar.invoicerecon.scheduler

import java.util.concurrent.ConcurrentHashMap

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

import kotlinx.datetime.Clock
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime

import org.slf4j.LoggerFactory

/**
 * Coroutine-based job scheduler for background tasks.
 *
 * Registers jobs with interval-based or cron-like scheduling.
 * Each job runs in its own coroutine with error isolation
 * (one job failure does not affect others).
 *
 * Lifecycle: call [start] on app startup, [stop] on shutdown.
 */
class SchedulerModule {

    private val logger = LoggerFactory.getLogger(SchedulerModule::class.java)

    private var scope: CoroutineScope? = null
    private val jobs = ConcurrentHashMap<String, Job>()

    @Volatile
    var isRunning: Boolean = false
        private set

    /** Starts the scheduler, creating a new coroutine scope. */
    fun start() {
        if (isRunning) return
        scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        isRunning = true
        logger.info("Scheduler started")
    }

    /** Stops the scheduler, cancelling all running jobs. */
    fun stop() {
        if (!isRunning) return
        scope?.cancel()
        scope = null
        jobs.clear()
        isRunning = false
        logger.info("Scheduler stopped")
    }

    /** Returns the names of all registered jobs. */
    fun registeredJobs(): List<String> = jobs.keys.toList()

    /**
     * Schedules a block to run at a fixed interval.
     *
     * @param name Unique job name for logging and tracking
     * @param intervalMs Interval between executions in milliseconds
     * @param block The suspend function to execute
     */
    fun scheduleAtFixedRate(name: String, intervalMs: Long, block: suspend () -> Unit) {
        val currentScope = scope ?: run {
            logger.warn("Scheduler not started, cannot schedule job: {}", name)
            return
        }

        val job = currentScope.launch {
            logger.info("Job '{}' started with interval {}ms", name, intervalMs)
            while (isActive) {
                try {
                    block()
                } catch (e: Exception) {
                    logger.error("Job '{}' failed: {}", name, e.message, e)
                }
                delay(intervalMs)
            }
        }
        jobs[name] = job
    }

    /**
     * Schedules a block to run on a cron-like schedule (hour/minute matching).
     *
     * Checks every 60 seconds whether the current UTC time matches the
     * cron expression. Executes the block when it does.
     *
     * @param name Unique job name for logging and tracking
     * @param cronExpr Cron expression in "minute hour * * *" format
     * @param block The suspend function to execute
     */
    fun scheduleCron(name: String, cronExpr: String, block: suspend () -> Unit) {
        val currentScope = scope ?: run {
            logger.warn("Scheduler not started, cannot schedule cron job: {}", name)
            return
        }

        val cron = parseCronExpression(cronExpr)

        val job = currentScope.launch {
            logger.info(
                "Cron job '{}' started: minute={} hour={}",
                name, cron.minute, cron.hour,
            )
            var lastExecutedMinute = -1
            while (isActive) {
                try {
                    val now = Clock.System.now()
                        .toLocalDateTime(TimeZone.UTC)
                    val currentMinute = now.hour * 60 + now.minute

                    if (now.hour == cron.hour &&
                        now.minute == cron.minute &&
                        currentMinute != lastExecutedMinute
                    ) {
                        logger.info("Cron job '{}' triggered at {}:{}", name, now.hour, now.minute)
                        block()
                        lastExecutedMinute = currentMinute
                    }
                } catch (e: Exception) {
                    logger.error("Cron job '{}' failed: {}", name, e.message, e)
                }
                delay(CRON_CHECK_INTERVAL_MS)
            }
        }
        jobs[name] = job
    }

    /** Parsed cron expression with minute and hour fields. */
    data class CronExpression(val minute: Int, val hour: Int)

    companion object {
        private const val CRON_CHECK_INTERVAL_MS = 60_000L

        /**
         * Parses a simple cron expression: "minute hour * * *".
         * Only supports specific minute and hour values (not wildcards).
         */
        fun parseCronExpression(cronExpr: String): CronExpression {
            val parts = cronExpr.trim().split("\\s+".toRegex())
            require(parts.size >= 2) {
                "Cron expression must have at least minute and hour: '$cronExpr'"
            }
            val minute = parts[0].toIntOrNull()
                ?: throw IllegalArgumentException("Invalid cron minute: '${parts[0]}'")
            val hour = parts[1].toIntOrNull()
                ?: throw IllegalArgumentException("Invalid cron hour: '${parts[1]}'")
            require(minute in 0..59) { "Cron minute must be 0-59: $minute" }
            require(hour in 0..23) { "Cron hour must be 0-23: $hour" }
            return CronExpression(minute = minute, hour = hour)
        }
    }
}
