package dev.screenstreamer.service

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
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.screenstreamer.R
import dev.screenstreamer.app.MainActivity

/**
 * Foreground service that owns an active recording session.
 *
 * Ordering requirement (Android 14+): the service must be started with type
 * [ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION] *before* the MediaProjection token
 * returned by the consent dialog is used, otherwise the system drops the projection.
 */
class RecordingForegroundService : Service() {

    companion object {
        const val ACTION_START = "dev.screenstreamer.action.START"
        const val ACTION_STOP = "dev.screenstreamer.action.STOP"
        const val ACTION_SESSION_STARTED = "dev.screenstreamer.action.SESSION_STARTED"
        const val ACTION_SESSION_STOPPED = "dev.screenstreamer.action.SESSION_STOPPED"

        /** Session id handed to the service so it can tell "user stop" from "session failed". */
        const val EXTRA_SESSION_ID = "sessionId"

        const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "screenstreamer_recording"
        private const val TAG = "ScreenStreamerFgs"

        /**
         * Safety cap: a forgotten wake lock must not drain the battery forever.
         * This is a Phase 1 limit; Phase 4 replaces it with a user-visible session timer.
         */
        private const val MAX_SESSION_HOURS = 4

        /**
         * True while this process has a live recording session. The service uses it to tell a
         * redelivered START (process was killed) from a real one, because startForeground() must
         * be called within 5 s of every start.
         */
        @Volatile
        var sessionActive: Boolean = false
            private set

        fun start(context: Context, sessionId: Long) {
            val intent = Intent(context, RecordingForegroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_SESSION_ID, sessionId)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context, sessionId: Long) {
            context.startService(
                Intent(context, RecordingForegroundService::class.java).apply {
                    action = ACTION_STOP
                    putExtra(EXTRA_SESSION_ID, sessionId)
                }
            )
        }

        fun broadcastSessionStarted(context: Context, sessionId: Long) {
            sessionActive = true
            context.sendBroadcast(
                Intent(ACTION_SESSION_STARTED)
                    .setPackage(context.packageName)
                    .putExtra(EXTRA_SESSION_ID, sessionId)
            )
        }

        fun broadcastSessionStopped(context: Context) {
            sessionActive = false
            context.sendBroadcast(Intent(ACTION_SESSION_STOPPED).setPackage(context.packageName))
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Always enter the foreground state first, whatever the intent says: the system allows
        // 5 s from startForegroundService() or it throws
        // ForegroundServiceDidNotStartInTimeException.
        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } catch (t: Throwable) {
            Log.e(TAG, "startForeground failed", t)
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_START -> if (!sessionActive) {
                // Redelivered intent after the process was killed: there is no encoder any more,
                // so nothing is being recorded and the notification must not claim otherwise.
                Log.w(TAG, "START without a live session; stopping")
                broadcastSessionStopped(this)
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            } else {
                acquireWakeLock()
            }
            ACTION_STOP -> {
                broadcastSessionStopped(this)
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ScreenStreamer:session").apply {
            setReferenceCounted(false)
            acquire(MAX_SESSION_HOURS * 3_600_000L)
        }
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    override fun onDestroy() {
        releaseWakeLock()
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            // Low importance: the notification is status only and must not interrupt a tutorial.
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.channel_description)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, RecordingForegroundService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setSmallIcon(R.drawable.ic_notification)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setContentIntent(openApp)
            .addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.notification_stop),
                stopIntent
            )
            .build()
    }
}
