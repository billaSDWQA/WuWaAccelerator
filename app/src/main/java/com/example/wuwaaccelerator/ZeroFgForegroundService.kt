package com.example.wuwaaccelerator

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log

/** Persistent indicator for the local ZeroFG session. */
class ZeroFgForegroundService : Service() {

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = buildNotification()
        val promoted = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        }.onFailure {
            Log.e(TAG, "Unable to enter ZeroFG foreground state", it)
        }.isSuccess

        // startForegroundService() only confirms that Android accepted the request.
        // Tell the Activity whether this service actually entered foreground state.
        sendBroadcast(
            Intent(ACTION_PROMOTION_RESULT)
                .setPackage(packageName)
                .putExtra(EXTRA_PROMOTED, promoted)
        )
        if (!promoted) stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "ZeroFG 補幀狀態",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "顯示本機 ZeroFG 補幀工作是否正在執行"
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("WuWa Accelerator · ZeroFG")
            .setContentText("本機補幀工作已啟動（Samsung Store 鳴潮）")
            .setContentIntent(openApp)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        const val ACTION_PROMOTION_RESULT =
            "com.example.wuwaaccelerator.action.ZERO_FG_FOREGROUND_PROMOTION_RESULT"
        const val EXTRA_PROMOTED = "extra_foreground_promoted"

        private const val TAG = "ZeroFgForegroundService"
        private const val CHANNEL_ID = "wuwa_zerofg_session"
        private const val NOTIFICATION_ID = 4107
    }
}
