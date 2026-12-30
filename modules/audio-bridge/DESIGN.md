# M7 Audio Bridge — Design (one page)

## Decision (primary path)

**Host owns a real PulseAudio daemon; guest owns only the client library.**

1. A PulseAudio binary cross-built for Android (arm64, bionic; Termux's
   `pulseaudio` package build is the reference recipe) ships inside the app
   (`nativeLibraryDir`, copied+chmodded to `filesDir` on first run if needed).
2. The app launches it as a **host child process** with a minimal config:

   ```
   load-module module-native-protocol-unix socket=<files>/pulse/native auth-anonymous=1
   load-module module-pipe-sink file=<files>/pulse-out.fifo sink_name=archbox \
       format=s16le rate=48000 channels=2 channel_map=front-left,front-right
   set-default-sink archbox
   ```
   `auth-anonymous=1` is acceptable only because the socket lives in the app's
   private dir and the guest runs as the same UID (proot). No cookie file.
3. The host drains that FIFO: **FIFO reader thread → ring buffer → AAudio
   output callback** (`native/pulse_aaudio_sink.c`). Fixed format
   (s16le / 48 kHz / stereo) means no resampler/converter in M7.
4. Guest programs are unmodified PA clients: `PULSE_SERVER=unix:<guest-visible
   socket path>` (supplied by `AudioBridge.guestEnv()`), exported by GuestEnv.
   The socket's parent dir must be bind-mounted into the guest rootfs view
   (proot `--bind`, or place the socket under a dir GuestEnv already binds) —
   that bind is a GuestEnv responsibility, see README-INTEGRATION.md.

### Fallback (same host side, zero host changes)

If the Android PA build slips, run the **guest Arch `pulseaudio`** (or
`pipewire-pulse`) daemon inside the rootfs with the *identical*
`module-pipe-sink` config pointed at the same FIFO. Host code only ever sees
raw PCM on a FIFO, so swapping who runs the daemon changes nothing host-side.
Guest-daemon is the fallback, not the primary, because its lifecycle inside
proot (rtkit failures, `/run/user` setup, orphaned daemon after session kill,
rootfs packaging we don't control here) is strictly worse.

## Rejected

| Option | Why not |
|---|---|
| Write a minimal PulseAudio-protocol server from scratch on host | The native protocol surface (auth/credentials, memfd/shared-memory transfers, `pa_context` versioning, timing/latency queries, module/sink/source registry) is months of compat work for zero benefit — real PA already speaks it. |
| PipeWire in guest with an AAudio SPA node plugin | Guest ELFs are Arch glibc binaries; `libaaudio.so` is bionic. A guest process cannot load it. PipeWire would still need a socket/FIFO hop to the host — same FIFO seam, more moving parts (installed PW, session manager) than PA for M7. Revisit only for low-latency phase 2. |
| Ship PA daemon as primary *in guest* | See fallback above: lifecycle/packaging pain, and guest PA is not guaranteed present in the rootfs. |

## Seams (where the TODOs live)

```
guest app ─libpulse─▶ unix socket ─▶ [real pulseaudio, host process]  TODO(M7-3) packaged binary + TODO(M7-4) config
                                          │ module-pipe-sink (stock module, s16le48k stereo FIFO)
                                          ▼
                                   pulse-out.fifo
                                          │ TODO(M7-2) native FIFO reader thread (not yet written)
                                          ▼
                            archbox_audio_write_pcm() ─▶ ring buffer ─▶ AAudio callback ─▶ speaker
                            (native/pulse_aaudio_sink.c, DONE)          (DONE; sine test under ARCHBOX_AUDIO_TEST)
```

## Implementation steps

| # | Step | Status |
|---|---|---|
| 1 | This skeleton: ring buffer, AAudio stream + JNI, `AudioBridge.kt` (env map, lifecycle, permission helper) | ✅ done, compiles (NDK 27) |
| 2 | FIFO reader thread feeding `archbox_audio_write_pcm()`; handle EOF/`EINTR`, block on `open(O_RDONLY)` until PA opens write end | TODO — seam marked in `pulse_aaudio_sink.c` |
| 3 | Cross-build/package Android `pulseaudio` + modules; exec from `nativeStartPulseDaemon()` (currently honest `ENOSYS` stub), log to file, reap on stop | TODO |
| 4 | Minimal `default.pa` (above); verify `pactl info` from guest, then `paplay` tone → speaker | TODO |
| 5 | GuestEnv: bind socket dir into guest + export `PULSE_SERVER`; ensure rootfs has `libpulse` client | TODO (other module) |
| 6 | On-device verify sine test (`ARCHBOX_AUDIO_TEST=ON`), then real tone end-to-end | TODO |
| 7 | Phase 2: capture (`module-pipe-source` reverse direction + `RECORD_AUDIO`), then latency tuning (PA sink latency params, AAudio buffer size, reader chunk) | TODO |

Honesty note: M7 v1 terminates the PA protocol with **real PulseAudio**, not
with our code. Our code starts at the FIFO. Anything claiming more is lying.
