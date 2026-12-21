package com.example.wuwaaccelerator

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RestoreRetrySchedulerTest {
    private fun awaitRetryCompletion(retry: RestoreRetryScheduler) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (retry.isPending() && System.nanoTime() < deadline) {
            Thread.sleep(5L)
        }
    }

    @Test
    fun retriesUntilRestoreSucceedsThenStops() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        val attempts = AtomicInteger()
        val succeeded = CountDownLatch(1)
        val retry = RestoreRetryScheduler(executor, 20L) {
            if (attempts.incrementAndGet() >= 3) {
                succeeded.countDown()
                true
            } else {
                false
            }
        }

        try {
            assertTrue(retry.schedule())
            assertTrue("restore retry should eventually succeed", succeeded.await(2, TimeUnit.SECONDS))
            awaitRetryCompletion(retry)
            assertFalse(retry.isPending())
            assertEquals(3, attempts.get())
        } finally {
            retry.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun duplicateScheduleRequestsDoNotCreateParallelRetryChains() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        val attempts = AtomicInteger()
        val firstAttempt = CountDownLatch(1)
        val retry = RestoreRetryScheduler(executor, 20L) {
            attempts.incrementAndGet()
            firstAttempt.countDown()
            false
        }

        try {
            assertTrue(retry.schedule())
            assertTrue(retry.schedule())
            assertTrue("first retry should run", firstAttempt.await(2, TimeUnit.SECONDS))
            assertEquals(1, attempts.get())
            assertTrue(retry.isPending())
        } finally {
            retry.cancel()
            executor.shutdownNow()
        }
    }

    @Test
    fun cancelPreventsNotYetStartedRetry() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        val attempts = AtomicInteger()
        val retry = RestoreRetryScheduler(executor, 150L) {
            attempts.incrementAndGet()
            false
        }

        try {
            assertTrue(retry.schedule())
            retry.cancel()
            Thread.sleep(250L)
            assertFalse(retry.isPending())
            assertEquals(0, attempts.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun retryExceptionsAreTreatedAsFailureAndRetried() {
        val executor = Executors.newSingleThreadScheduledExecutor()
        val attempts = AtomicInteger()
        val succeeded = CountDownLatch(1)
        val retry = RestoreRetryScheduler(executor, 20L) {
            when (attempts.incrementAndGet()) {
                1 -> throw IllegalStateException("transient failure")
                else -> {
                    succeeded.countDown()
                    true
                }
            }
        }

        try {
            assertTrue(retry.schedule())
            assertTrue("retry should continue after callback exception", succeeded.await(2, TimeUnit.SECONDS))
            awaitRetryCompletion(retry)
            assertEquals(2, attempts.get())
            assertFalse(retry.isPending())
        } finally {
            retry.cancel()
            executor.shutdownNow()
        }
    }
}
