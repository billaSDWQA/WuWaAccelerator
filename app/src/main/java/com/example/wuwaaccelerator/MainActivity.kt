package com.example.wuwaaccelerator

import android.Manifest
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Point
import android.hardware.HardwareBuffer
import android.os.Bundle
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.Surface
import android.widget.Button
import android.widget.TextView
import android.widget.Switch
import androidx.appcompat.app.AppCompatActivity
import com.lsfg.android.session.NativeBridge
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicLong
import java.util.Locale
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQUEST_SHIZUKU_PERMISSION = 1207
        private const val REQUEST_NOTIFICATION_PERMISSION = 1208
        private const val FOREGROUND_SERVICE_READY_TIMEOUT_MS = 5000L
    }

    private lateinit var statusView: TextView
    @Volatile private var acceleratorService: IAcceleratorService? = null
    @Volatile private var serviceBound = false
    private var bindingInProgress = false
    private val capturedFrames = AtomicLong(0)
    private var selectedMultiplier = 2
    private var animeModeEnabled = false
    @Volatile private var zeroFgReady = false
    @Volatile private var zeroFgStarting = false
    @Volatile private var zeroFgWidth = 0
    @Volatile private var zeroFgHeight = 0
    @Volatile private var zeroFgLatestSurface: Surface? = null
    @Volatile private var zeroFgLatestWidth = 0
    @Volatile private var zeroFgLatestHeight = 0
    @Volatile private var zeroFgStopping = false
    @Volatile private var zeroFgCaptureStarting = false
    @Volatile private var zeroFgCaptureStarted = false
    @Volatile private var zeroFgGeneration = 0L
    private val zeroFgNativeLock = Any()
    private val zeroFgCaptureLifecycleLock = Any()
    private var zeroFgOverlay: ZeroFgOverlayController? = null
    private val foregroundServiceHandler = Handler(Looper.getMainLooper())
    @Volatile private var foregroundServiceStarting = false
    private var foregroundServiceReadyReceiver: BroadcastReceiver? = null
    private var foregroundServiceReadyTimeout: Runnable? = null
    private var foregroundServiceReadyCallback: ((Boolean) -> Unit)? = null

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(packageName, GpuUserService::class.java.name)
        )
            .daemon(true)
            .processNameSuffix("accelerator")
            .version(16)
    }

    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_SHIZUKU_PERMISSION) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    connectAndStart()
                } else {
                    showStatus("Shizuku 權限遭拒絕；沒有修改任何 GPU 設定")
                }
            }
        }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        runOnUiThread { connectAndStart() }
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        runOnUiThread {
            acceleratorService = null
            serviceBound = false
            bindingInProgress = false
            showStatus("Shizuku 服務已中斷；Game Mode 備份會在服務重新啟動時檢查還原")
        }
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            bindingInProgress = false
            if (binder == null) {
                serviceBound = false
                showStatus("Shizuku 服務回傳空連線")
                return
            }

            serviceBound = true
            val remote = IAcceleratorService.Stub.asInterface(binder)
            acceleratorService = remote

            thread(name = "WuWa-Service-Connect") {
                val started = runCatching { remote.startMonitoring() }.getOrDefault(false)
                val currentStatus = runCatching { remote.getStatus() }
                    .getOrElse { "無法讀取加速服務狀態：${it.message}" }

                runOnUiThread {
                    showStatus(
                        if (started) currentStatus
                        else "加速未能啟動：$currentStatus"
                    )
                }
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            acceleratorService = null
            serviceBound = false
            bindingInProgress = false
            showStatus("加速服務已中斷；重新連線後會先檢查並還原 Game Mode 備份")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching {
            NativeBridge.initCrashReporter(
                "${filesDir.absolutePath}/zerofg_native_crash.txt",
                "${filesDir.absolutePath}/zerofg_native.log"
            )
        }
        setContentView(R.layout.activity_main)

        statusView = findViewById(R.id.tv_status)
        val framegenPrefs = getSharedPreferences("zerofg_session", MODE_PRIVATE)
        selectedMultiplier = framegenPrefs.getInt("multiplier", 2).coerceIn(2, 4)
        animeModeEnabled = framegenPrefs.getBoolean("anime_mode", false)
        findViewById<Button>(R.id.btn_start).setOnClickListener { connectAndStart() }
        findViewById<Button>(R.id.btn_capture).setOnClickListener { startShizukuCaptureTest() }
        findViewById<Button>(R.id.btn_capture_stop).setOnClickListener { stopShizukuCaptureTest() }
        findViewById<Button>(R.id.btn_stop).setOnClickListener { stopAndRestore() }
        findViewById<Button>(R.id.btn_multiplier_2).setOnClickListener { setZeroFgMultiplier(2) }
        findViewById<Button>(R.id.btn_multiplier_3).setOnClickListener { setZeroFgMultiplier(3) }
        findViewById<Button>(R.id.btn_multiplier_4).setOnClickListener { setZeroFgMultiplier(4) }
        findViewById<Switch>(R.id.switch_anime_mode).apply {
            isChecked = animeModeEnabled
            setOnCheckedChangeListener { button, enabled ->
                if (!zeroFgReady) {
                    button.isChecked = animeModeEnabled
                } else {
                    animeModeEnabled = enabled
                    framegenPrefs.edit().putBoolean("anime_mode", enabled).apply()
                    runCatching { NativeBridge.setAnimeMode(enabled) }
                        .onFailure { showStatus("Anime Mode 切換失敗：" + it.message) }
                }
            }
        }
        setZeroFgControlsEnabled(false)

        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)

        if (Shizuku.pingBinder()) {
            connectAndStart()
        } else {
            showStatus("請先啟動 Shizuku，然後按「啟動順滑加速」")
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    override fun onDestroy() {
        clearForegroundServiceStart()
        stopZeroFgPipeline(acceleratorService, removeOverlay = true)
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)

        // The UserService is a daemon; unbind this Activity without destroying it.
        if (serviceBound || bindingInProgress) {
            runCatching {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, false)
            }
        }

        super.onDestroy()
    }

    private fun connectAndStart() {
        if (!Shizuku.pingBinder()) {
            showStatus("Shizuku 尚未啟動；未修改任何設定")
            return
        }

        if (Shizuku.isPreV11()) {
            showStatus("目前 Shizuku 版本過舊，請更新 Shizuku")
            return
        }

        val permissionGranted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (exception: Exception) {
            showStatus("無法檢查 Shizuku 權限：${exception.message}")
            return
        }

        if (!permissionGranted) {
            showStatus("等待 Shizuku 授權")
            runCatching { Shizuku.requestPermission(REQUEST_SHIZUKU_PERMISSION) }
                .onFailure { showStatus("無法請求 Shizuku 權限：${it.message}") }
            return
        }

        val currentService = acceleratorService
        if (serviceBound && currentService != null) {
            if (currentService.asBinder().isBinderAlive) {
                thread(name = "WuWa-Service-Start") {
                    val started = runCatching { currentService.startMonitoring() }.getOrDefault(false)
                    val currentStatus = runCatching { currentService.getStatus() }
                        .getOrElse { "服務錯誤：${it.message}" }
                    runOnUiThread {
                        showStatus(
                            if (started) currentStatus
                            else "自動加速未能啟動：$currentStatus"
                        )
                    }
                }
                return
            }
            acceleratorService = null
            serviceBound = false
        }

        if (bindingInProgress) return

        bindingInProgress = true
        showStatus("正在連接 Shizuku GPU 控制服務…")
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        } catch (exception: Exception) {
            bindingInProgress = false
            serviceBound = false
            showStatus("連接 Shizuku 服務失敗：${exception.message}")
        }
    }

    private fun startShizukuCaptureTest() {
        if (zeroFgStarting || zeroFgReady || zeroFgStopping ||
            zeroFgCaptureStarting || zeroFgCaptureStarted || foregroundServiceStarting
        ) {
            showStatus("ZeroFG 已在啟動或執行中；拒絕重複啟動")
            return
        }

        val remote = acceleratorService
        if (!serviceBound || remote == null || !remote.asBinder().isBinderAlive) {
            showStatus("Shizuku 服務尚未連線；先按啟動順滑加速完成連線")
            connectAndStart()
            return
        }

        val accessibility = ZeroFgAccessibilityService.current()
        if (accessibility == null) {
            showStatus("請先到無障礙設定啟用「WuWa ZeroFG 觸控穿透服務」，返回後再次啟動")
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }

        val targetUid = TargetGameProfile.resolveUid { packageName ->
            packageManager.getApplicationInfo(packageName, 0).uid
        }
        if (targetUid == null) {
            showStatus("找不到 Samsung Galaxy Store 版鳴潮；不會切換或擷取 Google Play 版")
            return
        }

        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            showStatus("需要通知權限才能顯示持續運作指示；授權後請再次啟動 ZeroFG")
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATION_PERMISSION)
            return
        }
        val notificationManager = getSystemService(NotificationManager::class.java)
        if (!notificationManager.areNotificationsEnabled() ||
            notificationManager.getNotificationChannel("wuwa_zerofg_session")?.importance == NotificationManager.IMPORTANCE_NONE
        ) {
            showStatus("ZeroFG 通知目前被系統停用；請先開啟應用程式與 ZeroFG 通知頻道")
            return
        }

        // Mark the asynchronous startup as in-flight before requesting foreground promotion.
        zeroFgStarting = true
        // Do not create the overlay or Vulkan context until the service confirms
        // that startForeground() actually succeeded.
        if (!startZeroFgForegroundService { promoted ->
                if (!promoted || isFinishing || isDestroyed) {
                    zeroFgStarting = false
                    stopZeroFgForegroundService()
                    showStatus("ZeroFG 前景服務未能確認成功啟動；已中止補幀流程")
                    return@startZeroFgForegroundService
                }
                stopZeroFgPipeline(remote, removeOverlay = true, stopNotification = false) {
                    val activeAccessibility = ZeroFgAccessibilityService.current() ?: accessibility
                    showZeroFgOverlay(activeAccessibility, remote, targetUid)
                }
            }
        ) {
            zeroFgStarting = false
            showStatus("無法要求啟動 ZeroFG 常駐通知服務；已中止補幀啟動")
            return
        }
    }

    private fun showZeroFgOverlay(
        accessibility: ZeroFgAccessibilityService,
        remote: IAcceleratorService,
        targetUid: Int
    ) {
        if (isFinishing || isDestroyed) return
        val overlay = ZeroFgOverlayController(
            service = accessibility,
            onSurfaceChanged = { surface, width, height ->
                onZeroFgSurfaceChanged(remote, targetUid, TargetGameProfile.PACKAGE_NAME, surface, width, height)
            },
            onSurfaceDestroyed = {
                zeroFgLatestSurface = null
                zeroFgLatestWidth = 0
                zeroFgLatestHeight = 0
                if (!zeroFgStopping) {
                    zeroFgReady = false
                    stopZeroFgPipeline(remote, removeOverlay = false) {
                        val latest = zeroFgLatestSurface
                        if (latest != null) {
                            onZeroFgSurfaceChanged(
                                remote, targetUid, TargetGameProfile.PACKAGE_NAME,
                                latest, zeroFgLatestWidth, zeroFgLatestHeight
                            )
                        }
                    }
                }
            }
        )
        zeroFgOverlay = overlay
        if (!overlay.show()) {
            zeroFgOverlay = null
            stopZeroFgForegroundService()
            showStatus("無法建立觸控穿透輸出層；請確認 ZeroFG 無障礙服務仍保持啟用")
        } else {
            showStatus("ZeroFG 輸出層已建立，正在初始化 Vulkan…")
        }
    }

    private fun initZeroFgNativeContext(width: Int, height: Int): Int {
        return NativeBridge.initContext(
            cacheDir.absolutePath,
            width,
            height,
            selectedMultiplier,
            1.0f,
            true,
            false,
            true,
            false,
            false, 0, 2, 0.0f, 0.0f, 0.0f, false,
            false, 0, 0.0f, 1.0f, 0.0f, 0.0f,
            false, 0, 0, 1.0f, 0.0f, 0.0f,
            60,
            0.125f, 4.0f, 2.0f,
            2
        )
    }

    @Suppress("DEPRECATION")
    private fun currentDisplayVsyncPeriodNs(): Long {
        val refreshRate = runCatching { windowManager.defaultDisplay.refreshRate }
            .getOrNull()?.takeIf { it.isFinite() && it >= 30f } ?: 60f
        return (1_000_000_000.0 / refreshRate.toDouble()).toLong()
    }

    private fun startZeroFgForegroundService(onReady: (Boolean) -> Unit): Boolean {
        if (foregroundServiceStarting) return false
        foregroundServiceStarting = true
        foregroundServiceReadyCallback = onReady

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: android.content.Context?, intent: Intent?) {
                if (intent?.action != ZeroFgForegroundService.ACTION_PROMOTION_RESULT) return
                finishForegroundServiceStart(
                    intent.getBooleanExtra(ZeroFgForegroundService.EXTRA_PROMOTED, false)
                )
            }
        }
        foregroundServiceReadyReceiver = receiver

        return try {
            val filter = IntentFilter(ZeroFgForegroundService.ACTION_PROMOTION_RESULT)
            androidx.core.content.ContextCompat.registerReceiver(
                this,
                receiver,
                filter,
                androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED
            )

            val timeout = Runnable {
                finishForegroundServiceStart(false)
            }
            foregroundServiceReadyTimeout = timeout
            foregroundServiceHandler.postDelayed(timeout, FOREGROUND_SERVICE_READY_TIMEOUT_MS)

            startForegroundService(Intent(this, ZeroFgForegroundService::class.java))
            true
        } catch (exception: Exception) {
            clearForegroundServiceStart()
            runCatching { stopService(Intent(this, ZeroFgForegroundService::class.java)) }
            showStatus("無法啟動 ZeroFG 常駐通知：" + exception.message)
            false
        }
    }

    private fun finishForegroundServiceStart(promoted: Boolean) {
        if (!foregroundServiceStarting) return
        val callback = foregroundServiceReadyCallback
        clearForegroundServiceStart()
        callback?.invoke(promoted)
    }

    private fun clearForegroundServiceStart() {
        foregroundServiceReadyTimeout?.let(foregroundServiceHandler::removeCallbacks)
        foregroundServiceReadyTimeout = null
        foregroundServiceReadyReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
        }
        foregroundServiceReadyReceiver = null
        foregroundServiceReadyCallback = null
        foregroundServiceStarting = false
    }

    private fun stopZeroFgForegroundService() {
        clearForegroundServiceStart()
        runCatching { stopService(Intent(this, ZeroFgForegroundService::class.java)) }
    }

    private fun setZeroFgControlsEnabled(enabled: Boolean) {
        findViewById<Button>(R.id.btn_multiplier_2).isEnabled = enabled
        findViewById<Button>(R.id.btn_multiplier_3).isEnabled = enabled
        findViewById<Button>(R.id.btn_multiplier_4).isEnabled = enabled
        findViewById<Switch>(R.id.switch_anime_mode).isEnabled = enabled
    }

    private fun setZeroFgMultiplier(multiplier: Int) {
        val value = multiplier.coerceIn(2, 4)
        if (!zeroFgReady) return
        runCatching { NativeBridge.setMultiplier(value) }
            .onSuccess {
                selectedMultiplier = value
                getSharedPreferences("zerofg_session", MODE_PRIVATE)
                    .edit().putInt("multiplier", value).apply()
                showStatus("ZeroFG 倍率已即時切換為 ${value}×；不需要重建 Vulkan context")
            }
            .onFailure { showStatus("ZeroFG 倍率切換失敗：" + it.message) }
    }

    private fun onZeroFgSurfaceChanged(
        remote: IAcceleratorService,
        targetUid: Int,
        gamePackage: String,
        surface: Surface,
        width: Int,
        height: Int
    ) {
        if (width <= 0 || height <= 0) return
        zeroFgLatestSurface = surface
        zeroFgLatestWidth = width
        zeroFgLatestHeight = height
        if (zeroFgStopping) return

        if (zeroFgReady && width == zeroFgWidth && height == zeroFgHeight) {
            runCatching {
                synchronized(zeroFgNativeLock) {
                    NativeBridge.setOutputSurface(surface, width, height)
                }
            }.onFailure {
                val message = "ZeroFG 輸出 Surface 更新失敗：" + it.message
                stopZeroFgPipeline(remote, removeOverlay = true) {
                    showStatus(message)
                }
            }
            return
        }
        if (zeroFgStarting) return

        val hasOldContext = zeroFgWidth > 0 && zeroFgHeight > 0
        if (hasOldContext || zeroFgCaptureStarted || zeroFgCaptureStarting) {
            stopZeroFgPipeline(remote, removeOverlay = false) {
                val latest = zeroFgLatestSurface
                if (latest != null) {
                    onZeroFgSurfaceChanged(
                        remote, targetUid, gamePackage, latest,
                        zeroFgLatestWidth, zeroFgLatestHeight
                    )
                }
            }
            return
        }

        zeroFgStarting = true
        val initWidth = width
        val initHeight = height
        val generation = zeroFgGeneration
        zeroFgWidth = initWidth
        zeroFgHeight = initHeight

        thread(name = "WuWa-ZeroFG-Init") {
            val result = synchronized(zeroFgNativeLock) {
                if (generation != zeroFgGeneration || zeroFgStopping) {
                    null
                } else {
                    runCatching {
                        NativeBridge.setOutputSurface(surface, initWidth, initHeight)
                        val rc = initZeroFgNativeContext(initWidth, initHeight)
                        if (rc == 0) {
                            NativeBridge.setAnimeMode(animeModeEnabled)
                            NativeBridge.setMultiplier(selectedMultiplier)
                            NativeBridge.setAntiArtifacts(true)
                            NativeBridge.setPacingParams(60, 0.125f, 4.0f, 2.0f, 2)
                            NativeBridge.setVsyncPeriodNs(currentDisplayVsyncPeriodNs())
                        }
                        if (generation != zeroFgGeneration || zeroFgStopping) {
                            runCatching { NativeBridge.setOutputSurface(null, 0, 0) }
                            runCatching { NativeBridge.destroyContext() }
                            null
                        } else {
                            rc
                        }
                    }.getOrElse {
                        runOnUiThread { showStatus("ZeroFG Vulkan 初始化例外：" + it.message) }
                        -999
                    }
                }
            }

            if (result == null) return@thread

            runOnUiThread {
                if (generation != zeroFgGeneration || zeroFgStopping) return@runOnUiThread
                zeroFgStarting = false

                val latestSurface = zeroFgLatestSurface
                if (latestSurface == null) {
                    zeroFgReady = false
                    synchronized(zeroFgNativeLock) {
                        runCatching { NativeBridge.setOutputSurface(null, 0, 0) }
                        runCatching { NativeBridge.destroyContext() }
                    }
                    zeroFgWidth = 0
                    zeroFgHeight = 0
                    return@runOnUiThread
                }

                if (zeroFgLatestWidth != initWidth || zeroFgLatestHeight != initHeight) {
                    zeroFgReady = false
                    synchronized(zeroFgNativeLock) {
                        runCatching { NativeBridge.setOutputSurface(null, 0, 0) }
                        runCatching { NativeBridge.destroyContext() }
                    }
                    zeroFgWidth = 0
                    zeroFgHeight = 0
                    onZeroFgSurfaceChanged(
                        remote, targetUid, gamePackage, latestSurface,
                        zeroFgLatestWidth, zeroFgLatestHeight
                    )
                    return@runOnUiThread
                }

                if (result != 0) {
                    zeroFgReady = false
                    setZeroFgControlsEnabled(false)
                    stopZeroFgForegroundService()
                    synchronized(zeroFgNativeLock) {
                        runCatching { NativeBridge.setOutputSurface(null, 0, 0) }
                        runCatching { NativeBridge.destroyContext() }
                    }
                    zeroFgWidth = 0
                    zeroFgHeight = 0
                    showStatus(
                        if (result == 1) {
                            "ZeroFG 未啟動：此 GPU／Vulkan 組態未通過補幀能力檢查（code=$result）"
                        } else {
                            "ZeroFG Vulkan 初始化失敗（code=$result）；不會假裝成補幀成功"
                        }
                    )
                    return@runOnUiThread
                }

                if (latestSurface !== surface) {
                    runCatching {
                        synchronized(zeroFgNativeLock) {
                            NativeBridge.setOutputSurface(latestSurface, initWidth, initHeight)
                        }
                    }.onFailure {
                        zeroFgReady = false
                        val message = "ZeroFG 新 Surface 接管失敗：" + it.message
                        stopZeroFgPipeline(remote, removeOverlay = true) {
                            showStatus(message)
                        }
                        return@runOnUiThread
                    }
                }

                zeroFgReady = true
                setZeroFgControlsEnabled(true)
                startNativeShizukuCapture(
                    remote, targetUid, gamePackage, initWidth, initHeight, generation
                )
                showStatus("ZeroFG 已初始化；正在等待 Samsung Store 版鳴潮畫面")
            }
        }
    }

    private fun startNativeShizukuCapture(
        remote: IAcceleratorService,
        targetUid: Int,
        gamePackage: String,
        width: Int,
        height: Int,
        generation: Long
    ) {
        capturedFrames.set(0)
        NativeBridge.setShizukuTimingEnabled(true)
        val callback = object : IScreenCaptureCallback.Stub() {
            private var previousCaptureTimestampNs = 0L
            override fun onFrame(buffer: HardwareBuffer, timestampNs: Long) {
                try {
                    if (zeroFgReady && generation == zeroFgGeneration && !zeroFgStopping) {
                        val frameTimeNs = if (previousCaptureTimestampNs > 0L && timestampNs > previousCaptureTimestampNs) {
                            timestampNs - previousCaptureTimestampNs
                        } else 0L
                        previousCaptureTimestampNs = timestampNs
                        val targetPeriodNs = 1_000_000_000L / 30L
                        val pacingJitterNs = if (frameTimeNs > 0L) abs(frameTimeNs - targetPeriodNs) else 0L
                        if (frameTimeNs > 0L) {
                            NativeBridge.reportShizukuTiming(timestampNs, frameTimeNs, pacingJitterNs)
                        }
                        // Native pushFrame retains the HardwareBuffer and waits for its copy.
                        NativeBridge.pushFrame(buffer, timestampNs)
                    }
                } catch (t: Throwable) {
                    runOnUiThread { showStatus("ZeroFG 收到影格但交接原生管線失敗：" + t.message) }
                    // Propagate the failure across Binder so the privileged
                    // capture worker stops instead of reporting a false success.
                    throw t
                } finally {
                    runCatching { buffer.close() }
                }

                if (generation != zeroFgGeneration) return
                val count = capturedFrames.incrementAndGet()
                if (count == 1L || count % 30L == 0L) {
                    val generated = runCatching { NativeBridge.getGeneratedFrameCount() }.getOrDefault(0L)
                    val posted = runCatching { NativeBridge.getPostedFrameCount() }.getOrDefault(0L)
                    val unique = runCatching { NativeBridge.getUniqueCaptureCount() }.getOrDefault(0L)
                    val queueMs = runCatching { NativeBridge.getAverageQueueMs() }.getOrDefault(0.0)
                    val latency = runCatching { NativeBridge.getAverageLatencyMs() }.getOrDefault(0.0)
                    val queueText = String.format(Locale.US, "%.2f", queueMs)
                    val latencyText = String.format(Locale.US, "%.2f", latency)
                    runOnUiThread {
                        if (generation == zeroFgGeneration && !isFinishing && !isDestroyed) {
                            showStatus(
                                "ZeroFG 本機補幀管線運作中\n" +
                                    "目標：$gamePackage（UID $targetUid）\n" +
                                    "擷取：$count｜獨立畫面：$unique｜生成：$generated｜呈現：$posted\n" +
                                    "Native Queue：$queueText ms\n" +
                                    "原生擷取至呈現平均：$latencyText ms\n" +
                                    "輸入：" + width + "x" + height
                            )
                        }
                    }
                }
            }

            override fun onError(message: String?) {
                if (generation == zeroFgGeneration) {
                    runOnUiThread { showStatus("Shizuku 擷取錯誤：" + (message ?: "未知錯誤")) }
                }
            }
        }

        thread(name = "WuWa-Capture-Start") {
            val started = synchronized(zeroFgCaptureLifecycleLock) {
                if (generation != zeroFgGeneration || !zeroFgReady || zeroFgStopping) {
                    false
                } else {
                    zeroFgCaptureStarting = true
                    val ok = runCatching {
                        remote.startScreenCapture(targetUid, width, height, 30, callback)
                    }.getOrElse {
                        runOnUiThread { showStatus("呼叫 Shizuku 擷取失敗：" + it.message) }
                        false
                    }
                    zeroFgCaptureStarted = ok
                    zeroFgCaptureStarting = false
                    ok
                }
            }

            if (generation != zeroFgGeneration) return@thread
            val detail = runCatching { remote.getScreenCaptureStatus() }
                .getOrDefault("無法讀取擷取狀態")
            runOnUiThread {
                if (generation == zeroFgGeneration) {
                    if (started) {
                        showStatus("ZeroFG 已連接 Shizuku；$detail")
                    } else {
                        val message = "無法啟動 Shizuku 擷取：$detail"
                        stopZeroFgPipeline(remote, removeOverlay = true) {
                            showStatus(message)
                        }
                    }
                }
            }
        }
    }

    /**
     * Stop and join the Shizuku capture worker before releasing Vulkan/AHB
     * resources. A timeout or disconnected service keeps the context alive.
     */
    private fun stopZeroFgPipeline(
        remote: IAcceleratorService? = acceleratorService,
        removeOverlay: Boolean = true,
        stopNotification: Boolean = true,
        onStopped: (() -> Unit)? = null
    ) {
        val generation = ++zeroFgGeneration
        zeroFgReady = false
        setZeroFgControlsEnabled(false)
        zeroFgStarting = false
        zeroFgStopping = true

        thread(name = "WuWa-ZeroFG-Stop") {
            val stopped = if (remote == null) {
                !zeroFgCaptureStarted && !zeroFgCaptureStarting
            } else {
                synchronized(zeroFgCaptureLifecycleLock) {
                    val ok = runCatching { remote.stopScreenCapture() }.getOrDefault(false)
                    if (ok) {
                        zeroFgCaptureStarted = false
                        zeroFgCaptureStarting = false
                    }
                    ok
                }
            }

            if (!stopped) {
                runOnUiThread {
                    if (generation == zeroFgGeneration) {
                        zeroFgStopping = false
                        showStatus(
                            "擷取回呼尚未確認退出或 Shizuku 已中斷；已保留 ZeroFG Vulkan context，請重新連線後停止"
                        )
                    }
                }
                return@thread
            }

            synchronized(zeroFgNativeLock) {
                runCatching { NativeBridge.setShizukuTimingEnabled(false) }
                runCatching { NativeBridge.setOutputSurface(null, 0, 0) }
                runCatching { NativeBridge.destroyContext() }
            }

            runOnUiThread {
                if (generation != zeroFgGeneration) return@runOnUiThread
                zeroFgWidth = 0
                zeroFgHeight = 0

                if (removeOverlay) {
                    if (stopNotification) stopZeroFgForegroundService()
                    // Keep the stopping guard active while close() invokes surfaceDestroyed().
                    zeroFgOverlay?.close()
                    zeroFgOverlay = null
                    zeroFgLatestSurface = null
                    zeroFgLatestWidth = 0
                    zeroFgLatestHeight = 0
                }

                zeroFgStopping = false
                onStopped?.invoke()
            }
        }
    }

    private fun stopShizukuCaptureTest() {
        stopZeroFgPipeline(acceleratorService, removeOverlay = true) {
            val detail = runCatching { acceleratorService?.getScreenCaptureStatus() }
                .getOrDefault("Shizuku 擷取已停止")
            showStatus("$detail；ZeroFG 已停止")
        }
    }

    private fun stopAndRestore() {
        val remote = acceleratorService
        if (!serviceBound || remote == null) {
            showStatus("目前沒有連線中的加速服務")
            return
        }

        showStatus("正在要求 Shizuku 停止控制、停止擷取並還原所有系統設定…")
        thread(name = "WuWa-Service-Stop") {
            // Serialize against startScreenCapture(). UserService restores system
            // settings even when its capture worker cannot exit before timeout.
            val restored = synchronized(zeroFgCaptureLifecycleLock) {
                runCatching { remote.stopAndRestore() }.getOrDefault(false)
            }
            val currentStatus = runCatching { remote.getStatus() }
                .getOrElse { "無法讀取還原結果：" + it.message }
            val captureStatus = runCatching { remote.getScreenCaptureStatus() }
                .getOrElse { "無法讀取擷取狀態：" + it.message }

            runOnUiThread {
                if (restored) {
                    // stopAndRestore() returning true guarantees the Shizuku worker
                    // and all in-flight Binder callbacks have exited. Only now may
                    // the native Vulkan context and output Surface be destroyed.
                    zeroFgCaptureStarted = false
                    zeroFgCaptureStarting = false
                    stopZeroFgPipeline(remote = null, removeOverlay = true) {
                        showStatus("$currentStatus；$captureStatus；ZeroFG 原生資源已安全釋放")
                        runCatching {
                            Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
                        }
                        acceleratorService = null
                        serviceBound = false
                        bindingInProgress = false
                    }
                } else {
                    // System settings restoration was attempted independently of
                    // capture shutdown. Keep native resources and the UserService
                    // alive until the callback is confirmed to have exited.
                    showStatus(
                        "$currentStatus；$captureStatus；尚未確認完整停止，已保留 ZeroFG 原生資源。" +
                            "若系統設定仍待還原，UserService 會自動重試；擷取退出後請再次按停止"
                    )
                }
            }
        }
    }

    private fun refreshStatus() {
        val remote = acceleratorService ?: return
        thread(name = "WuWa-Service-Status") {
            val currentStatus = runCatching { remote.getStatus() }.getOrNull() ?: return@thread
            runOnUiThread {
                if (!isFinishing && !isDestroyed) showStatus(currentStatus)
            }
        }
    }

    private fun showStatus(message: String) {
        if (::statusView.isInitialized) statusView.text = message
    }
}
