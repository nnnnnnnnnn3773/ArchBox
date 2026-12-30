# ArchBox M3 manual-map probe — runbook (staging)

`LoaderProbeManualActivity` is the manual-map counterpart of the integrated
debug probe (`app/src/debug/java/com/archbox/debugprobe/LoaderProbeActivity.kt`,
which exercises `NativeLoader.execGuest` through the guest ld-linux). This
probe drives the manual ELF mapper instead — the NixBox-style `execMapped`
that never `execve`s the guest binary, so the seccomp filter dying at exec
time (handler reset to default, filter survives → guest killed by SIGSYS)
is designed out rather than patched around.

**Status: staging only.** Nothing here is wired into the app build yet, and
nothing here was built or run while staging (no Gradle by instruction).
The probe becomes runnable only after the integrator steps below *and*
after the `ManualLoader` JNI contract is reconciled with the finalized
m3-manualmap library (see “JNI contract” — at staging time
`modules/m3-manualmap` did not exist in the tree, so the contract below is
the *expected* signature, written to mirror `NativeLoader`).

## Files

| File | Goes to | What it is |
|---|---|---|
| `LoaderProbeManualActivity.kt` | `app/src/debug/java/com/archbox/debugprobe/` | The probe (package `com.archbox.debugprobe`). Runs `/bin/true` and `bash -c …` via `ManualLoader.execMapped` with `fakeUid=0/fakeGid=0`, 15 s `waitGuest` watchdog each, results to logcat tag `ARCHBOX_PROBE2` + `files/debugprobe/probe-result.txt` |
| `ManualLoader.kt` | `app/src/main/java/com/archbox/` (**contract stub — read the warning in the box below**) | Expected JNI declarations for `execMapped`/`waitGuest`/`killGuest`/`lastError` |
| `manifest-snippet.xml` | merged into `app/src/debug/AndroidManifest.xml` | `<activity>` entry, `exported=true` **debug-only** (Android 16 denies `adb shell am start` to non-exported activities — verified on-device) |

> **⚠️ `ManualLoader.kt` is a contract stub, not a deliverable to copy
> blindly.** If the real m3-manualmap work lands a `ManualLoader` in
> `app/src/main` first, delete this stub and copy only the activity.
> If its finalized signature differs from the stub, fix the stub and the
> single `execMapped` call site in `LoaderProbeManualActivity.runMapped()`
> together, then correct the contract section below. Never ship two
> `com.archbox.ManualLoader` objects.

## JNI contract (expected — main session finalizes against m3-manualmap)

Mirror of `NativeLoader` (`app/src/main/java/com/archbox/NativeLoader.kt`),
plus fake-credential parameters on the exec entry:

```kotlin
// package com.archbox -- library name is a PLACEHOLDER (see checklist)
object ManualLoader {
    init { System.loadLibrary("archmanual") }          // ← finalize

    @JvmStatic external fun execMapped(
        rootfsPath: String,              // host-absolute rootfs dir
        programAbsPathInGuest: String,    // "/bin/true", "/usr/bin/bash"
        args: Array<String>,             // program args WITHOUT argv[0]
        envPairs: Array<String>,         // "KEY=value" strings
        stdinFd: Int,                    // <0 = /dev/null; dup()'d, caller-owned
        stdoutFd: Int,
        stderrFd: Int,
        fakeUid: Int,                    // credentials the guest observes
        fakeGid: Int,
    ): Long                              // pid > 0, or -1 (see lastError)

    @JvmStatic external fun waitGuest(pid: Long): Int   // decoded status or -1
    @JvmStatic external fun killGuest(pid: Long, sig: Int): Int  // 0 ok, -1 err
    @JvmStatic external fun lastError(): Int            // thread-local errno
}
```

Assumed semantics (each mirrors `loader.h`/`NativeLoader` unless noted):

1. `args` excludes argv[0]; the probe passes `arrayOf("-c", "echo ARCHBOX_HELLO; id; uname -a; ls /etc | head -3")` for bash.
2. Fds are `dup()`'d and never consumed; `< 0` means `/dev/null`.
3. `waitGuest` returns the decoded status: exit code 0..255, or `128+signal`.
4. `fakeUid`/`fakeGid` are the guest-observed ids (`getuid` family and anything libc-derived). The probe passes `0/0` and asserts `id` prints `uid=0…`.
5. No `LD_PRELOAD` assumptions: the probe deliberately does **not** set the ld.so probe shim that probe1 sets — a manual mapper bypasses ld.so, so preload handling is mapper-specific.

Reconciliation checklist for the integrator (tick against the finalized
m3-manualmap Kotlin/native side, fix `ManualLoader.kt` + `runMapped()` +
this section together if any answer is “no”):

- [ ] Library name in `System.loadLibrary(...)` matches the built `.so` (stub guesses `"archmanual"`).
- [ ] Parameter names/order/types match exactly (probe calls with **named** arguments, so a rename breaks compilation loudly at the one call site — by design).
- [ ] `waitGuest`/`killGuest`/`lastError` really live on `ManualLoader` (if they stay on `NativeLoader`, move those three call sites instead).
- [ ] Return conventions: pid `>0` on start, `-1` + `lastError()` on failure; `waitGuest` decoded-status convention unchanged.
- [ ] **PTY variant:** does the finalized `ManualLoader` expose one (e.g. `execMappedPty`)? The probe only *detects* `*pty*` method names by reflection and logs `SKIP pty_manual …` either way — PTY-over-manual-map is covered separately. Wire it in only with the finalized signature.

## Runbook (in order)

Work from `E:\linux arm`. USB debugging enabled, “Allow USB debugging”
prompt accepted. One phone attached (or pin it with `adb -s <serial> …`).

### 0. Integrate (once, integrator only)

```powershell
Copy-Item modules\m3-probe2\LoaderProbeManualActivity.kt app\src\debug\java\com\archbox\debugprobe\
# ManualLoader.kt -> app\src\main\java\com\archbox\  ONLY per the stub warning above
# manifest-snippet.xml -> merge the <activity> into app\src\debug\AndroidManifest.xml
```

### 1. Build + install (host)

```powershell
.\gradlew.bat assembleDebug
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

(The full first-install/evidence harness remains `scripts\e2e-install.ps1`;
this probe can also be launched after its step 8 by hand.)

### 2. Rootfs must exist (phone UI, once)

Launch ArchBox and let the rootfs install finish (CHECKLIST M0). Without
it the probe logs `SKIP_NO_ROOTFS` and runs no guest step — that is
“not run”, never a pass.

### 3. Run the probe (host)

```powershell
adb logcat -c
adb shell am start -n com.archbox.app/com.archbox.debugprobe.LoaderProbeManualActivity
Start-Sleep -Seconds 20          # two 15 s watchdogs worst-case; usually <2 s
adb logcat -d -s ARCHBOX_PROBE2:V
```

### 4. Collect file evidence (host) — the reliable channel

OEM logcat buffers can drop app lines (why probe1 writes a file too), so
read the result file, not only logcat:

```powershell
adb shell run-as com.archbox.app cat files/debugprobe/probe-result.txt
adb shell run-as com.archbox.app cat files/debugprobe/guest-stdout.txt
```

`probe-result.txt` is **append-only across runs** (and shared with probe1):
tail it / note the previous length before rerunning so old `OVERALL` lines
are not mistaken for the new run.

## Expected result lines — PASS

From `adb logcat -d -s ARCHBOX_PROBE2:V` and `probe-result.txt`
(`<pid>`, `<n>` are run-dependent; everything else is literal):

```
RESULT manual_true pid=<pid> status=0 timedOut=false waitError=none lastError=0 fakeUid=0 fakeGid=0
GUEST_STDOUT_BEGIN manual_bash chars=<n> shown=<min(n,2000)>
GUEST_STDOUT ARCHBOX_HELLO
GUEST_STDOUT uid=0(root) gid=0(root) groups=0(root)
GUEST_STDOUT Linux <host> … aarch64 …
GUEST_STDOUT <first entry of /etc>
GUEST_STDOUT <second entry of /etc>
GUEST_STDOUT <third entry of /etc>
GUEST_STDOUT_END manual_bash
RESULT manual_bash pid=<pid> status=0 timedOut=false waitError=none lastError=0 fakeUid=0 fakeGid=0 hello=true uid0=true guestOutChars=<n>
SKIP pty_manual …
OVERALL PASS trueOk=true bashOk=true ptyManual=SKIP
```

PASS means all of: `manual_true status=0`; `manual_bash status=0` **and**
`hello=true` **and** `uid0=true` (fake root creds actually observed by the
guest, not just accepted by the API). `ptyManual=SKIP` never blocks PASS —
that step is covered separately.

## Failure signatures (read the result file, match the signature)

| Signature | Meaning | Next step |
|---|---|---|
| `status=159` (128+31, SIGSYS) on either step, guest output empty/partial | **The known pre-manual-map death**: seccomp filter survived into the guest but its SIGSYS handler did not, so an early trapped syscall (ld.so’s `getuid()` in probe1’s path; trap.c note 2026-12-30) killed the process. In this probe it means the mapper still execve/traps somewhere instead of pure manual mapping, or the filter is being installed without a surviving handler | Mapper/trap side (m3-manualmap), not this probe — attach `guest-stdout.txt` + `probe-result.txt` |
| `status=139` (128+11, SIGSEGV) | Mapper crashed loading/running the ELF (bad load bias, relocations, stack setup) | m3-manualmap debugging |
| `FAIL manual_* execMapped pid=-1 lastError=<errno>` | Guest never started (`ENOENT=2` program/rootfs path, `EACCES=13` perms, …) | Check rootfs path/program spelling against the contract |
| `FAIL manual_* execMapped UnsatisfiedLinkError` | `ManualLoader.kt` stub library name ≠ built `.so`, or the lib is not packaged | Fix the `loadLibrary` name/packaging (contract checklist #1) — this is caught and logged, not a crash |
| `WARN … waitGuest still blocked after 15000ms` then `timedOut=true` (status typically `137` = SIGKILL after the watchdog kill) | Guest wedged; watchdog SIGKILLed it so the probe cannot hang | Mapper/guest hang — check `guest-stdout.txt` tail for where it stopped |
| `status=0` but `hello=false` and/or `uid0=false` | Guest ran, but fake creds or `-c` execution did not take effect (`id` shows the app’s real uid, or bash never ran the command string) | Check `fakeUid/fakeGid` plumbing and argv handling in the mapper |
| `SKIP_NO_ROOTFS` + `OVERALL SKIP_NO_ROOTFS` | Step 2 of the runbook not done (or rootfs wiped by uninstall) | Finish first install in the UI, rerun |
| `am start` answered `Permission Denial … not exported` | Manifest snippet not merged into `app/src/debug/AndroidManifest.xml` (Android 16 behaviour — the reason the snippet is `exported=true`, debug-only) | Merge snippet, rebuild, reinstall |

## Evidence files (on device, app-private `files/debugprobe/`)

| File | Contents |
|---|---|
| `probe-result.txt` | Append-only log of every probe line (shared with probe1; `ARCHBOX_PROBE2` lines are this probe’s) |
| `guest-stdout.txt` | Raw guest stdout+stderr of the bash step (single shared fd) — first 2000 chars are mirrored into `probe-result.txt` as `GUEST_STDOUT` lines |
| `guest-true.txt` | Raw output of the `/bin/true` step (only quoted into the result file on failure) |

## Honesty notes

- Staging-time state was verified by reading the tree: the integrated
  probe lives at `app/src/debug/java/com/archbox/debugprobe/LoaderProbeActivity.kt`
  (debug source set, tag `ARCHBOX_PROBE`, result file
  `files/debugprobe/probe-result.txt`), `NativeLoader`/`GuestEnv`/
  `RootfsInstaller.currentRootfsDir()` signatures are as used here, and
  **no `ManualLoader` or `modules/m3-manualmap` existed yet**.
- Therefore every `ManualLoader` signature above is an *assumption to
  reconcile*, not an observed fact. No PASS is claimed for this probe
  until a real run produces the PASS lines above on a device.
