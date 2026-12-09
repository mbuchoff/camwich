package com.mbuchoff.camwich

import android.Manifest.permission
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

internal data class SessionState(
    val headline: String = "Tap phones to pair",
    val waitingForTap: Boolean = true,
    val linked: Boolean = false,
    val recording: Boolean = false
)

class CamwichSession : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stopped = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Camwich session", NotificationManager.IMPORTANCE_LOW)
        )
        val power = getSystemService(PowerManager::class.java)
        scope.launch {
            var idleSince: Long? = null
            while (true) {
                val session = state.value
                val idle = !(session.linked || session.recording || (onScreen.value && power.isInteractive))
                val now = SystemClock.elapsedRealtime()
                idleSince = if (idle) idleSince ?: now else null
                if (idleSince != null && now - idleSince >= 600_000) {
                    endSession()
                }
                delay(1_000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            endSession()
            return START_NOT_STICKY
        }
        updateForegroundTypes()
        return START_NOT_STICKY
    }

    private fun updateForegroundTypes() {
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (checkSelfPermission(permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        }
        if (checkSelfPermission(permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        val reopen = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 0, Intent(this, CamwichSession::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.presence_video_online)
            .setContentTitle("Camwich")
            .setContentText("Camera session running")
            .setContentIntent(reopen)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
        startForeground(1, notification, types)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        endSession()
    }

    private fun endSession() {
        if (stopped) return
        stopped = true
        closeScreen.value = onScreen.value
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        state.value = SessionState()
        super.onDestroy()
    }

    internal companion object {
        private const val CHANNEL = "session"
        private const val STOP = "com.mbuchoff.camwich.STOP"
        val state = MutableStateFlow(SessionState())
        val onScreen = MutableStateFlow(false)
        val closeScreen = MutableStateFlow(false)
    }
}
