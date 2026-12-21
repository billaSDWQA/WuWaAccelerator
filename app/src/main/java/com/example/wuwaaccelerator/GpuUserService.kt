package com.example.wuwaaccelerator

import android.os.Build
import android.hardware.HardwareBuffer
import android.os.Process
import android.os.SystemClock
import android.system.Os
import androidx.annotation.Keep
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

@Keep
class GpuUserService : IAcceleratorService.Stub() {

    companion object {
        private const val GAME = TargetGameProfile.PACKAGE_NAME
        private const val NODE = "/sys/class/devfreq/10e00000.sgpu"
        private const val MIN_NODE = "$NODE/interface/min_freq"
        private const val MAX_NODE = "$NODE/max_freq"
        private const val CUR_NODE = "$NODE/cur_freq"
        private const val GOV_NODE = "$NODE/governor"
        private const val AVAILABLE_NODE = "$NODE/available_frequencies"
        // Control polls twice per second; load escalation is immediate after one verified sample.
        private const val POLL_MS = 500L
        // Activity-manager dumpsys is expensive; reuse the last foreground result
        // between checks while keeping the GPU controller responsive at 1 Hz.
        private const val FOREGROUND_SAMPLE_INTERVAL_MS = 2000L
        private const val THERMAL_SAMPLE_INTERVAL_MS = 5000L
        private const val THERMAL_TIMEOUT_MS = 2500L
        private const val DUMPSYS_TIMEOUT_MS = 3000L
        private const val SHELL_UID = 2000
        private const val ROOT_UID = 0
        private const val UNKNOWN_LIMIT = 3
        private const val EXIT_LIMIT = 2
        private const val CAPTURE_STOP_TIMEOUT_MS = 2500L
        private const val RESTORE_RETRY_INTERVAL_MS = 5000L
        // A55 panel is ~2.5 MP; cap capture buffers to avoid caller-triggered
        // oversized allocations and keep the privileged capture rate bounded.
        private const val MAX_CAPTURE_PIXELS = 4_194_304L
    }

    private val lock = Any()
    private val screenCaptureLock = Any()
    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { Thread(it, "WuWa-GPU-Control").apply { isDaemon = true } }
    private val systemQueryExecutor = Executors.newFixedThreadPool(2) { Thread(it, "WuWa-System-Query").apply { isDaemon = true } }
    private val restoreRetryScheduler = RestoreRetryScheduler(
        scheduler, RESTORE_RETRY_INTERVAL_MS, ::retryRestoreAfterStop
    )
    private val restoreOperationGate = RestoreOperationGate()
    private val gpuLoadSampler = GpuLoadSampler()
    private val directory = File("/data/local/tmp/WuWaAccelerator")
    private val backup = File(directory, "gpu-state-v2")
    private val legacyBackup = File(directory, "gpu-state-v1")
    private val foregroundDump = File(directory, "foreground.txt")
    private val thermalDump = File(directory, "thermal.txt")
    private val minFile = File(MIN_NODE)
    private val gameModeController = GameModeController(
        gamePackage = GAME,
        stateFile = File(directory, "game-mode-state")
    )
    private val gameFpsController = GameFpsInterventionController(
        gamePackage = GAME,
        stateFile = File(directory, "game-fps-state")
    )
    private val displayRefreshRateController = DisplayRefreshRateController(
        stateFile = File(directory, "display-refresh-state"),
        fingerprint = Build.FINGERPRINT
    )

    @Volatile private var status = "尚未啟動"
    private var monitoring = false
    private var boostActive = false
    private var unknownSamples = 0
    private var exitSamples = 0
    @Volatile private var thermalStatus: Int? = null
    private var lastThermalSampleAtMs = 0L
    private var lastForegroundCheckAtMs = 0L
    private var lastForegroundResultAtMs = 0L
    private var lastProcessedForegroundResultAtMs = 0L
    private var foregroundCheckInFlight = false
    private var cachedForegroundResult = ForegroundResult(null, "尚未偵測")
    private var thermalCheckInFlight = false
    private val adaptiveHysteresis = GpuAdaptiveHysteresis()
    private var future: ScheduledFuture<*>? = null
    private var gameModeWatchdogFuture: ScheduledFuture<*>? = null
    private var gameSeenForeground = false
    @Volatile private var screenCaptureRunning = false
    @Volatile private var screenCaptureThread: Thread? = null
    @Volatile private var screenCaptureStatus = "螢幕擷取尚未啟動"
    @Volatile private var destroyRequested = false
    @Volatile private var destroyRestoreComplete = false

    private data class BackupState(
        val fingerprint: String,
        val original: String,
        val lastApplied: String,
        val previousApplied: String
    )

    private fun stateFilesAreSafe(): Boolean {
        if (!SafeStateDirectory.ensure(directory)) return false
        val paths = listOf(
            backup, legacyBackup, foregroundDump, thermalDump,
            File(directory, "gpu-state-v2.tmp"),
            File(directory, "game-mode-state"),
            File(directory, "game-mode-state.tmp"),
            File(directory, "game-fps-state"),
            File(directory, "game-fps-state.tmp"),
            File(directory, "display-refresh-state"),
            File(directory, "display-refresh-state.tmp")
        )
        return paths.all(SafeStateDirectory::isRegularFileOrAbsent)
    }
    private data class ForegroundResult(val packageName: String?, val error: String? = null)
    private data class RestoreAttempt(val success: Boolean, val message: String)

    override fun startMonitoring(): Boolean = synchronized(lock) {
        if (destroyRequested) {
            status = "UserService 正在銷毀；拒絕重新啟動效能控制"
            return@synchronized false
        }
        if (restoreOperationGate.isActive()) {
            status = "停止／還原流程尚未完成；拒絕啟動新的監控工作"
            return@synchronized false
        }
        if (restoreRetryScheduler.isPending()) {
            status = "上次停止後仍有系統設定待還原；完成自動還原前拒絕重新啟動"
            return@synchronized false
        }
        if (monitoring) {
            status = "Game Mode 控制已啟動；等待鳴潮前景"
            return@synchronized true
        }
        val captureStillAlive = synchronized(screenCaptureLock) {
            screenCaptureThread?.isAlive == true
        }
        if (captureStillAlive) {
            status = "先前擷取回呼仍在執行；拒絕啟動新的監控工作"
            return@synchronized false
        }
        val uid = Process.myUid()
        if (uid != SHELL_UID && uid != ROOT_UID) {
            status = "UserService 執行身分錯誤：UID=$uid（預期 2000 或 0），拒絕寫入"
            return@synchronized false
        }
        if (!stateFilesAreSafe()) {
            status = "特權狀態目錄或備份路徑不安全（可能是符號連結）；拒絕啟動"
            return@synchronized false
        }
        val displayRecovery = displayRefreshRateController.restore()
        if (!displayRecovery.success) {
            status = "舊螢幕刷新率備份無法安全還原，拒絕開始：${displayRecovery.message}"
            return@synchronized false
        }
        if (hasBackup() && !restoreLocked()) {
            status = "舊備份無法安全還原，拒絕開始：$status"
            return@synchronized false
        }
        if (!SupportedDevicePolicy.isSupported(Build.MANUFACTURER, Build.MODEL)) {
            status = "不支援裝置：${Build.MANUFACTURER} ${Build.MODEL}"
            return@synchronized false
        }
        // SGPU sysfs is root-owned on this firmware. Use only the
        // device-advertised Game Mode; optional FPS pacing is applied separately with backup/read-back/rollback.
        val fpsApplied = gameFpsController.apply()
        if (!fpsApplied.success) {
            status = fpsApplied.message
            return@synchronized false
        }
        val applied = gameModeController.applyPerformance()
        if (!applied.success) {
            val fpsRollback = gameFpsController.restore()
            status = applied.message + "；" + fpsRollback.message
            return@synchronized false
        }
        monitoring = true
        boostActive = false
        gameSeenForeground = false
        scheduleGameModeWatchdogLocked()
        status = applied.message + "；" + fpsApplied.message
        true
    }

    override fun stopAndRestore(): Boolean {
        if (!restoreOperationGate.tryBegin()) {
            synchronized(lock) {
                status = "已有停止／還原流程正在執行；拒絕重複操作"
            }
            return false
        }

        try {
            // Stop policy decisions before waiting for a possibly slow capture callback.
            synchronized(lock) {
                monitoring = false
                future?.cancel(false)
                future = null
                gameModeWatchdogFuture?.cancel(false)
                gameModeWatchdogFuture = null
                gameSeenForeground = false
                stopGameTelemetry()
            }
            val captureStopped = stopScreenCapture()
            return synchronized(lock) {
                val restore = restoreSystemSettingsLocked()
                val fullyStopped = restore.success && captureStopped
                if (restore.success) {
                    restoreRetryScheduler.cancel()
                    boostActive = false
                    adaptiveHysteresis.reset()
                    status = if (captureStopped) {
                        "已停止；${restore.message}"
                    } else {
                        "系統設定已還原，但擷取回呼尚未退出；ZeroFG 原生資源必須保留"
                    }
                } else {
                    val retryScheduled = !destroyRequested && restoreRetryScheduler.schedule()
                    status = "還原未完成；${restore.message}" + if (retryScheduled) {
                        "；已排定每 5 秒自動重試；備份會保留至讀回確認"
                    } else {
                        "；自動重試未能排定，備份保留"
                    }
                }
                fullyStopped
            }
        } finally {
            restoreOperationGate.finish()
        }
    }

    /** Restore only settings owned by this service; caller must hold [lock]. */
    private fun restoreSystemSettingsLocked(): RestoreAttempt {
        if (!stateFilesAreSafe()) {
            return RestoreAttempt(false, "特權狀態目錄或備份路徑不安全；拒絕讀寫並保留備份")
        }
        val gpuRestored = !hasBackup() || restoreLocked()
        val modeRestored = gameModeController.restore()
        val fpsRestored = gameFpsController.restore()
        val displayRestored = displayRefreshRateController.restore()
        val success = gpuRestored &&
            modeRestored.success && fpsRestored.success && displayRestored.success
        val message = "GPU 備份=${if (gpuRestored) "已處理" else "保留"}；" +
            "${modeRestored.message}；${fpsRestored.message}；${displayRestored.message}"
        return RestoreAttempt(success, message)
    }

    /** Invoked off the UI thread by RestoreRetryScheduler. */
    private fun retryRestoreAfterStop(): Boolean = synchronized(lock) {
        if (destroyRequested) return@synchronized true
        if (monitoring) return@synchronized false

        val restore = restoreSystemSettingsLocked()
        if (restore.success) {
            boostActive = false
            adaptiveHysteresis.reset()
            status = "自動還原重試已確認還原所有系統設定；${restore.message}"
        } else {
            status = "停止後自動重試仍未完成；${restore.message}；5 秒後再次重試"
        }
        restore.success
    }
    override fun getStatus(): String = status

    override fun startScreenCapture(
        targetUid: Int,
        width: Int,
        height: Int,
        maxFps: Int,
        callback: IScreenCaptureCallback
    ): Boolean {
        if (destroyRequested) {
            screenCaptureStatus = "UserService 正在銷毀；拒絕啟動新的擷取工作"
            return false
        }
        val callerUid = Process.myUid()
        if (callerUid != SHELL_UID && callerUid != ROOT_UID) {
            screenCaptureStatus = "拒絕擷取：UserService UID=$callerUid，不是 Shizuku shell UID 2000"
            return false
        }
        val pixelCount = width.toLong() * height.toLong()
        if (targetUid <= 0 || width !in 1..4096 || height !in 1..4096 ||
            pixelCount !in 1L..MAX_CAPTURE_PIXELS || maxFps !in 1..60
        ) {
            screenCaptureStatus =
                "擷取參數超出安全範圍：targetUid=$targetUid size=$width x $height pixels=$pixelCount fps=$maxFps"
            return false
        }

        val installedTargetUid = resolveInstalledTargetUid()
        if (installedTargetUid == null || installedTargetUid != targetUid) {
            screenCaptureStatus =
                "拒絕擷取：傳入 UID=$targetUid 與已安裝 Samsung Store 鳴潮 UID=$installedTargetUid 不符"
            return false
        }

        // An earlier callback may still be blocked in NativeBridge.pushFrame().
        // Never overlap capture workers or let Vulkan teardown race that callback.
        if (!stopScreenCapture()) {
            screenCaptureStatus = "先前擷取回呼尚未完成；拒絕建立第二個擷取執行緒"
            return false
        }

        val backend = try {
            PrivilegedScreenCapture(width, height, targetUid)
        } catch (t: Throwable) {
            val root = t.cause ?: t
            screenCaptureStatus = "Shizuku 特權擷取初始化失敗：" + root.javaClass.simpleName + ": " + root.message
            return false
        }

        val periodNs = 1_000_000_000L / maxFps
        val worker = Thread({
            var frames = 0L
            var lastErrorAt = 0L
            try {
                while (screenCaptureRunning && !Thread.currentThread().isInterrupted) {
                    val started = System.nanoTime()
                    var buffer: HardwareBuffer? = null
                    try {
                        buffer = backend.captureHardwareBuffer()
                        if (buffer != null) {
                            callback.onFrame(buffer, System.nanoTime())
                            frames++
                            if (frames == 1L || frames % 60L == 0L) {
                                screenCaptureStatus = "Shizuku 正在擷取：已送出 $frames 張，目標 UID=$targetUid"
                            }
                        } else if (SystemClock.elapsedRealtime() - lastErrorAt > 3000L) {
                            lastErrorAt = SystemClock.elapsedRealtime()
                            screenCaptureStatus = "擷取 API 有回應，但目前沒有回傳畫面緩衝區"
                        }
                    } catch (t: Throwable) {
                        val root = t.cause ?: t
                        screenCaptureStatus = "Shizuku 擷取中斷：" + root.javaClass.simpleName + ": " + root.message
                        runCatching { callback.onError(screenCaptureStatus) }
                        screenCaptureRunning = false
                    } finally {
                        runCatching { buffer?.close() }
                    }

                    val remaining = periodNs - (System.nanoTime() - started)
                    if (remaining > 0L && screenCaptureRunning) {
                        try {
                            Thread.sleep(remaining / 1_000_000L, (remaining % 1_000_000L).toInt())
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            } finally {
                val finalStatus = if (frames > 0L) {
                    "Shizuku 擷取已停止；本次成功送出 $frames 張畫面"
                } else {
                    "Shizuku 擷取已停止；沒有成功取得畫面"
                }
                val shouldExit = synchronized(screenCaptureLock) {
                    screenCaptureRunning = false
                    if (screenCaptureThread === Thread.currentThread()) {
                        screenCaptureThread = null
                    }
                    screenCaptureStatus = finalStatus
                    destroyRequested && destroyRestoreComplete
                }
                if (shouldExit) System.exit(0)
            }
        }, "WuWa-Shizuku-ScreenCapture").apply {
            isDaemon = true
        }

        synchronized(screenCaptureLock) {
            if (destroyRequested) {
                screenCaptureStatus = "UserService 正在銷毀；拒絕啟動新的擷取工作"
                return false
            }
            if (screenCaptureThread?.isAlive == true) {
                screenCaptureStatus = "先前擷取執行緒仍存在；拒絕啟動重複擷取"
                return false
            }
            screenCaptureRunning = true
            screenCaptureThread = worker
            screenCaptureStatus = "Shizuku 擷取已啟動：shell UID=$callerUid，目標 UID=$targetUid，$width x $height，最高 $maxFps FPS"
            worker.start()
        }
        return true
    }

    /**
     * Returns true only after the capture worker and all in-flight Binder callbacks
     * have exited. Call this method from a background thread, never the UI thread.
     */
    override fun stopScreenCapture(): Boolean {
        val worker = synchronized(screenCaptureLock) {
            screenCaptureRunning = false
            screenCaptureThread?.also { it.interrupt() }
        } ?: return true

        if (worker === Thread.currentThread()) {
            screenCaptureStatus = "拒絕在擷取執行緒內等待自身結束"
            return false
        }

        val stopped = try {
            worker.join(CAPTURE_STOP_TIMEOUT_MS)
            !worker.isAlive
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }

        if (stopped) {
            synchronized(screenCaptureLock) {
                if (screenCaptureThread === worker) {
                    screenCaptureThread = null
                }
            }
            return true
        }

        screenCaptureStatus =
            "停止擷取逾時：仍有畫面回呼正在處理；為安全起見保留 ZeroFG Vulkan context"
        return false
    }

    override fun getScreenCaptureStatus(): String = screenCaptureStatus

    /** Resolve the UID independently inside the privileged process; never trust a caller-supplied UID. */
    private fun resolveInstalledTargetUid(): Int? {
        return try {
            val process = ProcessBuilder(
                "/system/bin/cmd", "package", "list", "packages", "-U", GAME
            ).redirectErrorStream(true).start()
            if (!process.waitFor(DUMPSYS_TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                runCatching { process.waitFor(250, TimeUnit.MILLISECONDS) }
                return null
            }
            if (process.exitValue() != 0) return null
            TargetGameProfile.parseShellPackageUid(
                process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            )
        } catch (_: Exception) {
            null
        }
    }

    override fun destroy() {
        // Serialize the destroy flag with the final worker-start check. This
        // prevents a capture worker from being created after teardown begins.
        synchronized(screenCaptureLock) {
            destroyRequested = true
        }
        val captureStopped = stopScreenCapture()
        val restored = synchronized(lock) {
            restoreRetryScheduler.cancel()
            monitoring = false
            future?.cancel(false)
            future = null
            gameModeWatchdogFuture?.cancel(false)
            gameModeWatchdogFuture = null

            val restore = restoreSystemSettingsLocked()
            val allRestored = restore.success

            if (allRestored) {
                status = "服務銷毀前已確認還原所有系統設定；${restore.message}"
                stopGameTelemetry()
                shutdownGameTelemetry()
                scheduler.shutdownNow()
                systemQueryExecutor.shutdownNow()
            } else {
                status = "服務銷毀暫停：系統設定還原未全部成功；${restore.message}"
                stopGameTelemetry()
                // Keep the scheduler alive and retry. Never exit while a backup
                // indicates that an app-owned system setting may still be active.
                if (!scheduler.isShutdown) {
                    runCatching {
                        scheduler.schedule({ destroy() }, 5L, TimeUnit.SECONDS)
                    }
                }
            }
            allRestored
        }

        destroyRestoreComplete = restored
        val captureStillAlive = synchronized(screenCaptureLock) {
            screenCaptureThread?.isAlive == true
        }
        if (restored && (captureStopped || !captureStillAlive)) {
            System.exit(0)
        } else if (restored) {
            screenCaptureStatus = "系統設定已確認還原；等待最後一個擷取回呼安全退出後結束服務"
        } else {
            screenCaptureStatus = "系統設定尚未全部還原；保留服務與備份並自動重試"
        }
    }

    private fun scheduleGameModeWatchdogLocked() {
        // Foreground checks are shell-heavy; a 5 s cadence reduces wakeups while
        // keeping game-exit restoration bounded to one polling interval.
        gameModeWatchdogFuture?.cancel(false)
        gameModeWatchdogFuture = scheduler.scheduleWithFixedDelay(
            {
                val foreground = readForeground()
                synchronized(lock) {
                    if (!monitoring) return@synchronized
                    if (foreground.packageName == GAME) {
                        if (!gameSeenForeground) {
                            gameSeenForeground = true
                            val refresh = displayRefreshRateController.apply()
                            status = refresh.message
                        }
                    } else if (gameSeenForeground && foreground.packageName != null) {
                        monitoring = false
                        gameSeenForeground = false
                        stopGameTelemetry()
                        val restore = restoreSystemSettingsLocked()
                        if (restore.success) {
                            restoreRetryScheduler.cancel()
                            boostActive = false
                            adaptiveHysteresis.reset()
                            status = "鳴潮已離開前景；已確認還原所有系統設定；${restore.message}"
                        } else {
                            val retryScheduled = !destroyRequested && restoreRetryScheduler.schedule()
                            status = "鳴潮已離開前景，但系統設定還原未完成；${restore.message}" +
                                if (retryScheduled) "；已排定每 5 秒自動重試" else "；自動重試未能排定，備份保留"
                        }
                        gameModeWatchdogFuture?.cancel(false)
                        gameModeWatchdogFuture = null
                    }
                }
            },
            0L,
            5000L,
            TimeUnit.MILLISECONDS
        )
    }

    private fun scheduleLocked(delay: Long) {
        future?.cancel(false)
        // Shell commands must not run while holding the controller lock. This keeps
        // manual stop/restore responsive even when dumpsys reaches its timeout.
        future = scheduler.scheduleWithFixedDelay(
            { pollOnce() },
            delay,
            POLL_MS,
            TimeUnit.MILLISECONDS
        )
    }

    private fun pollOnce() {
        val shouldMonitor = synchronized(lock) { monitoring }
        if (!shouldMonitor) {
                synchronized(lock) {
                if (!monitoring && hasBackup() && restoreLocked()) {
                    stopGameTelemetry()
                            status = "Game Mode 原始模式已確認還原。"
                    future?.cancel(false)
                    future = null
                }
            }
            return
        }

        // Keep slow dumpsys calls off the 1 Hz control thread.
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val requestForeground = synchronized(lock) {
            monitoring && !foregroundCheckInFlight &&
                (lastForegroundCheckAtMs == 0L ||
                    nowElapsedMs - lastForegroundCheckAtMs >= FOREGROUND_SAMPLE_INTERVAL_MS)
        }
        if (requestForeground) {
            synchronized(lock) {
                if (monitoring && !foregroundCheckInFlight) {
                    foregroundCheckInFlight = true
                    lastForegroundCheckAtMs = nowElapsedMs
                    systemQueryExecutor.execute {
                        val fresh = readForeground()
                        synchronized(lock) {
                            if (monitoring) {
                                cachedForegroundResult = fresh
                                lastForegroundResultAtMs = SystemClock.elapsedRealtime()
                            }
                            foregroundCheckInFlight = false
                        }
                    }
                }
            }
        }

        val detectionState = synchronized(lock) {
            if (!monitoring || lastForegroundResultAtMs == 0L) return
            val freshResult = lastForegroundResultAtMs > lastProcessedForegroundResultAtMs
            if (freshResult) lastProcessedForegroundResultAtMs = lastForegroundResultAtMs
            val stale = nowElapsedMs - lastForegroundResultAtMs > 6000L
            val result = if (stale) ForegroundResult(null, "前景偵測資料逾時") else cachedForegroundResult
            result to freshResult
        }
        val detection = detectionState.first
        val foregroundSampled = detectionState.second
        if (detection.packageName == GAME) synchronized(lock) {
            if (monitoring) {
                gpuLoadSampler.start()
            }
        }

        val requestThermal = synchronized(lock) {
            monitoring && detection.packageName == GAME && !thermalCheckInFlight &&
                (lastThermalSampleAtMs == 0L ||
                    nowElapsedMs - lastThermalSampleAtMs >= THERMAL_SAMPLE_INTERVAL_MS)
        }
        if (requestThermal) {
            synchronized(lock) {
                if (monitoring && !thermalCheckInFlight) {
                    thermalCheckInFlight = true
                    systemQueryExecutor.execute {
                        val result = readThermalStatus()
                        synchronized(lock) {
                            if (monitoring) {
                                thermalStatus = result
                                lastThermalSampleAtMs = SystemClock.elapsedRealtime()
                            }
                            thermalCheckInFlight = false
                        }
                    }
                }
            }
        }

        synchronized(lock) {
            // If stop was requested during shell I/O, never re-apply a boost.
            if (!monitoring) {
                        if (hasBackup() && restoreLocked()) {
                    stopGameTelemetry()
                            status = "GPU 原始值已確認還原。"
                    future?.cancel(false)
                    future = null
                }
            } else {
                pollLocked(detection, foregroundSampled)
            }
        }
    }

    private fun pollLocked(
        detection: ForegroundResult,
        foregroundSampled: Boolean
    ) {
        val foreground = detection.packageName
        if (foreground == null) {
            if (!foregroundSampled) return
            unknownSamples++
            if (unknownSamples >= UNKNOWN_LIMIT) {
                stopGameTelemetry()
                        if (hasBackup() && restoreLocked()) {
                    boostActive = false
                    adaptiveHysteresis.reset()
                    exitSamples = 0
                    status = "前景連續辨識失敗，已安全還原：${detection.error}"
                } else if (hasBackup()) {
                    status = "前景辨識失敗，還原亦失敗；備份保留：$status"
                } else {
                    status = "前景連續辨識失敗；未套用 GPU 設定，已停止前景偵測"
                }
            } else {
                status = "前景辨識失敗（$unknownSamples/$UNKNOWN_LIMIT）：${detection.error}"
            }
            return
        }
        unknownSamples = 0

        if (foreground == GAME) {
            exitSamples = 0
            val gpuLoad = readGpuLoadPercent()
            val memoryPressure = readMemoryPressure()
            val proposedTarget = GpuAdaptivePolicy.chooseTarget(
                thermalStatus,
                gpuLoad,
                memoryPressure
            )
            val requestedTarget = adaptiveHysteresis.update(
                proposedTarget,
                forceImmediate = thermalStatus == 1 || memoryPressure != MemoryPressure.NORMAL
            )

            if (requestedTarget == null) {
                if (proposedTarget != null) {
                    status = "正在確認 GPU 負載，暫不提高最低頻率；thermal=${GpuAdaptivePolicy.thermalLabel(thermalStatus)}"
                    return
                }
                if (hasBackup() && !restoreLocked()) {
                    status = "熱狀態／記憶體壓力要求停止加速，但還原失敗；備份保留：$status"
                } else {
                    boostActive = false
                    status = "保護模式：thermal=${GpuAdaptivePolicy.thermalLabel(thermalStatus)}，" +
                        "memory=${GpuAdaptivePolicy.memoryLabel(memoryPressure)}；GPU 已回到原始設定"
                }
                return
            }

            applyTargetLocked(requestedTarget, gpuLoad, memoryPressure)
            return
        }

        if (!foregroundSampled) return
        exitSamples++
        if (exitSamples >= EXIT_LIMIT) {
            stopGameTelemetry()
                if (hasBackup()) {
                if (restoreLocked()) {
                    boostActive = false
                    adaptiveHysteresis.reset()
                    status = "鳴潮已離開前景；GPU 原始值已確認還原。"
                } else {
                    status = "鳴潮已離開前景，但 GPU 還原失敗；保留備份並重試：$status"
                }
            } else {
                adaptiveHysteresis.reset()
                status = "鳴潮已離開前景；GPU 維持原始設定。"
            }
            exitSamples = 0
        }
    }

    private fun applyTargetLocked(
        requestedTarget: String,
        gpuLoad: Int?,
        memoryPressure: MemoryPressure
    ) {
        val maximum = readNode(MAX_NODE)
        val availableText = readNode(AVAILABLE_NODE)
        val available = availableText?.split(Regex("\\s+"))?.filter { it.isNotBlank() }?.toSet()
        val target = GpuAdaptivePolicy.supportedTarget(requestedTarget, maximum, available)
        if (target == null) {
            if (hasBackup() && !restoreLocked()) {
                status = "沒有可安全使用的 GPU 頻率步進，且原始值還原失敗；備份保留：$status"
            } else {
                status = "沒有可安全使用的 GPU 頻率步進；已回到原始設定。max_freq=$maximum"
            }
            return
        }

        if (legacyBackup.exists() && !backup.exists()) {
            status = "0.7.0 舊備份尚未安全處理；拒絕建立新的加速設定"
            return
        }

        if (backup.exists()) {
            val state = readBackup()
            if (state == null || state.fingerprint != Build.FINGERPRINT) {
                status = "GPU v2 備份無效或韌體不符；拒絕覆寫，請先安全處理備份"
                return
            }
            val originalValue = state.original.toLongOrNull()
            val targetValue = target.toLongOrNull()
            if (originalValue == null || targetValue == null) {
                status = "GPU 備份或目標頻率格式錯誤；拒絕修改"
                return
            }
            if (targetValue <= originalValue) {
                if (restoreLocked()) {
                    status = "原始 min_freq=${state.original} 已不低於目標 $target；維持原始設定"
                }
                return
            }

            val current = readMin()
            if (current == null) {
                status = "無法讀取目前 min_freq；備份保留，不盲目寫入"
                return
            }
            val record = GpuRestoreRecord(
                original = state.original,
                lastApplied = state.lastApplied,
                previousApplied = state.previousApplied
            )
            if (!GpuRestorePolicy.mayRestore(current, record)) {
                status = "min_freq 已被外部修改（目前=$current）；拒絕覆寫，也不自動還原"
                return
            }

            if (current != target) {
                // Persist the transition before writing. After a crash, restore can
                // recognize either the previous value or the requested value.
                val pending = state.copy(lastApplied = target, previousApplied = current)
                if (!writeBackup(pending)) {
                    status = "無法安全更新 GPU 還原紀錄；未寫入新頻率"
                    return
                }
                val error = writeAndVerify(target)
                if (error != null) {
                    status = "GPU 頻率調整至 $target 失敗：$error；嘗試安全還原"
                    if (restoreLocked()) status = "調整失敗，原始值已確認還原"
                    return
                }
            }

            boostActive = true
            status = "GPU 自適應控制已套用。"
            return
        }

        val original = readMin()
        if (original == null || !GpuFrequencyPolicy.isValid(original)) {
            status = "無法安全讀取 SGPU min_freq；拒絕修改"
            return
        }
        val originalValue = original.toLongOrNull() ?: return
        val targetValue = target.toLongOrNull() ?: return
        if (originalValue >= targetValue) {
            boostActive = false
            status = "原始 min_freq=$original 已達或高於目標 $target；不覆寫原始設定"
            return
        }

        val initialState = BackupState(
            fingerprint = Build.FINGERPRINT,
            original = original,
            lastApplied = target,
            previousApplied = original
        )
        if (!writeBackup(initialState)) {
            status = "GPU 原始值／最後套用值備份建立或校驗失敗；拒絕修改"
            return
        }

        val error = writeAndVerify(target)
        if (error != null) {
            status = "min_freq 寫入／讀回失敗：$error；正在安全還原"
            if (restoreLocked()) status = "未套用加速：$error；原始值 $original 已確認還原"
            else status = "套用與還原都未完成：$error；備份保留。$status"
            return
        }

        boostActive = true
        status = "GPU 自適應控制已套用。"
    }

    private fun readThermalStatus(): Int? {
        return try {
            if (!SafeStateDirectory.ensure(directory) ||
                !SafeStateDirectory.isRegularFileOrAbsent(thermalDump)
            ) return null
            Os.chmod(directory.absolutePath, 448)
            val process = ProcessBuilder("/system/bin/dumpsys", "thermalservice")
                .redirectErrorStream(true)
                .redirectOutput(thermalDump)
                .start()
            if (!process.waitFor(THERMAL_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                runCatching { process.waitFor(250, TimeUnit.MILLISECONDS) }
                return null
            }
            if (process.exitValue() != 0 || !thermalDump.isFile) return null
            Os.chmod(thermalDump.absolutePath, 384)
            GpuAdaptivePolicy.parseThermalStatus(
                thermalDump.readText(StandardCharsets.UTF_8)
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun readGpuLoadPercent(): Int? =
        gpuLoadSampler.snapshot().gpuLoadPercent(
            SystemClock.elapsedRealtime(),
            GpuTelemetrySnapshot.STALE_AFTER_MS
        )

    private fun readMemoryPressure(): MemoryPressure {
        return try {
            val lines = File("/proc/meminfo").readLines(StandardCharsets.US_ASCII)
            fun value(name: String): Long? {
                val line = lines.firstOrNull { it.startsWith("$name:") } ?: return null
                return Regex("\\d+").find(line)?.value?.toLongOrNull()
            }
            GpuAdaptivePolicy.classifyMemoryPressure(
                value("MemTotal"),
                value("MemAvailable")
            )
        } catch (_: Exception) {
            MemoryPressure.UNKNOWN
        }
    }

    // grep consumes the complete dumpsys stream; unlike the old awk command,
    // it does not exit after the first topResumedActivity record.
    private fun readForeground(): ForegroundResult {
        return try {
            if (!SafeStateDirectory.ensure(directory) ||
                !SafeStateDirectory.isRegularFileOrAbsent(foregroundDump)
            ) {
                return ForegroundResult(null, "診斷目錄或輸出檔路徑不安全")
            }
            Os.chmod(directory.absolutePath, 448)
            val command = "/system/bin/dumpsys activity activities | " +
                "/system/bin/grep -E 'topResumedActivity|mResumedActivity'"
            val process = ProcessBuilder("/system/bin/sh", "-c", command)
                .redirectErrorStream(true)
                .redirectOutput(foregroundDump)
                .start()
            if (!process.waitFor(DUMPSYS_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                runCatching { process.waitFor(250, TimeUnit.MILLISECONDS) }
                return ForegroundResult(null, "dumpsys 逾時（3 秒）")
            }
            if (process.exitValue() != 0 || !foregroundDump.isFile) {
                return ForegroundResult(null, "dumpsys 失敗，exit=${process.exitValue()}")
            }
            Os.chmod(foregroundDump.absolutePath, 384)
            val candidates = foregroundDump.bufferedReader(StandardCharsets.UTF_8).useLines { lines ->
                lines.filter {
                    it.contains("topResumedActivity") || it.contains("mResumedActivity")
                }.toList()
            }
            val parsed = ForegroundPackageParser.parse(candidates)
            if (parsed != null) ForegroundResult(parsed)
            else ForegroundResult(
                null,
                candidates.firstOrNull()?.take(160)
                    ?.let { "活動記錄無法解析：$it" }
                    ?: "找不到 topResumedActivity／mResumedActivity"
            )
        } catch (e: Exception) {
            ForegroundResult(null, "${e.javaClass.simpleName}: ${e.message ?: "未知錯誤"}")
        }
    }

    private fun readMin(): String? = readNode(MIN_NODE)

    private fun readNode(path: String): String? = try {
        val file = File(path)
        if (!file.exists() || !file.isFile) null
        else file.readText(StandardCharsets.US_ASCII).trim().takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    private fun writeAndVerify(value: String): String? {
        if (!GpuFrequencyPolicy.isValid(value)) return "頻率不在白名單：$value"
        return try {
            FileOutputStream(minFile).use {
                it.write((value + "\n").toByteArray(StandardCharsets.US_ASCII))
                it.flush()
            }
            val actual = readMin() ?: return "寫入後無法讀回 min_freq"
            if (actual == value) null else "讀回 $actual，預期 $value"
        } catch (e: Exception) {
            "${e.javaClass.simpleName}: ${e.message ?: "寫入遭拒"}"
        }
    }

    private fun writeBackup(state: BackupState): Boolean {
        var tempFile: File? = null
        return try {
            if (!GpuFrequencyPolicy.isValid(state.original) ||
                !GpuFrequencyPolicy.isValid(state.lastApplied) ||
                !GpuFrequencyPolicy.isValid(state.previousApplied) ||
                legacyBackup.exists()
            ) return false

            if (!SafeStateDirectory.ensure(directory) ||
                !SafeStateDirectory.isRegularFileOrAbsent(backup) ||
                !SafeStateDirectory.isRegularFileOrAbsent(legacyBackup)
            ) return false
            Os.chmod(directory.absolutePath, 448)
            val payload = listOf(
                "2",
                state.fingerprint,
                state.original,
                state.lastApplied,
                state.previousApplied
            ).joinToString("\n", postfix = "\n")
            val complete = payload + sha256(payload) + "\n"
            val temp = File(directory, "gpu-state-v2.tmp")
            tempFile = temp
            if (!SafeStateDirectory.isRegularFileOrAbsent(temp)) return false
            if (temp.exists() && !temp.delete()) return false

            FileOutputStream(temp).use {
                it.write(complete.toByteArray(StandardCharsets.UTF_8))
                it.flush()
                it.fd.sync()
            }
            Os.chmod(temp.absolutePath, 384)
            if (readBackupFrom(temp) != state) {
                temp.delete()
                return false
            }

            Files.move(
                temp.toPath(),
                backup.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING
            )
            Os.chmod(backup.absolutePath, 384)
            readBackup() == state
        } catch (_: Exception) {
            tempFile?.delete()
            false
        }
    }

    private fun readBackup(): BackupState? = readBackupFrom(backup)

    private fun readBackupFrom(file: File): BackupState? {
        return try {
            if (!SafeStateDirectory.isRegularFileOrAbsent(file) || !file.isFile) return null
            val lines = file.readLines(StandardCharsets.UTF_8)
            if (lines.size != 6 || lines[0] != "2") return null
            val payload = lines.take(5).joinToString("\n", postfix = "\n")
            if (sha256(payload) != lines[5] ||
                !GpuFrequencyPolicy.isValid(lines[2]) ||
                !GpuFrequencyPolicy.isValid(lines[3]) ||
                !GpuFrequencyPolicy.isValid(lines[4])
            ) {
                null
            } else {
                BackupState(lines[1], lines[2], lines[3], lines[4])
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun restoreLocked(): Boolean {
        if (!stateFilesAreSafe()) {
            status = "特權狀態目錄或 GPU 備份路徑不安全；拒絕還原"
            return false
        }
        if (!hasBackup()) {
            boostActive = false
            return true
        }

        // v1 has no last-applied value, so the app cannot prove that a changed
        // value is still its own. Clear only when it already equals the original.
        if (legacyBackup.exists() && !backup.exists()) {
            val legacy = readLegacyBackup()
            if (legacy == null) {
                status = "0.7.0 舊備份格式或 SHA-256 校驗失敗；拒絕猜測還原值"
                return false
            }
            if (legacy.first != Build.FINGERPRINT) {
                status = "0.7.0 舊備份韌體指紋不符；拒絕寫入舊設定"
                return false
            }
            val current = readMin()
            if (current == null) {
                status = "無法讀取目前 min_freq；舊備份保留，不盲目寫入"
                return false
            }
            if (current != legacy.second) {
                status = "0.7.0 舊備份沒有最後套用值；目前 min_freq=$current，無法證明仍由本程式控制，拒絕覆寫並保留備份"
                return false
            }
            if (!legacyBackup.delete()) {
                status = "目前值已等於 0.7.0 原始值，但舊備份無法刪除；保留備份"
                return false
            }
            boostActive = false
            return true
        }

        val state = readBackup()
        if (state == null) {
            status = "備份格式或 SHA-256 校驗失敗；拒絕猜測還原值"
            return false
        }
        if (state.fingerprint != Build.FINGERPRINT) {
            status = "韌體指紋與備份不符；拒絕寫入舊設定"
            return false
        }

        val current = readMin()
        if (current == null) {
            status = "無法讀取目前 min_freq；備份保留，不盲目寫入"
            return false
        }
        val record = GpuRestoreRecord(
            original = state.original,
            lastApplied = state.lastApplied,
            previousApplied = state.previousApplied
        )
        if (!GpuRestorePolicy.mayRestore(current, record)) {
            status = "min_freq 已被外部修改（目前=$current）；拒絕覆寫，還原備份保留"
            return false
        }

        if (GpuRestorePolicy.needsWrite(current, record)) {
            val error = writeAndVerify(state.original)
            if (error != null) {
                status = "還原 min_freq=${state.original} 失敗：$error；備份保留"
                return false
            }
        }
        if (!backup.delete()) {
            status = "原始 min_freq 已確認，但備份無法刪除；保留並再次驗證"
            return false
        }
        boostActive = false
        return true
    }

    private fun readLegacyBackup(): Pair<String, String>? {
        return try {
            if (!SafeStateDirectory.isRegularFileOrAbsent(legacyBackup) || !legacyBackup.isFile) return null
            val lines = legacyBackup.readLines(StandardCharsets.UTF_8)
            if (lines.size != 4 || lines[0] != "1") return null
            val payload = "1\n${lines[1]}\n${lines[2]}\n"
            if (sha256(payload) != lines[3] || !GpuFrequencyPolicy.isValid(lines[2])) {
                null
            } else {
                lines[1] to lines[2]
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun hasBackup(): Boolean = backup.exists() || legacyBackup.exists()

    private fun stopGameTelemetry() {
        gpuLoadSampler.stop()
    }

    private fun shutdownGameTelemetry() {
        gpuLoadSampler.shutdown()
    }

    private fun sha256(value: String): String {
        val bytes = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
