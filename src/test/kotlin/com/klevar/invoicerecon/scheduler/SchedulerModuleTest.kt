package com.klevar.invoicerecon.scheduler

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Tests for SchedulerModule — coroutine-based job registration,
 * start/stop lifecycle, interval scheduling, and cron scheduling.
 */
class SchedulerModuleTest {

    @Nested
    inner class Lifecycle {

        @Test
        fun `start sets isRunning to true`() = runTest {
            val scheduler = SchedulerModule()
            assertFalse(scheduler.isRunning)

            scheduler.start()
            assertTrue(scheduler.isRunning)

            scheduler.stop()
        }

        @Test
        fun `stop sets isRunning to false`() = runTest {
            val scheduler = SchedulerModule()
            scheduler.start()
            assertTrue(scheduler.isRunning)

            scheduler.stop()
            assertFalse(scheduler.isRunning)
        }

        @Test
        fun `stop is idempotent`() = runTest {
            val scheduler = SchedulerModule()
            scheduler.start()
            scheduler.stop()
            scheduler.stop() // should not throw
            assertFalse(scheduler.isRunning)
        }

        @Test
        fun `start after stop restarts`() = runTest {
            val scheduler = SchedulerModule()
            scheduler.start()
            scheduler.stop()
            assertFalse(scheduler.isRunning)

            scheduler.start()
            assertTrue(scheduler.isRunning)

            scheduler.stop()
        }
    }

    @Nested
    inner class IntervalScheduling {

        @Test
        fun `scheduleAtFixedRate registers job by name`() = runTest {
            val scheduler = SchedulerModule()
            scheduler.start()

            scheduler.scheduleAtFixedRate("test-job", 60_000L) { /* no-op */ }

            assertTrue(scheduler.registeredJobs().contains("test-job"))
            scheduler.stop()
        }

        @Test
        fun `scheduleAtFixedRate executes block at least once`() = runBlocking {
            val scheduler = SchedulerModule()
            scheduler.start()

            var executed = false
            scheduler.scheduleAtFixedRate("exec-job", 50L) {
                executed = true
            }

            delay(200)
            assertTrue(executed, "Job should have executed at least once")
            scheduler.stop()
        }

        @Test
        fun `scheduleAtFixedRate executes block multiple times`() = runBlocking {
            val scheduler = SchedulerModule()
            scheduler.start()

            var count = 0
            scheduler.scheduleAtFixedRate("multi-job", 50L) {
                count++
            }

            delay(300)
            assertTrue(count >= 2, "Job should have executed at least twice, got $count")
            scheduler.stop()
        }
    }

    @Nested
    inner class CronScheduling {

        @Test
        fun `scheduleCron registers job by name`() = runTest {
            val scheduler = SchedulerModule()
            scheduler.start()

            scheduler.scheduleCron("cron-job", "0 8 * * *") { /* no-op */ }

            assertTrue(scheduler.registeredJobs().contains("cron-job"))
            scheduler.stop()
        }

        @Test
        fun `parseCronExpression parses valid expression`() {
            val cron = SchedulerModule.parseCronExpression("30 14 * * *")
            assertEquals(30, cron.minute)
            assertEquals(14, cron.hour)
        }

        @Test
        fun `parseCronExpression parses midnight cron`() {
            val cron = SchedulerModule.parseCronExpression("0 0 * * *")
            assertEquals(0, cron.minute)
            assertEquals(0, cron.hour)
        }
    }

    @Nested
    inner class ErrorIsolation {

        @Test
        fun `one failing job does not crash other jobs`() = runBlocking {
            val scheduler = SchedulerModule()
            scheduler.start()

            var healthyCount = 0

            scheduler.scheduleAtFixedRate("failing-job", 50L) {
                throw RuntimeException("intentional failure")
            }
            scheduler.scheduleAtFixedRate("healthy-job", 50L) {
                healthyCount++
            }

            delay(300)
            assertTrue(healthyCount >= 2, "Healthy job should still execute despite failing job")
            scheduler.stop()
        }
    }

    @Nested
    inner class JobRegistration {

        @Test
        fun `registeredJobs returns empty list initially`() {
            val scheduler = SchedulerModule()
            assertTrue(scheduler.registeredJobs().isEmpty())
        }

        @Test
        fun `registeredJobs returns all registered job names`() = runTest {
            val scheduler = SchedulerModule()
            scheduler.start()

            scheduler.scheduleAtFixedRate("job-a", 60_000L) {}
            scheduler.scheduleAtFixedRate("job-b", 60_000L) {}
            scheduler.scheduleCron("job-c", "0 8 * * *") {}

            val jobs = scheduler.registeredJobs()
            assertEquals(3, jobs.size)
            assertTrue(jobs.containsAll(listOf("job-a", "job-b", "job-c")))

            scheduler.stop()
        }
    }
}
