package com.ftp240.kkulvis.service

import android.app.*
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TelemetryState(
    val elapsedSec: Int = 0,
    val power: Int = 0,
    val hr: Int = 0,
    val cadence: Int = 0,
    val isRunning: Boolean = false
)

class CoachingForegroundService : Service() {

    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var timerJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val _state = MutableStateFlow(TelemetryState())
    val state = _state.asStateFlow()

    companion object {
        const val CHANNEL_ID = "kkulvis_coaching_channel"
        const val NOTI_ID = 1001
        const val ACTION_START = "ACTION_START"
        const val ACTION_STOP = "ACTION_STOP"
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Kkulvis::CoachingWakeLock")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startCoachingLoop()
            ACTION_STOP -> stopCoachingLoop()
        }
        return START_STICKY
    }

    private fun startCoachingLoop() {
        wakeLock?.acquire(4 * 60 * 60 * 1000L)
        startForeground(NOTI_ID, buildNotification("라이딩 시작 · 센서 대기 중"))

        timerJob?.cancel()
        timerJob = scope.launch {
            var sec = 0
            while (isActive) {
                delay(1000)
                sec++
                val cur = _state.value.copy(elapsedSec = sec, isRunning = true)
                _state.value = cur

                val mm = sec / 60
                val ss = sec % 60
                val text = String.format("주행 %02d:%02d | %dW | %dbpm | %drpm", mm, ss, cur.power, cur.hr, cur.cadence)
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTI_ID, buildNotification(text))
            }
        }
    }

    private fun stopCoachingLoop() {
        timerJob?.cancel()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(content: String): Notification {
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("🍯🤖 꿀비스 라이브 코치 Pro")
            .setContentText(content)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "꿀비스 실시간 코칭",
            NotificationManager.IMPORTANCE_LOW
        )
        (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(channel)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopCoachingLoop()
        scope.cancel()
        super.onDestroy()
    }
}
