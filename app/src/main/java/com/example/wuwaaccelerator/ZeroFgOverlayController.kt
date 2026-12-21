package com.example.wuwaaccelerator

import android.content.Context
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager

/**
 * Full-screen trusted accessibility surface; it does not consume game touches.
 */
internal class ZeroFgOverlayController(
    service: ZeroFgAccessibilityService,
    private val onSurfaceChanged: (Surface, Int, Int) -> Unit,
    private val onSurfaceDestroyed: () -> Unit
) : SurfaceHolder.Callback {

    private val windowManager =
        service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val surfaceView = SurfaceView(service)
    private var attached = false
    private var closed = false

    init {
        surfaceView.holder.setFormat(PixelFormat.TRANSLUCENT)
        surfaceView.holder.addCallback(this)
        surfaceView.setZOrderOnTop(false)
    }

    fun show(): Boolean {
        if (closed || attached) return attached
        return runCatching {
            val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                flags,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
            attached = true
            windowManager.addView(surfaceView, params)
            true
        }.getOrElse {
            attached = false
            false
        }
    }

    fun close() {
        if (closed) return
        closed = true
        surfaceView.holder.removeCallback(this)
        if (attached) {
            runCatching { windowManager.removeView(surfaceView) }
            attached = false
        }
        onSurfaceDestroyed()
    }

    override fun surfaceCreated(holder: SurfaceHolder) = Unit

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (!closed && holder.surface.isValid && width > 0 && height > 0) {
            onSurfaceChanged(holder.surface, width, height)
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        onSurfaceDestroyed()
    }
}
