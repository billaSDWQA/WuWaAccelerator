package com.example.wuwaaccelerator

import java.util.concurrent.atomic.AtomicBoolean

/**
 * Prevents a new monitoring session from starting while stop/restore is
 * waiting for capture shutdown and restoring the previous system state.
 */
internal class RestoreOperationGate {
    private val active = AtomicBoolean(false)

    fun tryBegin(): Boolean = active.compareAndSet(false, true)

    fun isActive(): Boolean = active.get()

    fun finish() {
        active.set(false)
    }
}
