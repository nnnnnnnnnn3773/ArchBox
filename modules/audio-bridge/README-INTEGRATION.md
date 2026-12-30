# AudioBridge integration (M7 skeleton)

Guest Arch programs talk PulseAudio/PipeWire-pulse client API over a unix
socket (`PULSE_SERVER=unix:<path>`); the host app terminates it with a real
PulseAudio daemon and plays via AAudio. Architecture + rejected alternatives:
[DESIGN.md](DESIGN.md). Honest status: AAudio sink + ring + env wiring are
done; PA daemon launch, FIFO reader and GuestEnv bind are marked TODO seams.

## 1. Build `libarchaudio.so` into the app

The module lives at `modules/audio-bridge/`. Point the app's CMake at the
in-tree `native/CMakeLists.txt` (adjust the relative path to your layout):

```kotlin
// app/build.gradle.kts
android {
    ndkVersion = "27.2.12479018"
    defaultConfig { ndk { abiFilters += "arm64-v8a" } }
    externalNativeBuild {
        cmake {
            path = file("../modules/audio-bridge/native/CMakeLists.txt")
            version = "3.22.1"
            arguments += "-DARCHBOX_AUDIO_TEST=OFF" // ON = device sine smoke test
        }
    }
}
dependencies { implementation(project(":modules:audio-bridge")) }
```

`AudioBridge.kt` tolerates a missing `.so` (`nativeLoaded == false`,
`start()` returns that instead of crashing), so the app can wire everything
before the native build is switched on.

## 2. Manifest

```xml
<!-- Capture is phase 2; declare now so the permission helper has something
     to request later. Playback (AAudio) needs NO permission. -->
<uses-permission android:name="android.permission.RECORD_AUDIO" />
```

Request it only when a guest program actually opens a microphone:
`AudioBridge.requestRecordAudio(activity)` / `hasRecordAudioPermission(ctx)`
(helpers in the companion). Never request it on playback start — that would
show a mic prompt for speaker-only apps.

## 3. Session wiring (pseudo-code for app + GuestEnv owners)

```kotlin
// session start
val bridge = AudioBridge(filesDir = appContext.filesDir)
val result = bridge.start()          // check result.pulseDaemonStarted (false until M7-3)
guestEnv.extraEnv += bridge.guestEnv()   // PULSE_SERVER=unix:<guestSocketPath>

// session end
bridge.close()                       // stops AAudio sink; idempotent
```

GuestEnv must additionally make the socket reachable **inside** the guest:
either bind-mount `filesDir/pulse/` into the guest runtime dir and pass that
guest path as `AudioBridge(guestRuntimeDir = "/run/archbox")`, or proot
`--bind` the host parent dir at the same absolute path. A unix socket path is
interpreted in the guest's rootfs view — the host path alone is invisible
there. The guest rootfs also needs a `libpulse` client (or pipewire-pulse).

## 4. Known limits / non-goals (M7 v1)

- **Playback only.** Capture (mic) is phase 2: PA `module-pipe-source` in the
  reverse direction + `RECORD_AUDIO` + an AAudio input stream feeding a
  second ring. The permission helper above is the only capture code that
  exists today.
- **No PA protocol code on host.** Real `pulseaudio` (Android build) is the
  terminator; its binary packaging + exec is TODO(M7-3), config in DESIGN.md.
- **Fixed format** s16le / 48 kHz / stereo end-to-end (pipe-sink + AAudio).
  No resampler; PA does format conversion guest-side of the FIFO.
- **Latency untuned.** Ring ≈170 ms slack, SHARED+LOW_LATENCY AAudio hint,
  pipe-sink default latency. Expect "works, slightly laggy" — tuning
  (PA sink `latency_msec`, AAudio buffer capacity, reader chunk size) is
  phase-2 work after the FIFO reader exists.
- **Underrun = silence** (or test sine). No gap-filling, no drift correction
  between PA's pipe writes and AAudio's clock yet.
- **Auth:** socket is `auth-anonymous=1` inside the app-private dir, guest
  runs as the same UID. Do not expose this socket anywhere world-writable.
- The daemon (when M7-3 lands) is a child process of the app — it dies with
  the app; no foreground service needed for M7.

## 5. Smoke test (no PA needed yet)

Build with `-DARCHBOX_AUDIO_TEST=ON`, call `bridge.start()` from a debug
screen: you should hear 440 Hz. That proves .so packaging, JNI and AAudio;
it does not prove PulseAudio (TODO(M7-2..6) in DESIGN.md).
