package com.example.wuwaaccelerator

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.View
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.widget.Button
import android.widget.TextView
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Test
import rikka.shizuku.Shizuku
import org.junit.runner.RunWith
import org.junit.Assert.*

@RunWith(AndroidJUnit4::class)
class ExampleInstrumentedTest {
    @Test
    fun useAppContext() {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext
        assertEquals("com.example.wuwaaccelerator", appContext.packageName)
    }

    @Test
    fun shizukuBinderIsAlive() {
        val deadline = SystemClock.elapsedRealtime() + 10_000L
        var connected = Shizuku.pingBinder()
        while (!connected && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(100L)
            connected = Shizuku.pingBinder()
        }
        assertTrue(
            "CI must install and start Shizuku before instrumentation tests",
            connected
        )
    }


    @Test
    fun shizukuCanBindUserServiceAndFailsClosedOnUnsupportedEmulator() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext

        val grantFd = instrumentation.uiAutomation.executeShellCommand(
            "pm grant ${context.packageName} moe.shizuku.manager.permission.API_V23"
        )
        ParcelFileDescriptor.AutoCloseInputStream(grantFd).use { it.readBytes() }

        assertTrue("Shizuku server must be alive", Shizuku.pingBinder())
        assertEquals(
            "CI must grant the Shizuku API permission before binding",
            PackageManager.PERMISSION_GRANTED,
            Shizuku.checkSelfPermission()
        )

        val connected = CountDownLatch(1)
        var remote: IAcceleratorService? = null
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                remote = if (binder != null) IAcceleratorService.Stub.asInterface(binder) else null
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                remote = null
            }
        }
        val args = Shizuku.UserServiceArgs(
            ComponentName(context, GpuUserService::class.java)
        ).daemon(false).processNameSuffix("ci-smoke").version(16)

        try {
            Shizuku.bindUserService(args, connection)
            assertTrue(
                "Shizuku UserService should bind within 15 seconds",
                connected.await(15, TimeUnit.SECONDS)
            )
            val service = remote
                ?: throw AssertionError("UserService must return its AIDL binder")
            assertTrue("UserService binder must be alive", service.asBinder().isBinderAlive)

            val started = service.startMonitoring()
            assertFalse(
                "Non-Samsung emulator must not enable A55 performance controls",
                started
            )
            assertTrue(
                "Unsupported emulator must be rejected explicitly",
                service.getStatus().contains("不支援裝置")
            )
        } finally {
            runCatching { Shizuku.unbindUserService(args, connection, true) }
        }
    }

    @Test
    fun declaresShizukuApiPermission() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        assertTrue(
            "App manifest must request Shizuku API_V23 permission",
            packageInfo.requestedPermissions?.contains(
                "moe.shizuku.manager.permission.API_V23"
            ) == true
        )
    }


    @Test
    fun foregroundServiceReportsSuccessfulPromotionBeforeSessionUse() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val ready = CountDownLatch(1)
        var promoted = false
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == ZeroFgForegroundService.ACTION_PROMOTION_RESULT) {
                    promoted = intent.getBooleanExtra(
                        ZeroFgForegroundService.EXTRA_PROMOTED,
                        false
                    )
                    ready.countDown()
                }
            }
        }
        val filter = IntentFilter(ZeroFgForegroundService.ACTION_PROMOTION_RESULT)

        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(receiver, filter)
            }
            context.startForegroundService(
                Intent(context, ZeroFgForegroundService::class.java)
            )
            assertTrue(
                "Foreground service must report promotion within 8 seconds",
                ready.await(8, TimeUnit.SECONDS)
            )
            assertTrue("startForeground() must succeed before ZeroFG session proceeds", promoted)
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
            context.stopService(Intent(context, ZeroFgForegroundService::class.java))
        }
    }

    @Test
    fun mainActivityLaunchesAndShowsPrimaryControls() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val intent = Intent(instrumentation.targetContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val activity = instrumentation.startActivitySync(intent)

        try {
            instrumentation.waitForIdleSync()
            instrumentation.runOnMainSync {
                assertNotNull("Title view must be present", activity.findViewById<TextView>(R.id.tv_title))
                assertNotNull("Status view must be present", activity.findViewById<TextView>(R.id.tv_status))

                val buttonIds = intArrayOf(
                    R.id.btn_start,
                    R.id.btn_capture,
                    R.id.btn_capture_stop,
                    R.id.btn_stop,
                    R.id.btn_multiplier_2,
                    R.id.btn_multiplier_3,
                    R.id.btn_multiplier_4
                )
                buttonIds.forEach { id ->
                    assertNotNull("Expected control view id=$id", activity.findViewById<View>(id))
                }

                // Frame-generation controls must remain disabled until the native
                // ZeroFG pipeline has actually initialized.
                assertFalse(activity.findViewById<Button>(R.id.btn_multiplier_2).isEnabled)
                assertFalse(activity.findViewById<Button>(R.id.btn_multiplier_3).isEnabled)
                assertFalse(activity.findViewById<Button>(R.id.btn_multiplier_4).isEnabled)
            }
        } finally {
            instrumentation.runOnMainSync { activity.finish() }
            instrumentation.waitForIdleSync()
        }
    }
}
