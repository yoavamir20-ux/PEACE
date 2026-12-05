package com.yoav.zenlock.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import com.yoav.zenlock.data.LockManager
import com.yoav.zenlock.ui.LockScreenActivity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class LockForegroundService : Service() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var notificationManager: NotificationManager
    private val unlockTimeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
    private var lastCheckpointElapsedMs = 0L
    private var screenReceiverRegistered = false

    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_ON) {
                handler.removeCallbacks(tickRunnable)
                handler.post(tickRunnable)
            }
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            val remaining = LockManager.updateAndGetRemainingMs(this@LockForegroundService)
            if (remaining <= 0L) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return
            }

            val nowElapsed = SystemClock.elapsedRealtime()
            if (nowElapsed - lastCheckpointElapsedMs >= 30_000L) {
                LockManager.checkpoint(this@LockForegroundService, sync = false)
                LockManager.enforceDndIfOverridden(this@LockForegroundService)
                lastCheckpointElapsedMs = nowElapsed
            }

            notificationManager.notify(NOTIFICATION_ID, buildNotification(remaining))
            handler.postDelayed(this, computeNextDelayMs(remaining))
        }
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        createChannel()
        try {
            val filter = IntentFilter(Intent.ACTION_SCREEN_ON)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenOnReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenOnReceiver, filter)
            }
            screenReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val remaining = LockManager.updateAndGetRemainingMs(this)
        val notification = buildNotification(remaining)

        // Always call startForeground() first when started via startForegroundService()
        // to avoid ForegroundServiceDidNotStartInTimeException even if lock already expired.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        if (remaining <= 0L) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning = true
        lastCheckpointElapsedMs = SystemClock.elapsedRealtime()
        handler.removeCallbacks(tickRunnable)
        handler.postDelayed(tickRunnable, computeNextDelayMs(remaining))
        return START_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        handler.removeCallbacks(tickRunnable)
        if (screenReceiverRegistered) {
            try {
                unregisterReceiver(screenOnReceiver)
            } catch (_: Exception) {
            }
            screenReceiverRegistered = false
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun computeNextDelayMs(remainingMs: Long): Long {
        if (remainingMs <= 60_000L) {
            val remMod = remainingMs % 1000L
            return (if (remMod == 0L) 1000L else remMod) + 20L
        }
        return minOf(15_000L, (remainingMs - 60_000L).coerceAtLeast(1000L) + 20L)
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "סטטוס נעילה",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
        }
        notificationManager.createNotificationChannel(channel)
    }

    private fun buildNotification(remainingMs: Long): Notification {
        val openIntent = Intent(this, LockScreenActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val contentText = if (remainingMs <= 0L) {
            "הנעילה הסתיימה"
        } else if (remainingMs <= 60_000L) {
            "נותרו ${LockManager.formatDuration(remainingMs)}"
        } else {
            val unlockAt = unlockTimeFormat.format(Date(System.currentTimeMillis() + remainingMs))
            "נותרו ${LockManager.formatDurationShort(remainingMs)} (שחרור ב-$unlockAt)"
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("Peace פעיל")
            .setContentText(contentText)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "zenlock_timer_channel"
        private const val NOTIFICATION_ID = 1001

        @Volatile
        private var isRunning = false

        fun start(context: Context) {
            val intent = Intent(context.applicationContext, LockForegroundService::class.java)
            context.applicationContext.startForegroundService(intent)
        }

        fun ensureStarted(context: Context) {
            if (!isRunning && LockManager.isLocked(context)) {
                try {
                    start(context)
                } catch (_: Exception) {
                }
            }
        }

        fun stop(context: Context) {
            isRunning = false
            try {
                val intent = Intent(context.applicationContext, LockForegroundService::class.java)
                context.applicationContext.stopService(intent)
            } catch (_: Exception) {
            }
        }
    }
}
