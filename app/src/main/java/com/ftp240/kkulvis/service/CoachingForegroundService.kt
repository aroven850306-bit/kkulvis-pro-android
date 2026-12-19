package com.ftp240.kkulvis.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.ftp240.kkulvis.MainActivity

/**
 * 화면이 꺼지거나 앱이 백그라운드로 가도 마이크·블루투스 센서·음성 코칭이 계속 살아 있도록
 * 안드로이드에 "지금 마이크를 쓰는 중"이라고 알리는 포그라운드 서비스.
 *
 * Android 14(API 34)부터는 서비스 종류(microphone / connectedDevice / location)를 명시하지 않으면
 * 백그라운드에서 마이크가 무음으로 막히거나 앱이 강제 종료됩니다.
 */
class CoachingForegroundService : Service() {

    companion object {
        const val ACTION_START = "com.ftp240.kkulvis.action.START_COACHING"
        const val ACTION_STOP = "com.ftp240.kkulvis.action.STOP_COACHING"
        // 알림창 [꿀비스 종료] 버튼 → MainActivity가 받아서 앱 전체를 종료
        const val ACTION_EXIT_APP = "com.ftp240.kkulvis.action.EXIT_APP"
        private const val CHANNEL_ID = "kkulvis_coaching"
        private const val NOTIFICATION_ID = 2401
    }

    private var serviceWakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                releaseWakeLock()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } else {
                    @Suppress("DEPRECATION")
                    stopForeground(true)
                }
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                startAsForeground()
                acquireWakeLock()
            }
        }
        // 시스템이 서비스를 죽여도 자동 재시작하지 않음 (재시작 시 Activity 없이 마이크를 쓸 수 없기 때문)
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        createChannel()
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val mic = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            val ble = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            val gps = ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            // 마이크 + 블루투스 센서 + GPS(야외) 순서로 시도하고, 권한이 없는 항목은 빼고 다시 시도
            val candidates = listOf(mic or ble or gps, mic or ble, mic or gps, mic, ble or gps, ble)
            var started = false
            for (type in candidates) {
                try {
                    startForeground(NOTIFICATION_ID, notification, type)
                    started = true
                    break
                } catch (_: Exception) {}
            }
            if (!started) startForeground(NOTIFICATION_ID, notification)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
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
        val exitApp = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                action = ACTION_EXIT_APP
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("🍯 꿀비스 코칭 대기 중")
            .setContentText("화면이 꺼져도 호출어를 듣고 있어요")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "꿀비스 종료", exitApp)
            .build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, "꿀비스 코칭", NotificationManager.IMPORTANCE_LOW).apply {
                        description = "라이딩·핸즈프리 코칭이 백그라운드에서 동작 중일 때 표시"
                        setShowBadge(false)
                    }
                )
            }
        }
    }

    private fun acquireWakeLock() {
        try {
            if (serviceWakeLock?.isHeld == true) return
            val pm = getSystemService(POWER_SERVICE) as PowerManager
            serviceWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "kkulvis:ServiceWakeLock").apply {
                setReferenceCounted(false)
                acquire(6 * 60 * 60 * 1000L)
            }
        } catch (_: Exception) {}
    }

    private fun releaseWakeLock() {
        try {
            if (serviceWakeLock?.isHeld == true) serviceWakeLock?.release()
        } catch (_: Exception) {}
        serviceWakeLock = null
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }
}
