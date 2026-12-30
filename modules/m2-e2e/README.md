# ArchBox M2 end-to-end install harness (staging)

End-to-end on-device run for the integrated app (`com.archbox.app`):
install the debug APK with `adb install -r`, launch it, optionally tap
**Install Linux** in the UI, wait for the rootfs marker, run the
`LoaderProbeActivity`, and save logcat + screenshot evidence with a
summary table (`installed? launched? rootfs? probe?`).

This replaces/improves `scripts/device-test/install-and-launch.ps1`
(integrated harness v2). The v2 bug: its `Invoke-Adb` wrapper used a
`param()` block with `ValueFromRemainingArguments`, so PowerShell
parameter binding tried to consume dash-arguments such as `-r`
(`install -r`), `-l` (`devices -l`, `ls -l`) and `-c` (`logcat -c`) as
named parameters of the wrapper itself, and the call died before adb
ran. `e2e-install.ps1`'s `Invoke-AdbNative` has **no `param()` block**
and forwards `$args` verbatim (`& $Adb @prefix @args`), so dash-args
survive intact. It also returns a result object
(`ExitCode`/`Lines`/`Text`) so callers never trust a stale
`$LASTEXITCODE`.

Nothing here builds anything (no Gradle is run by the script; the APK
is an input) and nothing is wired into the app build. Evidence lands
in `screenshots\` and `logs\` next to `e2e-install.ps1`.

Reference phone for this harness: V2352A (Snapdragon SM8635,
Android 16, kernel 6.1, 4K pages), adb serial `10CEA61LYF00131` —
used below only as an *example* value. The script itself never
hardcodes a serial: it reads `-Serial`, then `$env:ADB_SERIAL`, then
`$env:ANDROID_SERIAL`, then auto-picks the single usable device.

## Files

| File | Runs where | What it proves |
|---|---|---|
| `e2e-install.ps1` | Windows host (PowerShell 5.1+ / 7) | adb resolved → device usable → APK installed `-r` → app on top (`dumpsys activity top`) → rootfs marker/poll → probe classification → filtered logcat + final screenshot |
| `README.md` (this file) | — | Exact commands and marker interpretation |

Related (unchanged, in `scripts/device-test/`): `guest-smoke.sh`
(host `run-as` rootfs/socket/log-marker checks; in-guest `--guest`
mode) and the original `install-and-launch.ps1`.

## Prerequisites

- USB debugging enabled on the phone and the “Allow USB debugging”
  prompt accepted.
- A debug APK (default `E:\linux arm\app\build\outputs\apk\debug\app-debug.apk`).
  `run-as` rootfs checks need a **debuggable** build (the debug APK is).
- `adb` resolvable, in this order: `-AdbPath` → `$env:ADB` →
  `%ANDROID_HOME%\platform-tools\adb.exe` →
  `%ANDROID_SDK_ROOT%\platform-tools\adb.exe` →
  `%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe` → `PATH`.
  (No machine-pinned path is hardcoded.)

## Commands (exact)

Work from `E:\linux arm`. USB debugging must be enabled and the
prompt accepted on the phone.

### 0. Dry run first (prints the plan, touches nothing)

```powershell
powershell -ExecutionPolicy Bypass -File .\modules\m2-e2e\e2e-install.ps1 -DryRun
```

`-DryRun` resolves adb/serial/APK locally, prints every command the
real run would execute plus the tap/poll/classification rules, runs
**no** adb command, creates no evidence files, and exits `0`. It
doubles as the parse/smoke check on a host with no phone attached.

### 1. Default run (safe: no auto-tap)

```powershell
$env:ADB_SERIAL = '10CEA61LYF00131'   # the V2352A test phone (example)
powershell -ExecutionPolicy Bypass -File .\modules\m2-e2e\e2e-install.ps1
# or pin explicitly instead of the env var:
powershell -ExecutionPolicy Bypass -File .\modules\m2-e2e\e2e-install.ps1 -Serial 10CEA61LYF00131
```

Default behaviour: install `-r`, launch, foreground check, rootfs
marker check. If the rootfs is absent, the UI dump is parsed and the
planned **Install Linux** tap centre is printed, but **not tapped**
(`-TapInstall` OFF). The run then finishes fast with `rootfs=NO` and
exit `1` — it does not sit polling for 10 minutes waiting for a tap
that will never come (polling only runs after a real tap, or to
confirm a pre-existing marker).

### 2. Full run including the rootfs install tap

```powershell
powershell -ExecutionPolicy Bypass -File .\modules\m2-e2e\e2e-install.ps1 -TapInstall
# tune the wait if the first extract is slow on this device:
powershell -ExecutionPolicy Bypass -File .\modules\m2-e2e\e2e-install.ps1 -TapInstall -TimeoutSec 900
```

With `-TapInstall`, when the rootfs marker is absent the script dumps
the UI, finds the node with text exactly `Install Linux`, taps the
centre of its `bounds`, then polls
`run-as com.archbox.app ls -l /data/data/com.archbox.app/files/archroot/current`
every 5 s (`-PollSec`, default 5) up to `-TimeoutSec` (default 600).

### 3. Optional parameters

| Parameter | Default | Meaning |
|---|---|---|
| `-ApkPath` | `E:\linux arm\app\build\outputs\apk\debug\app-debug.apk` | APK installed with `-r` |
| `-Serial` | `''` (→ `ADB_SERIAL` → `ANDROID_SERIAL` → auto) | target phone serial |
| `-AdbPath` | `''` (→ `ADB` env → SDK dirs → PATH) | explicit `adb.exe` |
| `-TapInstall` | OFF | actually tap **Install Linux** (default: print planned tap only) |
| `-TimeoutSec` | `600` | max rootfs poll wait after a tap |
| `-PollSec` | `5` | seconds between marker polls |
| `-DryRun` | OFF | print plan only, run no adb command, exit 0 |

### 4. Review the evidence

Newest files under `modules\m2-e2e\`:

- `screenshots\final-<timestamp>.png` — final screen (after probe).
- `logs\logcat-<timestamp>.txt` — filtered
  `ARCHBOX|ARCHBOX_PROBE|AndroidRuntime|libarch`; the header records
  tap/probe/filter provenance.
- `logs\logcat-<timestamp>.raw.txt` — unfiltered dump kept alongside
  (check it before concluding the app was silent if the filtered copy
  has 0 hits).
- `logs\window_dump-<timestamp>.xml` — UI dump used for the tap
  (only when the rootfs was absent at launch).
- `logs\probe-<timestamp>.txt` — probe `am start` output +
  classification + the `ARCHBOX_PROBE` lines seen during the wait.

## What each summary row / marker means

Overall exit codes: `0` PASS, `1` FAIL, `2` SKIP (no usable device).

| Row | Values | Interpretation |
|---|---|---|
| `installed` | `YES` / `NO` | `adb install -r` exited 0 **and** printed `Success`. `NO` aborts before launch (exit 1) — usually a stale/corrupt APK or a signature mismatch requiring `adb uninstall` first. |
| `launched` | `YES` / `NO` | `dumpsys activity top` mentions `com.archbox.app/.MainActivity` (or the package in the top stack) after `am start -W`. `NO` = crash on start or wrong component; the captured logcat is the next thing to read. Authoritative over the `am start` exit code. |
| `rootfs` | `YES` / `NO` / `UNKNOWN` | `YES`: `run-as … ls -l …/files/archroot/current` succeeded (marker **file** holding the generation number; `gen-<N>/` next to it is the rootfs — an alternate dir/symlink layout also counts), **or** the probe reported `OVERALL PASS` (loader can only pass against a real rootfs). `NO`: marker absent after the poll, or absent with no tap issued. `UNKNOWN`: `run-as` denied/unreadable (non-debuggable build) — FAIL-soft: the run continues and the UI/probe evidence is used, but `UNKNOWN` is never silently upgraded to `YES` without probe proof. |
| `probe` | `RAN_PASS` / `RAN_FAIL` / `RAN_SKIP_NO_ROOTFS` / `RAN_UNKNOWN` / `DENIED` / `NOT_FOUND` | See the probe table below. |
| `evidence` | `YES` / `see FAIL lines` | Final screenshot + logcat saved non-empty. Capture failure fails the run even if everything else passed. |

### Probe classification (`LoaderProbeActivity`, tag `ARCHBOX_PROBE`)

The probe activity is debug-only and `android:exported="false"`
(`app/src/debug/AndroidManifest.xml`). The script captures the
`am start` output, then polls `logcat -s ARCHBOX_PROBE:V` for the
`OVERALL …` line:

| `probe` value | Meaning | Effect on exit code |
|---|---|---|
| `RAN_PASS` | `OVERALL PASS` — `RESULT loader_true … status=0` (exec of guest `/bin/true` via guest ld-linux + wait returned 0) and `RESULT pty_create … closeRc=0`. Also proves the rootfs exists. | none (pass) |
| `RAN_FAIL` | `OVERALL FAIL` — loader/PTY probe genuinely failed (missing guest binary, `execGuest` error, non-zero status, PTY failure…). The `FAIL …` lines in logcat say which. | **FAIL (1)** |
| `RAN_SKIP_NO_ROOTFS` | `OVERALL SKIP_NO_ROOTFS` — probe ran, PTY part may have passed, but no rootfs to probe yet (first install not done). | fails via the `rootfs` row (below), not via probe alone |
| `RAN_UNKNOWN` | `am` claimed `Starting:` but no `OVERALL` line appeared within ~20 s (probe hung/crashed before logging, log line lost), or the `am` output was neither clean-start nor a recognised refusal. Check `logs\probe-*.txt` + filtered logcat. | WARN only if the core rows passed |
| `DENIED` | Android refused the launch: `Permission Denial … not exported`. This is the `exported="false"` manifest entry meeting a stricter Android policy — the probe code never ran. Fix (if a strict probe gate is wanted): flip `android:exported` to `"true"` **only** in `app/src/debug/AndroidManifest.xml` (never `src/main`), rebuild the debug APK, rerun. | WARN only (summary stays visible); does **not** by itself fail an otherwise clean run |
| `NOT_FOUND` | Activity not resolvable in the installed APK (`Error type 3` / unable to resolve Intent) — release build, or the debugprobe activity was never integrated into this APK. | WARN only, same rationale as `DENIED` |

Deliberate gating choice: the FAIL rows are *core* failures
(install / launch / rootfs / evidence / probe-actually-ran-and-failed).
`DENIED`/`NOT_FOUND` mean the probe *could not be exercised on this
build/manifest*, which is reported loudly in the summary table and in
`logs\probe-<timestamp>.txt` but is not conflated with an
install/launch/rootfs failure. If you need the probe as a hard gate,
treat any summary with `probe != RAN_PASS` as not-proven and fix the
manifest/build per the table above.

### Rootfs marker details

- Path: `<files>/archroot/current` =
  `/data/data/com.archbox.app/files/archroot/current` on device.
- It is a marker **file** containing a generation number
  (`RootfsInstaller.CURRENT_MARKER_NAME = "current"`); the rootfs
  itself is `archroot/gen-<N>/` with `usr/bin/{bash,true}` and
  `lib/ld-linux-aarch64.so.1`. There is no `archroot/current/usr/bin/…`.
- Detection is single-command only (`run-as … ls -l <path>`): `adb
  shell` re-joins argv with spaces, so a remote `sh -c '…'` script
  would be mangled. Exit code **and** output text are both checked
  (`No such file…` ⇒ `not-installed`; `not debuggable` /
  `Permission denied` ⇒ `unknown`).
- Guest glibc binaries still cannot be exec’d directly from
  `adb shell`/`run-as` (host kernel resolves the guest PT_INTERP
  ld-linux on the host fs). That is expected, not a harness bug — the
  supported exec path is the probe's `NativeLoader.execGuest` or the
  in-app terminal. See `scripts/device-test/guest-smoke.sh` header.

### Tap details

- UI dump: `adb shell uiautomator dump /sdcard/window_dump.xml`,
  pulled to `logs\window_dump-<ts>.xml`. The node with
  `text="Install Linux"` (exact; `ShellUiState` primary-action label
  when `rootfsInstalled == false`) is located by XML parse with an
  attribute-order-independent fallback scan; tap centre =
  midpoint of `bounds="[x1,y1][x2,y2]"`.
- Default OFF prints `PLANNED TAP (not tapped…): adb shell input tap
  <cx> <cy>` — the phone state is untouched. `-TapInstall` issues
  exactly that tap.
- If the rootfs is already installed, dump/tap are skipped entirely.
- If the button text is not found, that is a FAIL line (UI not at the
  install screen, or the label changed) — check the dump XML and the
  final screenshot; no tap is guessed.

## Exit-code summary

| Code | Meaning | Typical cause |
|---|---|---|
| `0` PASS | installed + launched/on top + rootfs confirmed + evidence saved (probe `DENIED`/`NOT_FOUND` possible as WARN — read the table) | happy path |
| `1` FAIL | adb/APK missing, install failed, app not on top, rootfs unconfirmed after poll, probe ran + `OVERALL FAIL`, tap/UI failures, or evidence capture failed | see the `FAIL:` lines; evidence is still captured for post-hoc steps |
| `2` SKIP | no usable device | none attached / offline / unauthorized — connect, accept the USB-debugging prompt, check `adb devices -l`, rerun. `2` is “not run”, never a pass. |

Multiple usable devices without `-Serial`/`ADB_SERIAL` also exits
`1` (listing the serials) so evidence can never be silently
attributed to the wrong phone.

## Troubleshooting quick map

| Symptom | First check |
|---|---|
| `SKIP: no usable Android device…` (exit 2) | `adb devices -l` shows the V2352A as `device` (not `unauthorized`/`offline`); unlock phone, accept prompt |
| `multiple usable devices…` (exit 1) | pass `-Serial <serial>` or set `ADB_SERIAL` |
| `adb install -r failed` | APK exists at `-ApkPath`? signature mismatch vs the manually installed build ⇒ `adb uninstall com.archbox.app` once (loses app data/rootfs), then rerun |
| `launched = NO` | filtered logcat for `AndroidRuntime` crash lines right after launch |
| `PLANNED TAP … NOT tapped` + `rootfs=NO` (exit 1, default run) | expected without `-TapInstall`; rerun with `-TapInstall` or install in the UI |
| `text "Install Linux" not found` | open `logs\window_dump-*.xml` + final screenshot; app may be on a different screen or relabelled |
| poll timed out | first extract still running in the app (watch the phone) — rerun; a later run confirms the marker with no tap. Raise `-TimeoutSec` if extracts are consistently slow |
| `rootfs = UNKNOWN` | `run-as` denied ⇒ non-debuggable (release) APK; use the debug APK. FAIL-soft kept the run alive; probe `RAN_PASS` can still prove the rootfs |
| `probe = DENIED` | `exported="false"` refusal — flip to `true` in `src/debug` manifest only, rebuild, rerun (see probe table) |
| `probe = NOT_FOUND` | installed APK lacks the debugprobe activity (release build / not integrated) — install the debug APK |
| filtered logcat has 0 hits | read `logcat-<ts>.raw.txt` before concluding anything; also the device log buffer rotates during a long rootfs extract, so very early lines may be gone |
