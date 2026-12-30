package com.archbox.session

import android.annotation.SuppressLint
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
import com.archbox.app.R
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Foreground service that keeps the hosting app process (and with it the
 * guest session owned by the app layer) in a non-cached importance tier,
 * so Android does not freeze/kill it as a cached app — the phantom
 * process killer's main target.
 *
 * The service intentionally does NOT own the [GuestSessionManager]: the
 * manager stays in the app/presentation layer and this service only
 * pins the process. Wire shutdown by setting [onStoppedCallback] from
 * the app layer (e.g. Application.onCreate) to launch
 * `manager.stop()` on a coroutine scope; the callback must be
 * non-blocking because onDestroy is not a coroutine context.
 *
 * FGS type — SWITCHING for targetSdk 35:
 * Default is `specialUse` (API 34+), falling back to `dataSync` on
 * API 29..33. To switch this build to `dataSync`:
 * 1. change the fallback in [resolveForegroundServiceType] to return
 *    FOREGROUND_SERVICE_TYPE_DATA_SYNC unconditionally (or pass
 *    [EXTRA_FGS_TYPE] = FOREGROUND_SERVICE_TYPE_DATA_SYNC in the start
 *    intent), and
 * 2. in the manifest swap `FOREGROUND_SERVICE_SPECIAL_USE` /
 *    `foregroundServiceType="specialUse"` for the DATA_SYNC variants
 *    and drop the PROPERTY_SPECIAL_USE_FGS_SUBTYPE property.
 * Trade-off: `specialUse` needs a Play Console declaration justifying
 * the subtype but has no runtime cap; `dataSync` is capped on
 * Android 15 (aggregate daily time limit for dataSync FGS), which can
 * let the process be killed after the cap. See README-INTEGRATION.md.
 */
class GuestForegroundService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        isRunning.set(true)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForegroundCompat()
            stopSelf(startId)
            isRunning.set(false)
            return START_NOT_STICKY
        }
        // Must be called promptly after startForegroundService(), else
        // ForegroundServiceDidNotStartInTimeException.
        startForegroundCompat(resolveForegroundServiceType(intent))
        isRunning.set(true)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // Deliberately do not stopSelf(): the guest session keeps running
        // after the task is swiped away, until stop() is called explicitly.
    }

    override fun onDestroy() {
        isRunning.set(false)
        try {
            onStoppedCallback?.invoke()
        } catch (_: Throwable) {
            // Never let a host callback crash service teardown.
        }
        super.onDestroy()
    }

    @SuppressLint("InlinedApi")
    private fun resolveForegroundServiceType(intent: Intent?): Int {
        val requested = intent?.getIntExtra(EXTRA_FGS_TYPE, 0) ?: 0
        if (requested != 0) return requested
        // SWITCHING point: see class KDoc to pin this to DATA_SYNC for targetSdk 35.
        return when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            else -> 0
        }
    }

    @SuppressLint("InlinedApi")
    private fun startForegroundCompat(fgsType: Int) {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && fgsType != 0) {
            startForeground(NOTIFICATION_ID, notification, fgsType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            stopForeground(true)
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notif_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notif_channel_description)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    @Suppress("DEPRECATION")
    // Title/text are resolved via getString(R.string.notif_*) at build time:
    // the framework Notification.Builder here takes CharSequence (no res ids).
    private fun buildNotification(): Notification {
        val contentIntent = packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            PendingIntent.getActivity(
                this, 0, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val icon = if (applicationInfo.icon != 0) {
            applicationInfo.icon
        } else {
            android.R.drawable.stat_sys_download
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(icon)
            .setContentTitle(getString(R.string.notif_title_running))
            .setContentText(getString(R.string.notif_text_running))
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "archbox_guest_session"
        const val NOTIFICATION_ID = 4711

        const val ACTION_START = "com.archbox.session.action.START_GUEST"
        const val ACTION_STOP = "com.archbox.session.action.STOP_GUEST"

        /** Optional start-intent extra overriding the default FGS type; see class KDoc SWITCHING note. */
        const val EXTRA_FGS_TYPE = "com.archbox.session.extra.FGS_TYPE"

        /** True while the service instance is created/started. */
        val isRunning = AtomicBoolean(false)

        /**
         * Host hook invoked (non-blocking contract) from onDestroy.
         * Set once from the application layer; typically launches
         * `guestSessionManager.stop()` on an app coroutine scope.
         */
        @Volatile
        var onStoppedCallback: (() -> Unit)? = null

        /**
         * Starts the service in the foreground. On API 26+ uses
         * startForegroundService(), so the caller must be allowed to
         * start an FGS from the current app state (foreground UI or an
         * exemption — see README lifecycle section).
         */
        fun start(context: Context) {
            val intent = Intent(context, GuestForegroundService::class.java)
                .setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        /** Stops the service, which runs onDestroy (and thus [onStoppedCallback]). */
        fun stop(context: Context) {
            context.stopService(Intent(context, GuestForegroundService::class.java))
        }
    }
}
