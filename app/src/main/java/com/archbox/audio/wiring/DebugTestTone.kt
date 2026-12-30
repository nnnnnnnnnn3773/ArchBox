package com.archbox.audio.wiring

import android.util.Log
import com.archbox.audio.AudioBridge

/**
 * Settings-gated debug test tone — seam documented, currently a no-op.
 *
 * Gate: the *caller* computes the flag and passes [enabled]
 * (e.g. `BuildConfig.DEBUG && settings.debugAudioTestTone`). This staging
 * file deliberately does not import `BuildConfig`: the app module owns that
 * class, and keeping the gate a plain `Boolean` param avoids coupling.
 * When [enabled] is false — in release, or the setting is off — every entry
 * point returns `false` immediately and touches nothing.
 *
 * Honest status (AudioBridge API as read): there is **no exposed test-tone
 * API**. `AudioBridge` exposes `start/stop/close`, `guestEnv()`, `writePcm`
 * and the capture-permission helper; its native surface is
 * `nativeStart/nativeStop/nativeWritePcmBytes/nativeWritePcmShorts/
 * nativePrepareFifo/nativeStartPulseDaemon`. The sine mentioned in
 * AudioBridge's KDoc lives native-side under `ARCHBOX_AUDIO_TEST` in the
 * AAudio callback — it is not reachable from Kotlin today. Per spec this
 * helper is therefore a no-op returning `false` (it must not fake success,
 * and must not silently become a second playback path).
 *
 * Seam to implement (pick one, in the app/audio-bridge module — not here):
 * 1. Preferred: add `AudioBridge.setTestToneEnabled(Boolean): Boolean`
 *    delegating to a new JNI entry in `native/pulse_aaudio_sink.c` that
 *    mixes the existing `ARCHBOX_AUDIO_TEST` sine into the AAudio callback;
 *    then this object delegates to it and returns its result.
 * 2. Fallback (needs an on-device listening check first): synthesise an
 *    s16le sine in Kotlin and feed [AudioBridge.writePcm]. Viable because
 *    `writePcm` is exposed, but intentionally *not* implemented here.
 */
object DebugTestTone {

    private const val TAG = "DebugTestTone"

    /**
     * Requests the debug test tone. Returns `true` only when the tone was
     * actually started — currently never (no seam, see KDoc): returns
     * `false` when gated off, when [bridge] is null/not started/native
     * missing, and when the seam is requested but not yet exposed.
     */
    fun playTestTone(bridge: AudioBridge?, enabled: Boolean): Boolean {
        if (!enabled) {
            Log.d(TAG, "test tone gated off (enabled=false); no-op")
            return false
        }
        if (bridge == null || !bridge.isStarted || !AudioBridge.nativeLoaded) {
            Log.w(TAG, "test tone requested but bridge unavailable/not started; no-op")
            return false
        }
        // TODO(seam): delegate to AudioBridge test-tone API once exposed
        // (see class KDoc). Until then: honest no-op, never fake `true`.
        Log.w(
            TAG,
            "test tone requested but AudioBridge exposes no test-tone seam " +
                "(native sine is ARCHBOX_AUDIO_TEST-only); no-op returning false",
        )
        return false
    }

    /**
     * Stops a tone previously started via [playTestTone]. Same gate and
     * honesty rules: `false` when gated off, bridge unavailable, or —
     * currently always — when no seam exists to stop.
     */
    fun stopTestTone(bridge: AudioBridge?, enabled: Boolean): Boolean {
        if (!enabled) return false
        if (bridge == null || !bridge.isStarted || !AudioBridge.nativeLoaded) return false
        // TODO(seam): delegate to AudioBridge once playTestTone is real.
        Log.w(TAG, "stopTestTone: no test-tone seam exposed; nothing was started by this helper")
        return false
    }
}
