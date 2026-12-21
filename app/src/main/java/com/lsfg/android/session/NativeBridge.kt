package com.lsfg.android.session

import android.hardware.HardwareBuffer
import android.view.Surface

/**
 * JNI bridge for the pinned ZeroFG Android native host.
 *
 * The package/object name matches the upstream JNI exports. The active
 * interpolation engine is ZeroFG; this bridge does not load Lossless.dll.
 */
object NativeBridge {
    init {
        System.loadLibrary("zerofg_android")
    }

    external fun nativeVersion(): String

    external fun initContext(
        cacheDir: String,
        width: Int,
        height: Int,
        multiplier: Int,
        flowScale: Float,
        performance: Boolean,
        hdr: Boolean,
        antiArtifacts: Boolean,
        framegenFp16: Boolean,
        npuPostProcessing: Boolean,
        npuPreset: Int,
        npuUpscaleFactor: Int,
        npuAmount: Float,
        npuRadius: Float,
        npuThreshold: Float,
        npuFp16: Boolean,
        cpuPostProcessing: Boolean,
        cpuPreset: Int,
        cpuStrength: Float,
        cpuSaturation: Float,
        cpuVibrance: Float,
        cpuVignette: Float,
        gpuPostProcessing: Boolean,
        gpuStage: Int,
        gpuMethod: Int,
        gpuUpscaleFactor: Float,
        gpuSharpness: Float,
        gpuStrength: Float,
        targetFpsCap: Int,
        emaAlpha: Float,
        outlierRatio: Float,
        vsyncSlackMs: Float,
        queueDepth: Int
    ): Int

    external fun setOutputSurface(surface: Surface?, width: Int, height: Int)
    external fun pushFrame(hardwareBuffer: HardwareBuffer, timestampNs: Long)
    external fun getGeneratedFrameCount(): Long
    external fun getPostedFrameCount(): Long
    external fun getAverageQueueMs(): Double
    external fun getAverageLatencyMs(): Double
    external fun setMultiplier(multiplier: Int)
    external fun setBypass(bypass: Boolean)
    external fun destroyContext()
}
