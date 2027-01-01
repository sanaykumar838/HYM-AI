package com.hym.ai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

class HymForegroundService : Service() {

    companion object {
        private const val CHANNEL_ID = "hym_ai_runner"
        private const val NOTIF_ID = 2026
        private const val ACTION_START = "com.hym.ai.FGS_START"
        private const val ACTION_UPDATE = "com.hym.ai.FGS_UPDATE"
        private const val ACTION_STOP_AGENT = "com.hym.ai.FGS_STOP_AGENT"
        private const val EXTRA_TEXT = "status_text"

        fun startGuard(ctx: Context, status: String) {
            try {
                val i = Intent(ctx, HymForegroundService::class.java).apply {
                    action = ACTION_START
                    putExtra(EXTRA_TEXT, status)
                }
                ContextCompat.startForegroundService(ctx, i)
            } catch (_: Exception) {
            }
        }

        fun updateGuard(ctx: Context, status: String) {
            try {
                val i = Intent(ctx, HymForegroundService::class.java).apply {
                    action = ACTION_UPDATE
                    putExtra(EXTRA_TEXT, status)
                }
                ctx.startService(i)
            } catch (_: Exception) {
            }
        }

        fun stopGuard(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, HymForegroundService::class.java))
            } catch (_: Exception) {
            }
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_AGENT -> {
                AgentEngine.stop(HymAccessibilityService.instance)
                releaseWakeLock()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                val txt = intent.getStringExtra(EXTRA_TEXT) ?: "Running..."
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, buildNotification(txt))
                return START_NOT_STICKY
            }
            else -> {
                val txt = intent?.getStringExtra(EXTRA_TEXT) ?: "HYM AI Engine Active"
                ensureChannel()
                acquireWakeLock()
                val notif = buildNotification(txt)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                        startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                    } else {
                        startForeground(NOTIF_ID, notif)
                    }
                } catch (_: Exception) {
                    try {
                        startForeground(NOTIF_ID, notif)
                    } catch (_: Exception) {
                    }
                }
                return START_NOT_STICKY
            }
        }
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "HYMAI::AgentGuard").apply {
                setReferenceCounted(false)
                acquire(15 * 60 * 1000L)
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "HYM AI Active Task",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps HYM AI alive during multi-step tasks"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(status: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, HymForegroundService::class.java).apply { action = ACTION_STOP_AGENT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("HYM AI v3.0 Running")
            .setContentText(status)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "STOP", stopIntent)
            .build()
    }
}
