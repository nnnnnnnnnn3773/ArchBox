# ArchBox M1 on-device verification harness (staging)

Reproducible on-device verification for the integrated app
(`com.archbox.app`), to be run **once a phone is attached**. With no
device attached every script degrades gracefully: a clear `SKIP:`
message and exit code `2`, no half-applied state, no crash. Nothing in
this directory is wired into the app build yet — it is a staging area
for the integrator (step 0 below); the previous harness
(`modules/tests/on-device/*.sh`, run *inside* the guest) and the manual
milestone list (`modules/tests/CHECKLIST.md`, M0–M4) remain the source
of truth for in-guest checks.

## Files

| File | Runs where | What it proves |
|---|---|---|
| `install-and-launch.ps1` | Windows host (PowerShell) | adb found → device usable → APK installed `-r` → app launched and on top (`dumpsys activity top`) → screenshot + filtered logcat evidence saved |
| `guest-smoke.sh` (host mode) | Windows host (Git Bash / WSL) | After first install: rootfs generation on disk is complete; `.wayland-rt` socket exists once the desktop was started; `ARCHBOX_PROBE` log markers present if the probe ran |
| `guest-smoke.sh --guest` | Inside the ArchBox terminal | Guest `uname`/`id`, `/bin/true` runs, Wayland env + socket from inside the guest |
| `LoaderProbeActivity.kt` | On device (debug build) | `NativeLoader.execGuest(rootfs, "/bin/true", …)` via the guest ld-linux + `waitGuest` returns 0; `NativePty.createPty()`/`closeFd()` work. Results → logcat tag `ARCHBOX_PROBE` |
| `manifest-snippet.xml` | Build time (integrator) | The hidden `exported=false` activity entry for `LoaderProbeActivity` |

## Runbook (in order)

Work from `E:\linux arm`. USB debugging must be enabled and the
“Allow USB debugging” prompt accepted on the phone.

### 0. Integrate the probe (once, integrator only)

Copy `LoaderProbeActivity.kt` to
`app/src/debug/java/com/archbox/debugprobe/` (debug source set —
preferred) and add the `<activity>` from `manifest-snippet.xml` to
`app/src/debug/AndroidManifest.xml`. The probe uses only classes
already in the integrated app (`NativeLoader`, `NativePty`,
`RootfsInstaller`, `GuestEnv`). Not doing this step is fine for steps
1–3 and 5; step 4 will simply report the probe missing.

### 1. Build (host)

```powershell
.\gradlew.bat assembleDebug   # produces app\build\outputs\apk\debug\app-debug.apk
```

No Gradle command is run by any script in this directory; the APK is
an input, never a side effect.

### 2. Install + launch + evidence (host PowerShell)

```powershell
powershell -ExecutionPolicy Bypass -File .\modules\m1-device-test\install-and-launch.ps1
# several phones attached? pin one:
powershell -ExecutionPolicy Bypass -File .\modules\m1-device-test\install-and-launch.ps1 -Serial <serial-from-adb-devices>
```

- adb resolution: `$env:ADB` → pinned
  `D:\procect vscode\sdkkkk\android-sdk\platform-tools\adb.exe` → `PATH`.
- Output: `screenshots\start-<timestamp>.png`,
  `logs\logcat-<timestamp>.txt` (filtered `ArchBox|AndroidRuntime|
  libarch|wnwayland|CRASH`) plus the raw capture
  `logs\logcat-<timestamp>.raw.txt`.
- No device ⇒ `SKIP: no usable Android device attached …`, exit `2`.
  Multiple devices without `-Serial` ⇒ FAIL (exit `1`) listing serials.

### 3. First install in the UI (on the phone)

Fresh install (clear app data if a previous run left a stale rootfs),
launch ArchBox, let the rootfs install finish, stop at the
“getting started” state. This completes CHECKLIST **M0**; do not
proceed until relaunch is idempotent (no re-extract). Evidence: a
`logcat` excerpt (`ARCHBOX` tag) per CHECKLIST.md §0.

On-disk result to expect: `<files>/archroot/current` (marker **file**
holding the generation number) naming `archroot/gen-<N>/`, the actual
rootfs. There is no `archroot/current/usr/bin/…` path — `current` is
not a directory.

### 4. Loader probe (host → device)

```powershell
adb shell am start -n com.archbox.app/com.archbox.debugprobe.LoaderProbeActivity
adb logcat -d -s ARCHBOX_PROBE:V
```

Expect `RESULT loader_true … status=0`, `RESULT pty_create … closeRc=0`,
`OVERALL PASS`. `SKIP_NO_ROOTFS` here means step 3 is not done (or was
`adb uninstall`-ed away). The activity finishes itself; there is no UI.

### 5. Guest smoke (host, then in-guest if wanted)

```bash
# Git Bash / WSL bash on the host, from repo root:
bash modules/m1-device-test/guest-smoke.sh        # adb + run-as checks
```

Then, inside the ArchBox terminal (app UI — automation from `adb shell`
cannot exec guest binaries, see Limitations):

```bash
bash ~/Android/Download/archbox-checks/run-all.sh   # CHECKLIST M1–M3 suite
bash guest-smoke.sh --guest                         # optional quick in-guest check
```

`guest-smoke.sh` exit codes: `0` PASS, `1` FAIL, `2` SKIP (no device /
non-debuggable build / rootfs not installed yet, each with the reason
and the next manual step printed).

### 6. Review evidence (host)

Open the newest `screenshots/start-<timestamp>.png` and
`logs/logcat-<timestamp>.txt`; tick CHECKLIST.md M0–M3 only for results
actually observed, and file the log/screenshot refs in the sign-off
table. Repeat step 2 after any rebuild; repeat steps 3–5 per device
class (Adreno primary, Mali fallback — CHECKLIST device matrix).

## Limitations (honest SKIP paths)

- **Guest binaries cannot be exec’d from `adb shell`.** They are
  glibc programs whose interpreter (`/lib/ld-linux-aarch64.so.1`) lives
  inside the rootfs; the host (bionic) `execve` looks for it on the
  host filesystem and fails. The supported paths are the in-app
  terminal (UI-driven) and `NativeLoader.execGuest` (step 4), which
  execs through the guest ld-linux. `guest-smoke.sh` verifies on-disk
  state and prints `SKIP:` for everything needing the guest runtime
  instead of faking a pass.
- **`run-as` needs a debuggable build.** `guest-smoke.sh` inspects
  app-private files via `run-as com.archbox.app`; against a release
  build it prints `SKIP: run-as … denied` and stops. The debug APK
  from step 1 works.
- **Probe activity is `exported=false`.** Startable via
  `adb shell am start` on most Android versions; if yours answers
  “Permission Denial … not exported”, flip it to `exported="true"`
  **only** in the debug source-set manifest (`src/debug/`, never
  `src/main/`) and rebuild.
- **No device = no verdict.** Exit `2` everywhere means “not run”,
  never pass/fail. A green run requires the PASS lines, not merely
  exit code `0` with skips you did not read.

## Exit-code summary

| Script | 0 PASS | 1 FAIL | 2 SKIP |
|---|---|---|---|
| `install-and-launch.ps1` | installed, on top, evidence saved | adb/APK missing, install failed, not on top, capture failed | no usable device |
| `guest-smoke.sh` | no FAIL (not-yet-started desktop/probe = noted SKIP) | rootfs incomplete, socket path broken | no adb/device, run-as denied, no rootfs yet |

(Related: the in-guest suite `modules/tests/on-device/run-all.sh`
exits `0`/`1` only — PASS/FAIL per check, no SKIP concept.)
