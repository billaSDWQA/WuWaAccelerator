package com.example.wuwaaccelerator

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Point
import android.hardware.HardwareBuffer
import android.os.Bundle
import android.os.IBinder
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import rikka.shizuku.Shizuku
import kotlin.concurrent.thread
import java.util.concurrent.atomic.AtomicLong

class MainActivity : AppCompatActivity() {

    companion object {
        private const val REQUEST_SHIZUKU_PERMISSION = 1207
    }

    private lateinit var statusView: TextView
    @Volatile private var acceleratorService: IAcceleratorService? = null
    @Volatile private var serviceBound = false
    private var bindingInProgress = false
    private val capturedFrames = AtomicLong(0)

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(packageName, GpuUserService::class.java.name)
        )
            .daemon(true)
            .processNameSuffix("accelerator")
            .version(15)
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
        setContentView(R.layout.activity_main)

        statusView = findViewById(R.id.tv_status)
        findViewById<Button>(R.id.btn_start).setOnClickListener { connectAndStart() }
        findViewById<Button>(R.id.btn_capture).setOnClickListener { startShizukuCaptureTest() }
        findViewById<Button>(R.id.btn_capture_stop).setOnClickListener { stopShizukuCaptureTest() }
        findViewById<Button>(R.id.btn_stop).setOnClickListener { stopAndRestore() }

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
        runCatching { acceleratorService?.stopScreenCapture() }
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
        val remote = acceleratorService
        if (!serviceBound || remote == null || !remote.asBinder().isBinderAlive) {
            showStatus("Shizuku 服務尚未連線；先按啟動順滑加速完成連線")
            connectAndStart()
            return
        }
        val gamePackage = listOf("com.kurogame.wutheringwaves.samsung", "com.kurogame.wutheringwaves.global")
            .firstOrNull { name -> runCatching { packageManager.getApplicationInfo(name, 0) }.isSuccess }
        if (gamePackage == null) {
            showStatus("找不到鳴潮安裝包；無法取得目標 UID")
            return
        }
        val targetUid = packageManager.getApplicationInfo(gamePackage, 0).uid
        val size = Point()
        @Suppress("DEPRECATION")
        windowManager.defaultDisplay.getRealSize(size)
        capturedFrames.set(0)
        val callback = object : IScreenCaptureCallback.Stub() {
            override fun onFrame(buffer: HardwareBuffer, timestampNs: Long) {
                val count = capturedFrames.incrementAndGet()
                val frameInfo = "${buffer.width}x${buffer.height} fmt=${buffer.format}"
                runCatching { buffer.close() }
                if (count == 1L || count % 30L == 0L) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            showStatus("Shizuku 特權擷取測試中\n套件：$gamePackage\n目標 UID：$targetUid\n已收到：$count 張\n緩衝區：$frameInfo")
                        }
                    }
                }
            }

            override fun onError(message: String?) {
                runOnUiThread { showStatus("Shizuku 擷取錯誤：" + (message ?: "未知錯誤")) }
            }
        }
        thread(name = "WuWa-Capture-Start") {
            val started = runCatching {
                remote.startScreenCapture(targetUid, size.x, size.y, 30, callback)
            }.getOrElse {
                runOnUiThread { showStatus("呼叫 Shizuku 擷取失敗：" + it.message) }
                false
            }
            val detail = runCatching { remote.getScreenCaptureStatus() }.getOrDefault("無法讀取擷取狀態")
            runOnUiThread { showStatus(if (started) detail else "無法啟動特權擷取：" + detail) }
        }
    }

    private fun stopShizukuCaptureTest() {
        val remote = acceleratorService
        if (!serviceBound || remote == null) {
            showStatus("Shizuku 服務尚未連線")
            return
        }
        thread(name = "WuWa-Capture-Stop") {
            runCatching { remote.stopScreenCapture() }
            val detail = runCatching { remote.getScreenCaptureStatus() }.getOrDefault("已送出停止要求")
            runOnUiThread { showStatus(detail) }
        }
    }

    private fun stopAndRestore() {
        val remote = acceleratorService
        if (!serviceBound || remote == null) {
            showStatus("目前沒有連線中的加速服務")
            return
        }

        showStatus("正在停止擷取、停止加速並還原原始 Game Mode…")
        thread(name = "WuWa-Service-Stop") {
            runCatching { remote.stopScreenCapture() }
            val restored = runCatching { remote.stopAndRestore() }.getOrDefault(false)
            val currentStatus = runCatching { remote.getStatus() }
                .getOrElse { "無法讀取還原結果：${it.message}" }

            runOnUiThread {
                showStatus(currentStatus)
                if (restored) {
                    runCatching {
                        Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
                    }
                    acceleratorService = null
                    serviceBound = false
                    bindingInProgress = false
                } else {
                    showStatus("$currentStatus；服務與備份保留，會繼續嘗試還原")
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
