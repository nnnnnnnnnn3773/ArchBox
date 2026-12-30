# M1 Audio Wire — Integration (staging, not yet wired into app/)

Kotlin-only glue in this directory (`com.archbox.audio.wiring`). No new
dependencies (coroutines is already an app dependency:
`kotlinx-coroutines-android` in `app/build.gradle.kts`). Nothing here was
compiled with the app build; copy the three `.kt` files into
`app/src/main/java/com/archbox/audio/wiring/` to integrate.

| File | Role |
|---|---|
| `AudioSessionGlue.kt` | `startAudioForGuest(context, filesDir): AudioBridge?`, `startAudioSessionForGuest(...) : StartedAudio?` (bridge + env + `StartResult`), idempotent null-safe `stopAudio(bridgeOrSession)` |
| `FifoPumpDesign.kt` | `FifoPump` interface + TODO(M7-2) `PulseFifoPump` skeleton (FIFO → `bridge.writePcm`) |
| `DebugTestTone.kt` | Settings-gated test-tone helper; no-op returning `false` (no seam exposed yet, see below) |

Primary path (from `modules/audio-bridge/DESIGN.md`): **host PulseAudio
daemon → `module-pipe-sink` FIFO → AAudio sink**; the guest is a PA client
only, via `PULSE_SERVER`. `AudioBridge` (app module) owns start/stop/close,
`guestEnv()`, `writePcm(...)`, native lib `archaudio`.

## Known mismatches — resolve before enabling the pump

1. **FIFO path.** This module's spec convention is `<filesDir>/pulse/pcm.fifo`
   (`PulseFifoPump.FIFO_RELATIVE_PATH`), but current `AudioBridge.fifoPath`
   is `<filesDir>/pulse-out.fifo` (`nativePrepareFifo` in `start()`, and
   DESIGN.md's `module-pipe-sink file=`). The pump logs loudly on mismatch.
   Pick exactly one before enabling: (a) change `AudioBridge.fifoPath` +
   daemon config to `pulse/pcm.fifo`, or (b) keep `pulse-out.fifo` and use
   `PulseFifoPump.forBridge(bridge, filesDir)` / pass `bridge.fifoPath`.
   The daemon config and the pump must name the same FIFO.
2. **No test-tone JNI.** `AudioBridge` exposes no test-tone API; the sine in
   its KDoc is native-only under `ARCHBOX_AUDIO_TEST`. `DebugTestTone` is
   therefore a gated no-op returning `false` — seam documented in its KDoc.
3. **Daemon not launched yet.** `AudioBridge.start()` attempts
   `nativeStartPulseDaemon` (TODO(M7-3), currently a stub). The glue returns
   the bridge when the AAudio sink is up even if `pulseDaemonStarted=false`,
   and logs it — `PULSE_SERVER` will refuse guest connections until M7-3.

## Where to call in the session start sequence

Audio must start **before** the guest env is built, because the env provider
is captured when the session is constructed. In `GuestSessionManager` terms:
before constructing it (or before evaluating its `envProvider` lambda), and
before `startShell()` / `startProgram()` → `launcher.exec(...)`.

```kotlin
// 1. Start audio (mkdirs <filesDir>/pulse, checks native lib, starts sink).
//    null = libarchaudio missing / sink failed: log already emitted,
//    continue the session silent with no PULSE_SERVER override.
val started = startAudioSessionForGuest(context, context.filesDir)
val audioEnv = started?.env ?: emptyMap()          // PULSE_SERVER=unix:<abs socket>

// 2. Merge into GuestEnv. `extra` is applied last in GuestEnv.build() and
//    wins; passing pulseServer too is harmless belt-and-braces.
val guestEnv = GuestEnv(
    rootfs = rootfs, waylandRuntimeDir = runtimeDir,
    pulseServer = audioEnv["PULSE_SERVER"], extra = audioEnv,
)

// 3. proot-bind / pathshim exemption (below) must be in place before exec.

// 4. Only now construct the manager / exec the guest with guestEnv.build().

// 5. Optional, debug only: DebugTestTone.playTestTone(started?.bridge,
//    enabled = BuildConfig.DEBUG && settings.debugAudioTestTone)

// 6. Session end, in `finally` after the guest is stopped/reaped:
//    pump.stop() first (if started), then:
stopAudio(started)   // or stopAudio(started?.bridge); idempotent, null-safe
```

`startAudioForGuest(context, filesDir): AudioBridge?` is the same call when
you only need the bridge; its env is then `bridge.guestEnv()`.

Socket path: `<filesDir>/pulse/native`, so e.g.
`PULSE_SERVER=unix:/data/user/0/<pkg>/files/pulse/native`.

## proot bind obligation + pathshim exemption

`AudioBridge` is constructed with `guestRuntimeDir = null`, so
`guestSocketPath` is the **host absolute path** above. Under proot that path
does not exist inside the guest unless the launcher bind-mounts it at the
identical absolute path. Obligation (launcher/GuestEnv side, not done here):

- Bind: proot `--bind=<filesDir>/pulse:<filesDir>/pulse` (bind the parent
  dir, not the socket file) so `pulse/native` resolves in-guest.
- **Pathshim exemption list: `<filesDir>/pulse`** (directory prefix). Like
  `XDG_RUNTIME_DIR` in `GuestEnv.kt`, the native path shim must pass paths
  under `<filesDir>/pulse` through verbatim — never prefix them with the
  rootfs. This covers the `native` socket and, if the guest-daemon fallback
  is ever used, its FIFO under the same dir.
- Alternative (not used by this glue): pass `guestRuntimeDir` to the
  `AudioBridge` constructor so `guestEnv()` emits a guest-view path and the
  bind target can differ from the host path. Would need a glue parameter.

Guest prerequisites (rootfs packaging, not this code): a libpulse client
(`libpulse.so` / `pactl`) in the rootfs. Host daemon config is DESIGN.md's
minimal `default.pa` (`module-native-protocol-unix` on the socket above +
`module-pipe-sink` on the one true FIFO path, `s16le rate=48000 channels=2`).

## FIFO pump (FifoPumpDesign.kt) — enabling checklist

- Pump runs a coroutine on `Dispatchers.IO`: `read()` → `bridge.writePcm(...)`.
  Fixed format: **48000 Hz × 2ch × 2 bytes = 192,000 B/s**, frame = 4 B,
  chunk = 10 ms = 1920 B.
- **Blocking-open warning:** `O_RDONLY` blocks in `open()` until PA opens
  the write end and EOFs when PA closes/restarts. The skeleton therefore
  opens `O_RDWR`-equivalent (`RandomAccessFile(path, "rw")`): no blocking
  open, no EOF (the reader is its own writer) — but a dead daemon looks
  like idle, so liveness comes from daemon management (M7-3).
- **Cancellation via close:** `stop()` closes the stream (unblocking
  `read()`) and cancels the job; coroutine cancellation alone cannot
  interrupt a blocking read. Verify close-unblocks-read on device (TODO(M7-2)).
- Never `createNewFile()` a missing FIFO (regular-file semantics) and verify
  `S_ISFIFO` before opening — both marked TODO(M7-2) in the skeleton.
- Start the pump only after the PA daemon (M7-3) is up; stop it before
  `stopAudio(...)`.

## Permissions

- **Playback: none.** `AudioBridge.start()` requests nothing; do not add a
  permission request to session start.
- **Capture (phase 2, later):** declare `RECORD_AUDIO` in the manifest and
  call `AudioBridge.requestRecordAudio(activity)` /
  `AudioBridge.hasRecordAudioPermission(context)` only when capture is
  actually used.

## Verification (after copy-in; not run here)

1. Build app; confirm no new deps were needed.
2. Logcat tags `AudioBridge` / `AudioSessionGlue`: native loaded, sink
   started, daemon state (honest `false` until M7-3).
3. In guest: `pactl info` against `PULSE_SERVER`, then `paplay` a tone →
   speaker (needs M7-2 pump + M7-3 daemon + unified FIFO path).
4. Missing-`.so` build: session still starts, audio logs a warning, silence.
