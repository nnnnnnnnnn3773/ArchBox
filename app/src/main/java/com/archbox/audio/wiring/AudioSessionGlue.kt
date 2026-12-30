package com.archbox.audio.wiring

import android.content.Context
import android.util.Log
import com.archbox.audio.AudioBridge
import java.io.File

/**
 * M1 audio wiring — session-facing glue around the host-side [AudioBridge]
 * (app module, `com.archbox.audio.AudioBridge`, `libarchaudio.so` / AAudio).
 *
 * Primary path (see `modules/audio-bridge/DESIGN.md`): a real PulseAudio
 * daemon runs as a *host* process, its `module-pipe-sink` writes s16le PCM
 * to a FIFO drained into the AAudio sink, and guest programs are clients
 * only, addressed via `PULSE_SERVER=unix:<socket>` from [AudioBridge.guestEnv].
 *
 * This file only bridges lifecycle + env into the guest session:
 * construct/start the bridge, hand its env map to `GuestEnv(extra = ...)`
 * (applied last in `GuestEnv.build()`, so it wins), and stop idempotently
 * at session end. It never execs the guest and never requests permissions.
 */
private const val TAG = "AudioSessionGlue"

/**
 * Successful [startAudioSessionForGuest] result: the live bridge plus the
 * env map to merge into the guest environment. Merge as
 * `GuestEnv(..., pulseServer = env["PULSE_SERVER"], extra = env)` —
 * `extra` is applied last by `GuestEnv.build()` and therefore wins.
 *
 * [AudioBridge.StartResult.pulseDaemonStarted] is surfaced on [startResult]
 * rather than hidden: until TODO(M7-3) the host PA daemon launch is a stub,
 * so the sink can be up while `PULSE_SERVER` does not yet accept connections.
 */
data class StartedAudio(
    val bridge: AudioBridge,
    val env: Map<String, String>,
    val startResult: AudioBridge.StartResult,
) {
    val pulseDaemonStarted: Boolean get() = startResult.pulseDaemonStarted
}

/**
 * Starts audio for one guest session and returns the live bridge, or `null`
 * when audio is unavailable (see failure modes below). The env map is
 * `bridge.guestEnv()`, i.e. `PULSE_SERVER=unix:<abs socket path>` — merge
 * it into `GuestEnv(extra = ...)`; use [startAudioSessionForGuest] when you
 * want bridge + env map (and the honest [AudioBridge.StartResult]) together.
 *
 * Failure mode (never crashes the session): if `libarchaudio.so` is
 * missing/not packaged ([AudioBridge.nativeLoaded] is false — AudioBridge
 * already loads non-crashing), or the AAudio sink fails to start, this logs
 * and returns `null`. The caller continues the guest session silent, with
 * no `PULSE_SERVER` override. If only the PA daemon is not launched yet
 * (`pulseDaemonStarted == false`, TODO(M7-3)), the bridge is still returned:
 * the AAudio sink is up, guest PA clients just cannot connect until M7-3.
 *
 * Side effects: `mkdirs` on `<filesDir>/pulse` (the socket parent,
 * `filesDir/pulse/native` — `AudioBridge.start()` re-ensures it), then
 * [AudioBridge.start]. Requests no permission: playback needs none
 * (`RECORD_AUDIO` is capture phase 2 only, see README-INTEGRATION.md).
 */
fun startAudioForGuest(context: Context, filesDir: File): AudioBridge? =
    startAudioSessionForGuest(context, filesDir)?.bridge

/**
 * Bridge + env-map variant of [startAudioForGuest]; see its KDoc.
 * Call *before* building [com.archbox.session.GuestEnv] / the session's
 * env provider, and proot-bind `<filesDir>/pulse` before guest exec
 * (README-INTEGRATION.md) — the guest sees the host absolute socket path.
 */
fun startAudioSessionForGuest(context: Context, filesDir: File): StartedAudio? {
    // A relative filesDir is resolved against the app files dir; the normal
    // case (context.filesDir from the caller) is already absolute, unchanged.
    val effectiveFilesDir: File =
        if (filesDir.isAbsolute) filesDir
        else File(context.applicationContext.filesDir, filesDir.path)

    // Socket path is filesDir/pulse/native (AudioBridge.socketPath); its
    // parent must exist before the PA daemon (M7-3) can bind the socket.
    val pulseDir = File(effectiveFilesDir, "pulse")
    if (!pulseDir.exists() && !pulseDir.mkdirs()) {
        Log.w(TAG, "mkdirs($pulseDir) failed; bridge start may fail")
    }

    if (!AudioBridge.nativeLoaded) {
        Log.w(
            TAG,
            "libarchaudio.so not loaded (not packaged?); audio disabled, guest continues silent",
        )
        return null
    }

    val bridge = try {
        AudioBridge(effectiveFilesDir)
    } catch (t: Throwable) {
        Log.e(TAG, "AudioBridge construction failed: ${t.message}", t)
        return null
    }

    val result = try {
        bridge.start()
    } catch (t: Throwable) {
        Log.e(TAG, "AudioBridge.start() threw: ${t.message}", t)
        runCatching { bridge.stop() }
        return null
    }

    if (!result.sinkStarted) {
        Log.w(TAG, "AAudio sink not started (${result.detail}); audio disabled")
        runCatching { bridge.stop() }
        return null
    }
    if (!result.pulseDaemonStarted) {
        Log.w(
            TAG,
            "AAudio sink up but PA daemon NOT launched (${result.detail}); " +
                "PULSE_SERVER will refuse connections until TODO(M7-3)",
        )
    }

    // Prefer bridge.guestEnv() (honours guestRuntimeDir if ever set); fall
    // back to the exact convention PULSE_SERVER=unix:<abs socket path>.
    val fromBridge = bridge.guestEnv()
    val env = if (fromBridge.containsKey("PULSE_SERVER")) {
        fromBridge
    } else {
        fromBridge + ("PULSE_SERVER" to "unix:${bridge.socketPath.absolutePath}")
    }
    return StartedAudio(bridge = bridge, env = env, startResult = result)
}

/**
 * Stops [bridge]. Idempotent and null-safe: safe on session end, safe to
 * call twice or with the `null` returned by a failed [startAudioForGuest].
 * ([AudioBridge.stop] is itself idempotent; this wrapper only adds the
 * null/throwable guard so session teardown cannot crash on audio.)
 */
fun stopAudio(bridge: AudioBridge?) {
    if (bridge == null) return
    try {
        bridge.stop()
    } catch (t: Throwable) {
        Log.w(TAG, "stopAudio: bridge.stop() threw: ${t.message}")
    }
}

/** [stopAudio] for a [StartedAudio] session; null-safe and idempotent. */
fun stopAudio(session: StartedAudio?) {
    stopAudio(session?.bridge)
}
