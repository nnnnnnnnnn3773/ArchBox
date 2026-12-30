package com.archbox.session.service

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import com.archbox.app.R
import com.archbox.session.GuestForegroundService

/**
 * Stateless facade over the real API of
 * `com.archbox.session.GuestForegroundService` (verified against
 * `app/src/main/java/com/archbox/session/GuestForegroundService.kt`):
 *
 * - `GuestForegroundService.start(context)` / `.stop(context)` exist
 *   (companion helpers) and are used here for stop.
 * - `GuestForegroundService.isRunning` (`AtomicBoolean`) is the source
 *   of truth for "service up".
 * - `GuestForegroundService.onStoppedCallback` is a host-installed
 *   `(() -> Unit)?` fired from `onDestroy`. This controller never
 *   touches it; see SessionServiceBridge for the optional wiring.
 * - There is **no notification-text setter** in the FGS: its
 *   notification text is hardcoded in the private `buildNotification()`
 *   ("Archbox session running" / "Arch guest is running...") and is
 *   rebuilt on every `onStartCommand`. [updateStatus] therefore
 *   re-posts a notification under the same
 *   [GuestForegroundService.NOTIFICATION_ID] through
 *   [NotificationManager.notify], mirroring the FGS builder (same
 *   channel, icon, content intent, ongoing/category flags). Caveat:
 *   the next service start re-posts the FGS default text, so callers
 *   must re-apply status after a fresh start — SessionServiceBridge
 *   does this with a deferred re-apply once `isRunning` flips true.
 *   The clean long-term fix (out of scope here, app/ untouched) is an
 *   `EXTRA_STATUS_TEXT` consumed by the FGS itself.
 *
 * FGS type vs manifest (targetSdk 34): the integrated manifest
 * declares `foregroundServiceType="dataSync"`, but the FGS defaults to
 * `specialUse` on API 34+ (`resolveForegroundServiceType`). Calling
 * `GuestForegroundService.start()` directly on API 34+ would pass a
 * type that is not declared in the manifest and the platform rejects
 * it (`InvalidForegroundServiceTypeException` / `SecurityException`).
 * The companion helper accepts no type argument, so [startIfGuestRunning]
 * builds the same intent the helper builds (action `ACTION_START`,
 * `startForegroundService` on API 26+) and additionally sets
 * [GuestForegroundService.EXTRA_FGS_TYPE] =
 * [ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC] (API 29+), which
 * the FGS honours in `resolveForegroundServiceType`. On API 29..33 the
 * FGS default is already dataSync; the explicit extra keeps behaviour
 * identical on every level and matches the manifest on API 34+.
 *
 * Android 12+ background-start restriction (API 31+, targetSdk >= 31):
 * an app in the background may not start a foreground service —
 * `startForegroundService` throws
 * `ForegroundServiceStartNotAllowedException` (an
 * `IllegalStateException`, caught below as such so this file stays
 * loadable on older APIs). For this app that means: call
 * [startIfGuestRunning] only while a foreground activity is visible
 * (e.g. from the UI path that starts the shell/provisioning) or while
 * the session is being started in the foreground. Starting it later
 * from a background receiver/worker will normally return
 * [StartResult.Blocked]; the guest may still run, but the host process
 * stays at cached importance and is exposed to the phantom process
 * killer — exactly what the FGS exists to prevent.
 *
 * All entry points are idempotent, safe to call from any thread, and
 * never throw for missing permission / undeclared service: failures
 * are returned as values and logged.
 */
object GuestServiceController {

    private const val TAG = "GuestSvcCtrl"

    /** Last status text successfully posted via [updateStatus], or null after stop. */
    @Volatile
    var lastStatusText: String? = null
        private set

    sealed interface StartResult {
        /** `startForegroundService` accepted; the FGS posts its notification asynchronously. */
        object Started : StartResult

        /** FGS already running; [startIfGuestRunning] re-applied the reason as status text. */
        object AlreadyRunning : StartResult

        /** Platform refused a background FGS start (Android 12+ restriction). */
        data class Blocked(val reason: String) : StartResult

        /** Permission / type / component problem; see [reason] and logcat tag. */
        data class Failed(val reason: String) : StartResult
    }

    /** True while the FGS instance exists (mirrors `GuestForegroundService.isRunning`). */
    fun isRunning(): Boolean = GuestForegroundService.isRunning.get()

    /**
     * Starts the FGS if it is not already running. [reason] doubles as
     * the notification status text when the service is already up, and
     * as a log label otherwise. Idempotent: a second call while the
     * service runs does not re-start it (which matters, because every
     * `onStartCommand` re-posts the FGS default notification text and
     * would clobber a status set via [updateStatus]).
     *
     * Must be called from a foreground context (see class KDoc).
     * Never throws.
     */
    fun startIfGuestRunning(context: Context, reason: String): StartResult {
        val appContext = context.applicationContext
        if (isRunning()) {
            if (reason.isNotBlank()) updateStatus(appContext, reason)
            return StartResult.AlreadyRunning
        }
        val intent = Intent(appContext, GuestForegroundService::class.java)
            .setAction(GuestForegroundService.ACTION_START)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            intent.putExtra(
                GuestForegroundService.EXTRA_FGS_TYPE,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
            )
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                appContext.startForegroundService(intent)
            } else {
                appContext.startService(intent)
            }
            StartResult.Started
        } catch (e: SecurityException) {
            // Missing FOREGROUND_SERVICE / FOREGROUND_SERVICE_DATA_SYNC,
            // type-not-in-manifest, or component not declared.
            Log.w(TAG, "FGS start denied (permission/type/component), reason=$reason", e)
            StartResult.Failed("SecurityException: ${e.message ?: e.javaClass.simpleName}")
        } catch (e: IllegalStateException) {
            // Includes ForegroundServiceStartNotAllowedException (API 31+):
            // background FGS start restriction.
            Log.w(TAG, "FGS start blocked, reason=$reason", e)
            StartResult.Blocked(e.message ?: e.javaClass.simpleName)
        } catch (e: RuntimeException) {
            Log.w(TAG, "FGS start failed, reason=$reason", e)
            StartResult.Failed("${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /**
     * Stops the FGS via its existing `GuestForegroundService.stop()`
     * helper (runs `onDestroy`, hence the host `onStoppedCallback`).
     * Idempotent: stopping an already-stopped service is a no-op.
     * @return true if the service was running and stop was delivered.
     * Never throws.
     */
    fun stop(context: Context): Boolean {
        val appContext = context.applicationContext
        val wasRunning = isRunning()
        return try {
            GuestForegroundService.stop(appContext)
            lastStatusText = null
            wasRunning
        } catch (e: SecurityException) {
            Log.w(TAG, "FGS stop denied", e)
            false
        } catch (e: RuntimeException) {
            Log.w(TAG, "FGS stop failed", e)
            false
        }
    }

    /**
     * Replaces the FGS notification text under the same notification
     * id (see class KDoc: the FGS exposes no setter). No-op returning
     * false when the service is not running, so no orphan "running"
     * notification is left behind; callers should start first (and,
     * right after a fresh start, expect the bridge's deferred
     * re-apply, because `startForeground` posts the default text
     * asynchronously after this call would run).
     */
    fun updateStatus(context: Context, text: String): Boolean {
        if (text.isBlank()) return false
        val appContext = context.applicationContext
        if (!isRunning()) return false
        return try {
            val manager =
                appContext.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(GuestForegroundService.NOTIFICATION_ID, buildNotification(appContext, text))
            lastStatusText = text
            true
        } catch (e: SecurityException) {
            // e.g. notifications unavailable for the app; the service
            // itself keeps running regardless.
            Log.w(TAG, "Status notification denied: $text", e)
            false
        } catch (e: RuntimeException) {
            Log.w(TAG, "Status notification failed: $text", e)
            false
        }
    }

    /** Mirrors `GuestForegroundService.buildNotification()` except for the content text. */
    @Suppress("DEPRECATION")
    private fun buildNotification(context: Context, text: String): Notification {
        val contentIntent = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let { launch ->
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            PendingIntent.getActivity(
                context, 0, launch,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val icon = if (context.applicationInfo.icon != 0) {
            context.applicationInfo.icon
        } else {
            android.R.drawable.stat_sys_download
        }
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(context, GuestForegroundService.CHANNEL_ID)
        } else {
            Notification.Builder(context)
        }
        return builder
            .setSmallIcon(icon)
            .setContentTitle(context.getString(R.string.engine_fgs_title))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }
}
