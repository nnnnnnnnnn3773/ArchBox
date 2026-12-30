# ArchBox on-device verification checklist

Manual verification for the Android Arch launcher app, mapped to plan
milestones **M0–M4**. Automated companions: host JVM unit tests
(`src/test/`, see below) and guest shell scripts (`on-device/`).

How to use: work top to bottom on a freshly installed rootfs. Tick
`[x]` only when the *Expected* result is actually observed. For every
failure capture (1) the matching `adb logcat` excerpt and (2) the
failing script's output (`RESULT: FAIL ...` line plus the `FAIL:` lines
above it) before retrying.

## 0. Pre-flight, logs, devices

### Pre-flight

- [ ] `adb devices` shows the target device in `device` state.
- [ ] Device has enough free storage for the rootfs + `pacman -Syu`
      growth (`adb shell df -h /data`, leave several GB headroom).
- [ ] App version/build recorded (sign-off table at the bottom).
- [ ] Host JVM tests pass (see "Host unit tests" below) — do not debug
      on-device failures that the JVM tests already cover.

### Capturing logs (do this for every milestone)

App-level logs use the `ARCHBOX` tag; the vendored Wayland code logs
under `WaylandSession`, `WaylandClipboard`, `WaylandTextInput`. Capture
all of them, plus `AndroidRuntime` for crashes:

```bash
# Clear, then watch live while reproducing (Ctrl-C to stop):
adb logcat -c
adb logcat -s ARCHBOX:V WaylandSession:V WaylandClipboard:V WaylandTextInput:V AndroidRuntime:E

# Save a snapshot to a file instead (after reproducing):
adb logcat -d -s ARCHBOX:V WaylandSession:V WaylandClipboard:V WaylandTextInput:V AndroidRuntime:E > archbox-log.txt
```

- [ ] Live/saved log captured for this run and filed with the sign-off.

### On-device scripts

From the repo root, push the scripts where the guest can reach them
(the guest sees shared storage at `~/Android`):

```bash
adb push modules/tests/on-device /sdcard/Download/archbox-checks
```

Then, inside the ArchBox guest terminal (M1 onwards):

```bash
bash ~/Android/Download/archbox-checks/run-all.sh
# or individually: check-bash.sh, check-net.sh, check-pacman.sh, check-wayland.sh
```

Invoking via `bash script.sh` needs no execute bit; for direct `./`
execution run `chmod +x *.sh` in the guest first. `check-bash.sh` and
`check-wayland.sh` only make sense *inside* the guest (host `adb shell`
has no guest bash/env). `check-pacman.sh` takes a while (DB sync) and
needs network; `check-wayland.sh` opens `foot` for ~3 s — screenshot
the device screen during that window.

### Device matrix

| Priority | Device class | GPU/path | Gate |
|---|---|---|---|
| Primary | Flagship Snapdragon (e.g. 8 Gen 2/3 class) | Adreno 7xx — primary Vulkan/GLES path | Must pass M0–M4 |
| Secondary | Mid-range Snapdragon | Adreno 6xx — same path, lower perf headroom | Must pass M0–M4 |
| Fallback | Pixel (Tensor G2/G3 class) or MediaTek/Exynos | Mali — fallback renderer path | Must pass M0–M4 **correctness**; perf is noted, not gated |
| Smoke only | Emulator / x86_64 | Software | M0–M2 plumbing only; never a substitute for Adreno/Mali results |

- [ ] Record exact model + GPU (`adb shell getprop ro.product.model`,
      `adb shell getprop ro.hardware`, Settings → About) in the sign-off.

## M0 — Install rootfs

- [ ] Fresh install (clear app data or uninstall/reinstall first).
- [ ] Launch app; rootfs install/extract runs to completion with no
      error dialog; progress matches the `ARCHBOX` log (no fatal).
- [ ] Relaunch: install is detected as already-present (no re-extract,
      no corruption error).
- [ ] Evidence: install log excerpt filed.
- **Pass:** clean first-install + idempotent relaunch on both an
  Adreno and a Mali device.

## M1 — Terminal

- [ ] Open the terminal; a guest bash prompt appears and accepts input.
- [ ] Run the basics by hand: `echo hello`, `uname -a`, `id`.
- [ ] Guest env is sane: `echo $WAYLAND_DISPLAY` → `wayland-0`,
      `echo $HOME` points under the rootfs, `echo $XDG_RUNTIME_DIR`
      ends with `.wayland-rt`.
- [ ] Run `check-bash.sh` in the guest → ends `RESULT: PASS (check-bash)`.
- [ ] Keyboard input works (incl. special keys you use daily), window
      resize keeps the prompt usable.
- **Pass:** interactive guest shell + `check-bash.sh` PASS. Evidence:
  script output + log excerpt.

## M2 — `pacman -Syu` (incl. network)

- [ ] In the guest: `ping -c1 1.1.1.1` or a known host resolves
      (ICMP may be permission-denied under proot — DNS is the gate).
- [ ] Run `check-net.sh` → `RESULT: PASS (check-net)` (resolv.conf has
      a nameserver and `getent hosts archlinux.org` resolves).
- [ ] Run a **full** upgrade by hand and let it finish uninterrupted:
      `pacman -Syu --noconfirm` (this is deliberately stronger than
      `check-pacman.sh`, which only does `-Sy` + the `hello` cycle).
- [ ] Run `check-pacman.sh` → `RESULT: PASS (check-pacman)`
      (`-Sy`, install `hello`, it greets, remove, verified gone).
- [ ] Restart the guest session; packages installed in M2 persist.
- **Pass:** `-Syu` completes with no errors, `check-net.sh` and
  `check-pacman.sh` PASS, state survives a session restart.

## M3 — Wayland client opens

- [ ] Start the Wayland session from the app; `ARCHBOX`/`WaylandSession`
      log shows the session starting with no fatal/error about the
      runtime dir or socket.
      Integration note: the launcher must export the *same*
      `<filesDir>/.wayland-rt` dir the compositor created — if the
      guest's `XDG_RUNTIME_DIR` differs, the socket will not be found.
- [ ] In the guest: `ls -l "$XDG_RUNTIME_DIR/$WAYLAND_DISPLAY"` shows
      the `wayland-0` socket.
- [ ] Run `check-wayland.sh` → `RESULT: PASS (check-wayland)`
      (`weston-info` runs and/or `foot` launches and stays alive).
      During the ~3 s `foot` window capture a screenshot from the host:
      `adb exec-out screencap -p > foot.png` — the foot window showing
      `archbox-foot-ok` must be visible.
- [ ] Type into the opened client; input reaches it (text appears).
- [ ] Close the client; compositor/session stays up, no crash in log.
- **Pass:** socket present, one real client verified by the script,
  screenshot evidence filed, input works. Repeat on Mali (fallback
  renderer): same correctness bar, frame rate noted only.

## M4 — Integration: clipboard, rotation, audio

### Clipboard round-trip

- [ ] Android → guest: copy `archbox-clip-123` in any Android app,
      paste into the guest client (foot/editor) — exact text arrives.
- [ ] Guest → Android: copy text in the guest client, paste into an
      Android app — exact text arrives.
- [ ] Repeat with a longer/multi-word string; optional: unicode text.
- [ ] On failure check the `WaylandClipboard` log lines first.
- **Pass:** both directions, exact text, no truncation/corruption.

### Rotation

- [ ] With a Wayland client (foot) open, rotate portrait → landscape
      and back.
- [ ] Client resizes/redraws without crashing or going black; session
      and terminal survive; touch/keyboard input still work afterwards
      in the new orientation.
- [ ] `ARCHBOX` log shows the rotation handled (no restart loop).
- **Pass:** two full rotations, client usable in both orientations.

### Audio test tone

- [ ] Play a short test tone from the guest through the shipped audio
      backend and confirm it is audible from the device speaker
      (e.g. 440 Hz, ~2 s; with `alsa-utils`: `speaker-test -t sine -f 440 -l 1`;
      otherwise the PulseAudio/PipeWire test command your build ships —
      record the exact command used in the sign-off notes).
- [ ] Volume/routing behave (tone stops when the client/session stops;
      no stuck audio after closing the client).
- **Pass:** tone heard, clean start/stop, no audio-related crash in log.

## Host unit tests (run before touching a device)

```bash
./gradlew :modules:tests:test   # Windows: .\gradlew.bat :modules:tests:test
```

Requires `include(":modules:tests")` in the root `settings.gradle.kts`
(the module is pure-JVM/JUnit 5, no Android SDK). Coverage:

- `GuestEnvTest` — `WAYLAND_DISPLAY=wayland-0`, XDG_RUNTIME_DIR
  exemption (verbatim, never rootfs-prefixed, `.wayland-rt` socket dir),
  `LD_PRELOAD` shim path set/omitted, `HOME` under rootfs, env/array
  agreement with the path rewriter.
- `PathRewriteTest` — table-driven prefix rules: `etc/usr/var/home/tmp`
  rewritten under `ARCHBOX_ROOT`; `.wayland-rt` socket path,
  rootfs-internal paths, relative paths, and `/dev/null|zero|urandom`
  exempt; `..`/double-slash pinned as pure-prefix (no normalisation);
  lookalikes (`/etcfoo`, `/tmp/.wayland-rtfoo`, …) not rewritten.

These tests embed pure-Kotlin reference implementations of the env
builder and the path rewriter. Production code (native shim,
`GuestEnv`) must match their semantics — if a device failure contradicts
them, the device/production side is the bug, not the table.

## Sign-off

| Date | Device (model / GPU) | Android | Build / commit | Tester | M0 | M1 | M2 | M3 | M4 clip | M4 rot | M4 audio | Log / screenshot refs |
|---|---|---|---|---|---|---|---|---|---|---|---|---|
|  |  |  |  |  | ☐ | ☐ | ☐ | ☐ | ☐ | ☐ | ☐ |  |
|  |  |  |  |  | ☐ | ☐ | ☐ | ☐ | ☐ | ☐ | ☐ |  |

Release gate: M0–M4 ticked on one Adreno (primary) device **and**
correctness-ticked on one Mali (fallback) device, with logs filed.
