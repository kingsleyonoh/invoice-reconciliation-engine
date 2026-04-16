package com.klevar.invoicerecon.ecosystem

import java.util.concurrent.atomic.AtomicLong

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

import kotlinx.coroutines.test.runTest

import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test

/**
 * Tests for CircuitBreaker -- state transitions, failure counting,
 * recovery via half-open, and call blocking when open.
 */
class CircuitBreakerTest {

    /** A controllable clock for deterministic tests. */
    private val currentTime = AtomicLong(1000L)
    private val testClock: () -> Long = { currentTime.get() }

    private fun advanceTime(ms: Long) {
        currentTime.addAndGet(ms)
    }

    @Nested
    inner class InitialState {

        @Test
        fun `starts in CLOSED state`() {
            val cb = CircuitBreaker(name = "test", failureThreshold = 5, clock = testClock)
            assertEquals(CircuitBreakerState.CLOSED, cb.state)
        }

        @Test
        fun `allows calls when closed`() = runTest {
            val cb = CircuitBreaker(name = "test", failureThreshold = 5, clock = testClock)
            var called = false
            val result = cb.execute { called = true; "success" }
            assertTrue(called)
            assertEquals("success", result.getOrNull())
        }
    }

    @Nested
    inner class FailureTracking {

        @Test
        fun `stays closed when failures below threshold`() = runTest {
            val cb = CircuitBreaker(name = "test", failureThreshold = 5, clock = testClock)

            repeat(4) {
                cb.execute<String> { throw RuntimeException("fail $it") }
            }

            assertEquals(CircuitBreakerState.CLOSED, cb.state)
        }

        @Test
        fun `opens after reaching failure threshold`() = runTest {
            val cb = CircuitBreaker(name = "test", failureThreshold = 5, clock = testClock)

            repeat(5) {
                cb.execute<String> { throw RuntimeException("fail $it") }
            }

            assertEquals(CircuitBreakerState.OPEN, cb.state)
        }

        @Test
        fun `resets failure count on success`() = runTest {
            val cb = CircuitBreaker(name = "test", failureThreshold = 5, clock = testClock)

            // 4 failures, then success
            repeat(4) {
                cb.execute<String> { throw RuntimeException("fail") }
            }
            cb.execute { "success" }

            // 4 more failures should NOT trip because count was reset
            repeat(4) {
                cb.execute<String> { throw RuntimeException("fail") }
            }

            assertEquals(CircuitBreakerState.CLOSED, cb.state)
        }
    }

    @Nested
    inner class OpenState {

        @Test
        fun `blocks calls when open and returns failure`() = runTest {
            val cb = CircuitBreaker(name = "test", failureThreshold = 3, clock = testClock)

            // Trip the breaker
            repeat(3) {
                cb.execute<String> { throw RuntimeException("fail") }
            }
            assertEquals(CircuitBreakerState.OPEN, cb.state)

            // Next call should be blocked (no time advance)
            var called = false
            val result = cb.execute { called = true; "should-not-reach" }
            assertFalse(called, "Call should be blocked when circuit is open")
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull()?.message?.contains("Circuit breaker") == true)
        }
    }

    @Nested
    inner class HalfOpenState {

        @Test
        fun `transitions to half-open after reset timeout`() = runTest {
            val cb = CircuitBreaker(
                name = "test",
                failureThreshold = 3,
                resetTimeoutMs = 60_000L,
                clock = testClock,
            )

            // Trip the breaker
            repeat(3) {
                cb.execute<String> { throw RuntimeException("fail") }
            }
            assertEquals(CircuitBreakerState.OPEN, cb.state)

            // Advance time past the reset timeout
            advanceTime(60_001L)

            // Next call should be allowed (half-open)
            var called = false
            cb.execute { called = true; "recovery" }
            assertTrue(called, "Call should be allowed in half-open state")
        }

        @Test
        fun `closes on success in half-open`() = runTest {
            val cb = CircuitBreaker(
                name = "test",
                failureThreshold = 3,
                resetTimeoutMs = 60_000L,
                clock = testClock,
            )

            // Trip the breaker
            repeat(3) {
                cb.execute<String> { throw RuntimeException("fail") }
            }

            // Advance time past reset timeout
            advanceTime(60_001L)

            // Succeed in half-open
            cb.execute { "success" }
            assertEquals(CircuitBreakerState.CLOSED, cb.state)
        }

        @Test
        fun `opens again on failure in half-open`() = runTest {
            val cb = CircuitBreaker(
                name = "test",
                failureThreshold = 3,
                resetTimeoutMs = 60_000L,
                clock = testClock,
            )

            // Trip the breaker
            repeat(3) {
                cb.execute<String> { throw RuntimeException("fail") }
            }

            // Advance time past reset timeout
            advanceTime(60_001L)

            // Fail in half-open
            cb.execute<String> { throw RuntimeException("still failing") }
            assertEquals(CircuitBreakerState.OPEN, cb.state)
        }
    }

    @Nested
    inner class EdgeCases {

        @Test
        fun `threshold of 1 opens on first failure`() = runTest {
            val cb = CircuitBreaker(
                name = "strict", failureThreshold = 1, clock = testClock,
            )

            cb.execute<String> { throw RuntimeException("fail") }

            assertEquals(CircuitBreakerState.OPEN, cb.state)
        }

        @Test
        fun `propagates original exception in result`() = runTest {
            val cb = CircuitBreaker(name = "test", failureThreshold = 5, clock = testClock)

            val result = cb.execute<String> {
                throw IllegalArgumentException("bad input")
            }

            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is IllegalArgumentException)
            assertEquals("bad input", result.exceptionOrNull()?.message)
        }

        @Test
        fun `successful execution returns value in result`() = runTest {
            val cb = CircuitBreaker(name = "test", failureThreshold = 5, clock = testClock)

            val result = cb.execute { 42 }

            assertTrue(result.isSuccess)
            assertEquals(42, result.getOrNull())
        }
    }
}
