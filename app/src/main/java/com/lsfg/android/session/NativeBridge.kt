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
    /** Native host build version. */
    external fun nativeVersion(): String

    /** Installs native signal/crash log capture before frame generation starts. */
    external fun initCrashReporter(crashPath: String, logPath: String)

    /** Number of captured frames with unique pixel content. */
    external fun getUniqueCaptureCount(): Long

    /** Newest-first output frame intervals, in nanoseconds. */
    external fun getRecentPostIntervalsNs(outIntervalsNs: LongArray): Int

    /** [copyNs, presentNs, waitIdleNs, blitNs, totalNs, samples]. */
    external fun getProfileWindowNs(out: LongArray): Int

    /** Hot controls; no Vulkan context rebuild is required. */
    external fun setMultiplier(multiplier: Int)
    external fun setAnimeMode(enabled: Boolean)
    external fun setAntiArtifacts(enabled: Boolean)
    external fun setBypass(bypass: Boolean)
    external fun setVsyncPeriodNs(periodNs: Long)
    external fun setPacingParams(
        targetFpsCap: Int,
        emaAlpha: Float,
        outlierRatio: Float,
        vsyncSlackMs: Float,
        queueDepth: Int
    )

    /** Shizuku timing is a pacing hint, never the displayed frame source. */
    external fun setShizukuTimingEnabled(enabled: Boolean)
    external fun reportShizukuTiming(timestampNs: Long, frameTimeNs: Long, pacingJitterNs: Long)

    /** Optional GPU SR hook; kept disabled until Xclipse support is verified. */
    external fun setGpuSrMode(enabled: Boolean, method: Int, sharpness: Float, strength: Float)

    external fun destroyContext()
}
