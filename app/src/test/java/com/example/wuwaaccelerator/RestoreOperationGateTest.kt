package com.example.wuwaaccelerator

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class RestoreOperationGateTest {
    @Test
    fun rejectsOverlappingStopRestoreOperationsAndAllowsRetryAfterCompletion() {
        val gate = RestoreOperationGate()

        assertFalse(gate.isActive())
        assertTrue(gate.tryBegin())
        assertTrue(gate.isActive())
        assertFalse(gate.tryBegin())

        gate.finish()

        assertFalse(gate.isActive())
        assertTrue(gate.tryBegin())
        gate.finish()
    }

    @Test
    fun onlyOneConcurrentCallerCanOwnRestoreOperation() {
        val gate = RestoreOperationGate()
        val executor = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        val finished = CountDownLatch(8)
        val owners = AtomicInteger()

        try {
            repeat(8) {
                executor.execute {
                    start.await()
                    if (gate.tryBegin()) owners.incrementAndGet()
                    finished.countDown()
                }
            }
            start.countDown()
            assertTrue("all callers should finish", finished.await(2, TimeUnit.SECONDS))
            assertTrue("exactly one caller may own the restore operation", owners.get() == 1)
        } finally {
            gate.finish()
            executor.shutdownNow()
        }
    }
}
