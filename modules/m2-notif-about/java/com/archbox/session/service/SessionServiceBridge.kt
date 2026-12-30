package com.archbox.session.service

import android.content.Context
import android.util.Log
import com.archbox.app.R
import com.archbox.session.GuestForegroundService
import com.archbox.session.GuestSessionManager
import com.archbox.session.SessionState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Glue between [GuestSessionManager] state and [GuestServiceController]:
 * the FGS runs exactly while the bridge holds at least one lease, and
 * its notification text mirrors the current guest activity.
 *
 * Leases (refcount — the service starts on 0 -> 1 and stops on 1 -> 0):
 * - Interactive lease (at most 1): held while the manager's single
 *   interactive session is `Running`/`Stopping`, or `Failed` with the
 *   pid still tracked (manager keeps the pid when a process survives
 *   SIGKILL+grace, so the user can retry `stop(pid)`). Released on
 *   `Stopped`/`Idle` and on `Failed` without a tracked pid (a failed
 *   start). The manager tracks only one session, so "last session
 *   exit" here is that session reaching a terminal state; a pid swap
 *   (Running(n) -> Running(m), stale-session restart) keeps the one
 *   lease and just updates the text.
 * - Provisioning leases (counted): `runProvisioningCommands(...)`
 *   deliberately does not touch `state`, so provisioning is invisible
 *   to the collector. Wrap it with [withProvisioning] (or call
 *   [provisioningStarted]/[provisioningFinished]) to pin the process
 *   during rootfs install and show R.string.notif_status_installing.
 *
 * Notification text (content text under the FGS title):
 * - provisioning: notif_status_installing_with_detail(detail), or
 *   notif_status_installing when detail is null (the default)
 * - running:      notif_status_running(program, pid) (basename of argv[0])
 * - stopping:     notif_status_stopping(pid)
 * - failed+pid:   notif_status_failed(pid)
 * Provisioning text wins while any provisioning lease is held.
 *
 * Fresh-start race: right after `startForegroundService` the FGS
 * asynchronously posts its default text from `onStartCommand`. The
 * bridge therefore re-applies the status after `isRunning` flips
 * true (generation-guarded poll, see [scheduleDeferredStatus]).
 *
 * Lifecycle: [attach] collects `manager.state` in the caller's scope —
 * pass a process-lifetime scope (Application-owned `SupervisorJob`),
 * not an activity scope, unless you re-attach after recreation
 * (re-attach re-syncs from the StateFlow's current value). Only one
 * attachment at a time; attaching again detaches the previous one.
 * [detach] cancels collection and resets bridge tracking but does
 * NOT stop the service by default (a cancelled scope does not mean
 * the guest ended); pass `stopService = true` to also stop it.
 * Only the application context is retained.
 *
 * `GuestForegroundService.onStoppedCallback`: if the host has not
 * installed one, [attach] installs a non-blocking callback that
 * launches `manager.stop()` in the attached scope (the FGS `onDestroy`
 * contract). A host-installed callback is never overwritten, and
 * [detach] clears the callback only if this bridge installed it.
 */
object SessionServiceBridge {

    private const val TAG = "GuestBridge"
    // No hardcoded provisioning default: a null detail resolves to
    // R.string.notif_status_installing at render time (see statusTextLocked).

    private val lock = Any()
    private var job: Job? = null
    private var appContext: Context? = null
    private var attachedManager: GuestSessionManager? = null
    private var attachedScope: CoroutineScope? = null
    private var installedCallback: (() -> Unit)? = null

    private var interactiveLeaseHeld = false
    private var trackedPid: Int? = null
    private var provisioningDepth = 0
    private var provisioningDetail: String? = null
    private var statusGeneration = 0

    /** Total leases currently holding the service (interactive + provisioning). */
    val activeLeaseCount: Int
        get() = synchronized(lock) { leaseCountLocked() }

    val isAttached: Boolean
        get() = synchronized(lock) { job?.isActive == true }

    /**
     * Starts collecting [manager]'s state. Returns the collection
     * [Job] (owned by [scope]; cancelling [scope] detaches implicitly,
     * call [detach] to also reset tracking/callback state).
     */
    fun attach(
        context: Context,
        manager: GuestSessionManager,
        scope: CoroutineScope,
        wireOnStoppedCallback: Boolean = true,
    ): Job {
        synchronized(lock) {
            job?.cancel()
            clearTrackingLocked()
            appContext = context.applicationContext
            attachedManager = manager
            attachedScope = scope
            if (wireOnStoppedCallback && GuestForegroundService.onStoppedCallback == null) {
                val callback: () -> Unit = {
                    scope.launch {
                        try {
                            manager.stop()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (t: Throwable) {
                            Log.w(TAG, "onStoppedCallback: manager.stop() failed", t)
                        }
                    }
                }
                installedCallback = callback
                GuestForegroundService.onStoppedCallback = callback
            }
            val collection = scope.launch {
                manager.state.collect { state -> onStateChanged(manager, state) }
            }
            job = collection
            return collection
        }
    }

    /**
     * Cancels collection and resets tracking. Does not stop the FGS
     * unless [stopService] is true (the guest may still be running).
     */
    fun detach(stopService: Boolean = false) {
        synchronized(lock) {
            job?.cancel()
            job = null
            statusGeneration++ // invalidate deferred status applies
            if (installedCallback != null &&
                GuestForegroundService.onStoppedCallback === installedCallback
            ) {
                GuestForegroundService.onStoppedCallback = null
            }
            installedCallback = null
            val ctx = appContext
            clearTrackingLocked()
            attachedManager = null
            attachedScope = null
            appContext = null
            if (stopService && ctx != null) {
                GuestServiceController.stop(ctx)
            }
        }
    }

    /**
     * Acquires a provisioning lease; starts the service on the first lease.
     * [detail] null (default) shows the localized notif_status_installing;
     * a non-null [detail] is shown via notif_status_installing_with_detail
     * (the caller then owns its language). Source-compatible with the old
     * `detail: String = <hardcoded default>` signature: existing call sites
     * that omit detail or pass a string keep compiling/working.
     */
    fun provisioningStarted(context: Context, detail: String? = null) {
        synchronized(lock) {
            provisioningDepth++
            provisioningDetail = detail
            renderLocked(context.applicationContext)
        }
    }

    /** Releases one provisioning lease; stops the service when the last lease goes away. */
    fun provisioningFinished(context: Context) {
        synchronized(lock) {
            if (provisioningDepth > 0) provisioningDepth--
            if (provisioningDepth == 0) provisioningDetail = null
            renderLocked(context.applicationContext)
        }
    }

    /**
     * Runs [block] (typically `manager.runProvisioningCommands(...)`)
     * holding a provisioning lease for its whole duration.
     */
    suspend fun <T> withProvisioning(
        context: Context,
        detail: String? = null,
        block: suspend () -> T,
    ): T {
        provisioningStarted(context, detail)
        try {
            return block()
        } finally {
            provisioningFinished(context)
        }
    }

    private fun onStateChanged(manager: GuestSessionManager, state: SessionState) {
        synchronized(lock) {
            val ctx = appContext ?: return
            when (state) {
                is SessionState.Running -> {
                    interactiveLeaseHeld = true
                    trackedPid = state.pid
                }
                is SessionState.Stopping -> {
                    if (interactiveLeaseHeld) trackedPid = state.pid
                }
                is SessionState.Failed -> {
                    val pid = manager.pid
                    if (pid != null && interactiveLeaseHeld) {
                        trackedPid = pid // still alive; keep pinning the process
                    } else {
                        interactiveLeaseHeld = false
                        trackedPid = null
                    }
                }
                SessionState.Idle, SessionState.Stopped -> {
                    interactiveLeaseHeld = false
                    trackedPid = null
                }
            }
            renderLocked(ctx)
        }
    }

    /**
     * Recomputes service presence + text from the lease set and the
     * manager's current state snapshot. Caller must hold [lock].
     */
    private fun renderLocked(ctx: Context) {
        if (leaseCountLocked() == 0) {
            GuestServiceController.stop(ctx)
            return
        }
        val text = statusTextLocked(ctx) ?: return
        when (val result = GuestServiceController.startIfGuestRunning(ctx, text)) {
            GuestServiceController.StartResult.Started -> scheduleDeferredStatusLocked(ctx, text)
            GuestServiceController.StartResult.AlreadyRunning -> Unit // startIfGuestRunning already applied text
            is GuestServiceController.StartResult.Blocked ->
                Log.w(TAG, "FGS start blocked (background?): guest unpinned, text=$text: ${result.reason}")
            is GuestServiceController.StartResult.Failed ->
                Log.w(TAG, "FGS start failed: guest unpinned, text=$text: ${result.reason}")
        }
    }

    private fun statusTextLocked(ctx: Context): String? {
        if (provisioningDepth > 0) {
            val detail = provisioningDetail
            return if (detail != null) {
                ctx.getString(R.string.notif_status_installing_with_detail, detail)
            } else {
                ctx.getString(R.string.notif_status_installing)
            }
        }
        val pid = trackedPid ?: return null
        return when (val state = attachedManager?.state?.value) {
            is SessionState.Running -> {
                val program = state.argv.firstOrNull()
                    ?.substringAfterLast('/')
                    ?.takeIf { it.isNotBlank() } ?: ctx.getString(R.string.notif_status_guest_fallback)
                ctx.getString(R.string.notif_status_running, program, state.pid)
            }
            is SessionState.Stopping -> ctx.getString(R.string.notif_status_stopping, state.pid)
            is SessionState.Failed -> ctx.getString(R.string.notif_status_failed, pid)
            else -> if (interactiveLeaseHeld) ctx.getString(R.string.notif_status_guest_running, pid) else null
        }
    }

    /**
     * After a fresh start the FGS posts its default text asynchronously;
     * poll briefly for `isRunning`, then re-apply ours. Generation-
     * guarded so a newer transition supersedes this apply.
     */
    private fun scheduleDeferredStatusLocked(ctx: Context, text: String) {
        val scope = attachedScope ?: return // standalone provisioning: status may show FGS default
        val generation = ++statusGeneration
        scope.launch {
            repeat(20) {
                if (!isCurrentGeneration(generation)) return@launch
                if (GuestServiceController.isRunning()) {
                    GuestServiceController.updateStatus(ctx, text)
                    return@launch
                }
                delay(50)
            }
            if (isCurrentGeneration(generation) && GuestServiceController.isRunning()) {
                GuestServiceController.updateStatus(ctx, text)
            }
        }
    }

    private fun isCurrentGeneration(generation: Int): Boolean =
        synchronized(lock) { generation == statusGeneration }

    private fun leaseCountLocked(): Int =
        (if (interactiveLeaseHeld) 1 else 0) + provisioningDepth

    private fun clearTrackingLocked() {
        interactiveLeaseHeld = false
        trackedPid = null
        provisioningDepth = 0
        provisioningDetail = null
        statusGeneration++
    }
}
