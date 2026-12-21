package com.example.wuwaaccelerator

import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Retries a failed restore without blocking the caller or shutting down its owner service.
 * The retry callback runs outside this class lock and must provide its own serialization.
 */
internal class RestoreRetryScheduler(
    private val scheduler: ScheduledExecutorService,
    private val retryIntervalMs: Long,
    private val retry: () -> Boolean
) {
    private val lock = Any()
    private var future: ScheduledFuture<*>? = null
    private var generation = 0L

    @Volatile
    private var pending = false

    init {
        require(retryIntervalMs > 0L) { "retryIntervalMs must be positive" }
    }

    fun isPending(): Boolean = pending

    /** Returns true when a retry is already pending or was successfully scheduled. */
    fun schedule(): Boolean = synchronized(lock) {
        if (pending) return@synchronized true
        if (scheduler.isShutdown) return@synchronized false

        pending = true
        val token = ++generation
        scheduleLocked(token)
        pending
    }

    fun cancel() {
        synchronized(lock) {
            generation++
            pending = false
            future?.cancel(false)
            future = null
        }
    }

    private fun scheduleLocked(token: Long) {
        future = try {
            scheduler.schedule(
                { runAttempt(token) },
                retryIntervalMs,
                TimeUnit.MILLISECONDS
            )
        } catch (_: RejectedExecutionException) {
            pending = false
            null
        }
    }

    private fun runAttempt(token: Long) {
        val shouldRun = synchronized(lock) { token == generation && pending }
        if (!shouldRun) return

        val restored = runCatching { retry() }.getOrDefault(false)
        synchronized(lock) {
            if (token != generation || !pending) return
            if (restored || scheduler.isShutdown) {
                pending = false
                future = null
            } else {
                scheduleLocked(token)
            }
        }
    }
}
