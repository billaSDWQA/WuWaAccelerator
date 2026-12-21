package com.example.wuwaaccelerator

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent

/**
 * Hosts the trusted TYPE_ACCESSIBILITY_OVERLAY used for ZeroFG presentation.
 * It does not inspect window content, perform gestures, or automate input.
 */
class ZeroFgAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        active = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (active === this) active = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var active: ZeroFgAccessibilityService? = null

        fun current(): ZeroFgAccessibilityService? = active
    }
}
