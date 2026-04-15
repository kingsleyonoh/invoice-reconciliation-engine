package com.klevar.invoicerecon.ecosystem

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

import org.slf4j.LoggerFactory

/**
 * Simple manual circuit breaker for ecosystem HTTP clients.
 *
 * States:
 *   CLOSED  — normal operation, calls pass through
 *   OPEN    — failures exceeded threshold, calls blocked immediately
 *   HALF_OPEN — testing recovery, allows one call through
 *
 * After [failureThreshold] consecutive failures -> OPEN for [resetTimeoutMs].
 * After timeout -> HALF_OPEN: one call allowed.
 *   If it succeeds -> CLOSED. If it fails -> OPEN again.
 *
 * @param clock Time source for testability (defaults to System.currentTimeMillis)
 */
class CircuitBreaker(
    private val name: String,
    private val failureThreshold: Int = DEFAULT_FAILURE_THRESHOLD,
    private val resetTimeoutMs: Long = DEFAULT_RESET_TIMEOUT_MS,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {
    private val logger = LoggerFactory.getLogger(CircuitBreaker::class.java)

    private val stateRef = AtomicReference(CircuitBreakerState.CLOSED)
    private val failureCount = AtomicInteger(0)
    private val lastFailureTime = AtomicLong(0L)

    val state: CircuitBreakerState
        get() = stateRef.get()

    /**
     * Executes [block] through the circuit breaker.
     *
     * @return Result.success with the block's return value, or
     *         Result.failure with the exception (or circuit open rejection)
     */
    suspend fun <T> execute(block: suspend () -> T): Result<T> {
        val currentState = stateRef.get()

        return when (currentState) {
            CircuitBreakerState.OPEN -> handleOpen(block)
            CircuitBreakerState.HALF_OPEN -> handleHalfOpen(block)
            CircuitBreakerState.CLOSED -> handleClosed(block)
        }
    }

    private suspend fun <T> handleClosed(block: suspend () -> T): Result<T> {
        return try {
            val result = block()
            onSuccess()
            Result.success(result)
        } catch (e: Exception) {
            onFailure()
            Result.failure(e)
        }
    }

    private suspend fun <T> handleOpen(block: suspend () -> T): Result<T> {
        val elapsed = clock() - lastFailureTime.get()
        if (elapsed >= resetTimeoutMs) {
            stateRef.set(CircuitBreakerState.HALF_OPEN)
            logger.info("Circuit breaker '{}' transitioning OPEN -> HALF_OPEN", name)
            return handleHalfOpen(block)
        }

        logger.debug(
            "Circuit breaker '{}' is OPEN, rejecting call ({}ms remaining)",
            name, resetTimeoutMs - elapsed,
        )
        return Result.failure(
            CircuitBreakerOpenException("Circuit breaker '$name' is OPEN"),
        )
    }

    private suspend fun <T> handleHalfOpen(block: suspend () -> T): Result<T> {
        return try {
            val result = block()
            onSuccess()
            stateRef.set(CircuitBreakerState.CLOSED)
            logger.info("Circuit breaker '{}' recovered: HALF_OPEN -> CLOSED", name)
            Result.success(result)
        } catch (e: Exception) {
            stateRef.set(CircuitBreakerState.OPEN)
            lastFailureTime.set(clock())
            logger.warn(
                "Circuit breaker '{}' failed in HALF_OPEN, reopening: {}",
                name, e.message,
            )
            Result.failure(e)
        }
    }

    private fun onSuccess() {
        failureCount.set(0)
    }

    private fun onFailure() {
        val count = failureCount.incrementAndGet()
        lastFailureTime.set(clock())
        if (count >= failureThreshold) {
            stateRef.set(CircuitBreakerState.OPEN)
            logger.warn(
                "Circuit breaker '{}' tripped: {} consecutive failures -> OPEN",
                name, count,
            )
        }
    }

    companion object {
        private const val DEFAULT_FAILURE_THRESHOLD = 5
        private const val DEFAULT_RESET_TIMEOUT_MS = 60_000L
    }
}

/** Circuit breaker states. */
enum class CircuitBreakerState {
    CLOSED,
    OPEN,
    HALF_OPEN,
}

/** Exception thrown when a call is rejected by an open circuit breaker. */
class CircuitBreakerOpenException(message: String) : RuntimeException(message)
