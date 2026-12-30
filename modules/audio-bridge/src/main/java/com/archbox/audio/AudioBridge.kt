package com.archbox.audio

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import java.io.File

/**
 * M7 audio bridge (host side) — guest Linux sound -> Android via AAudio.
 *
 * Owns the native sink (`libarchaudio.so`): AAudio output stream + ring
 * buffer. A real PulseAudio daemon (host process, see DESIGN.md) will feed
 * that ring via a FIFO; guest programs only ever see
 * `PULSE_SERVER=unix:<socket>` from [guestEnv].
 *
 * Honest status: playback sink works (silence, or sine under
 * `ARCHBOX_AUDIO_TEST`); the PA daemon launch and FIFO reader are TODO(M7-2/3)
 * seams in `native/pulse_aaudio_sink.c`. [start] therefore reports
 * `pulseDaemonStarted=false` until M7-3 lands — it does not fake success.
 */
class AudioBridge(
    /** App files dir on the host (e.g. `context.filesDir`). */
    private val filesDir: File,
    /**
     * Guest-visible directory that GuestEnv bind-mounts into the guest rootfs
     * view. If null, the host absolute [socketPath] is used as-is, which only
     * works when GuestEnv makes host paths visible inside the guest at the
     * same path (proot `--bind` of the parent dir). See README-INTEGRATION.md.
     */
    private val guestRuntimeDir: String? = null,
) : AutoCloseable {

    /** Host path of the PulseAudio unix socket ("pulse/native" under [filesDir]). */
    val socketPath: File = File(filesDir, "pulse/native")

    /** Host path of the pipe-sink FIFO the PA daemon will write PCM to. */
    val fifoPath: File = File(filesDir, "pulse-out.fifo")

    val pulseLogPath: File = File(filesDir, "pulse.log")

    /** Socket path as the *guest* sees it (for `PULSE_SERVER`). */
    val guestSocketPath: String =
        if (guestRuntimeDir != null) "$guestRuntimeDir/pulse/native"
        else socketPath.absolutePath

    @Volatile
    var isStarted: Boolean = false
        private set

    data class StartResult(
        /** AAudio sink is running (or already was). */
        val sinkStarted: Boolean,
        /** `libarchaudio.so` loaded at all; false only on skeleton builds without the .so packaged. */
        val nativeLoaded: Boolean,
        /** Real pulseaudio daemon launched. False until TODO(M7-3) lands. */
        val pulseDaemonStarted: Boolean,
        val detail: String = "",
    )

    /**
     * Environment for GuestEnv to merge into the guest process env.
     * Guest programs need a libpulse client (rootfs packaging, not our code).
     */
    fun guestEnv(): Map<String, String> = mapOf(
        "PULSE_SERVER" to "unix:$guestSocketPath",
    )

    /**
     * Starts the AAudio sink, creates the FIFO, and *attempts* the PA daemon
     * launch. Idempotent — safe to call again for an already-running bridge.
     *
     * Does NOT request `RECORD_AUDIO`: playback needs no permission. Call
     * [requestRecordAudio] only when capture (phase 2) is actually used.
     */
    fun start(
        sampleRate: Int = DEFAULT_SAMPLE_RATE,
        channels: Int = DEFAULT_CHANNELS,
    ): StartResult {
        if (!nativeLoaded) {
            return StartResult(
                sinkStarted = false,
                nativeLoaded = false,
                pulseDaemonStarted = false,
                detail = "libarchaudio.so not loaded (not packaged yet?)",
            )
        }
        socketPath.parentFile?.mkdirs()

        val fifoRc = nativePrepareFifo(fifoPath.absolutePath)
        if (fifoRc != 0) {
            Log.w(TAG, "nativePrepareFifo(${fifoPath}) -> $fifoRc (continuing)")
        }

        val sinkRc = nativeStart(sampleRate, channels)
        if (sinkRc != 0) {
            return StartResult(
                sinkStarted = false,
                nativeLoaded = true,
                pulseDaemonStarted = false,
                detail = "AAudio start failed rc=$sinkRc",
            )
        }
        isStarted = true

        // TODO(M7-3): returns -ENOSYS until the Android pulseaudio binary is
        // packaged and exec'd here (see DESIGN.md). Surfaced, not hidden.
        val daemonRc = nativeStartPulseDaemon(
            daemonPath = File(filesDir, PULSE_DAEMON_BASENAME).absolutePath,
            socketPath = socketPath.absolutePath,
            fifoPath = fifoPath.absolutePath,
            logPath = pulseLogPath.absolutePath,
        )
        val daemonStarted = daemonRc == 0
        return StartResult(
            sinkStarted = true,
            nativeLoaded = true,
            pulseDaemonStarted = daemonStarted,
            detail = if (daemonStarted) "pulseaudio daemon launched"
                     else "pulseaudio daemon NOT launched rc=$daemonRc (TODO(M7-3))",
        )
    }

    /** Stops the sink. Idempotent; also called by [close]. */
    fun stop() {
        if (nativeLoaded && isStarted) {
            nativeStop()
        }
        isStarted = false
    }

    /** Session lifecycle hook: call on session end (same as [stop]). */
    override fun close() = stop()

    /**
     * Feeds interleaved s16le PCM into the ring. This is the seam the future
     * FIFO reader thread (TODO(M7-2)) will use from native code; exposed here
     * for tests and early wiring. Returns frames written; 0 when not started.
     */
    fun writePcm(data: ByteArray): Int =
        if (nativeLoaded && isStarted) nativeWritePcmBytes(data) else 0

    /** Same as [writePcm], for already-decoded shorts. */
    fun writePcm(data: ShortArray): Int =
        if (nativeLoaded && isStarted) nativeWritePcmShorts(data) else 0

    companion object {
        private const val TAG = "AudioBridge"

        const val DEFAULT_SAMPLE_RATE = 48000
        const val DEFAULT_CHANNELS = 2

        /** Basename the bundled daemon will have under filesDir (TODO(M7-3)). */
        const val PULSE_DAEMON_BASENAME = "pulseaudio"

        /**
         * Caller-defined code; handle in `onRequestPermissionsResult`.
         * Only needed for capture (phase 2) — playback never requests it.
         */
        const val REQUEST_RECORD_AUDIO = 0xA0D10

        /** True once `libarchaudio.so` loaded; false on skeleton builds without it. */
        val nativeLoaded: Boolean by lazy {
            try {
                System.loadLibrary("archaudio")
                true
            } catch (t: Throwable) {
                Log.w(TAG, "libarchaudio.so not loaded: ${t.message}")
                false
            }
        }

        // ---- native (all defined in native/pulse_aaudio_sink.c) ----
        @JvmStatic
        private external fun nativeStart(sampleRate: Int, channels: Int): Int

        @JvmStatic
        private external fun nativeStop(): Int

        @JvmStatic
        private external fun nativeIsStarted(): Boolean

        @JvmStatic
        private external fun nativeWritePcmBytes(data: ByteArray): Int

        @JvmStatic
        private external fun nativeWritePcmShorts(data: ShortArray): Int

        @JvmStatic
        private external fun nativePrepareFifo(path: String): Int

        @JvmStatic
        private external fun nativeStartPulseDaemon(
            daemonPath: String,
            socketPath: String,
            fifoPath: String,
            logPath: String,
        ): Int

        // ---- RECORD_AUDIO permission helper (capture, phase 2) ----

        fun hasRecordAudioPermission(context: Context): Boolean =
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED

        /**
         * Requests `RECORD_AUDIO` (API 23+; app minSdk is 26 via AAudio anyway).
         * Only relevant once capture lands — never call this for playback.
         * Declare in the manifest first:
         * `<uses-permission android:name="android.permission.RECORD_AUDIO"/>`
         */
        fun requestRecordAudio(activity: Activity, requestCode: Int = REQUEST_RECORD_AUDIO) {
            activity.requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO),
                requestCode,
            )
        }
    }
}
