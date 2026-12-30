# m3-proot-runtime — integration (interim proot fallback)

`GuestLauncher` implementation that runs the guest under the bundled **proot**
binary while the manual-map loader (`NativeGuestLauncher` / `libarchloader.so`)
matures. Package `com.archbox.session.proot`, staging sources in
`src/main/java/com/archbox/session/proot/`:

| File | Role |
|---|---|
| `ProotGuestLauncher.kt` | `GuestLauncher` over `ProcessBuilder` exec of `<nativeLibraryDir>/libproot.so`; pid → `Process` + `ProotStreams` registries, reader threads, `/proc`-stat `isAlive`, `killGuest`-first signalling. Also defines `ProotStreams`. |
| `ProotArgsBuilder.kt` | Pure (no Android, no I/O) builder for the proot argv, the default bind set, host→guest cwd translation and guest env rewriting. KDoc carries worked examples. |

No native code in this module. No new dependencies beyond what the app already
has: `com.archbox.session.GuestLauncher` + `GuestSessionManager` (unchanged),
`com.archbox.session.adapter.GuestExecException` (app module, defined in
`NativeGuestLauncher.kt`), `GuestEnv`, and — optionally, see “kill” —
`com.archbox.NativeLoader`.

Status: **staging only, not compiled or device-verified yet.** Items that
could not be confirmed against the bundled proot build are marked
**UNVERIFIED** below with the on-device check that settles them.

## When to choose proot vs manual

| | proot fallback (this module) | manual-map loader (`NativeGuestLauncher`) |
|---|---|---|
| Guest exec | real `execve` under ptrace; **shebang scripts work** (UNVERIFIED on device) | `ld-linux` invoked directly; shebang scripts fail (exit 127) |
| cwd | honoured (`--cwd`, host dir inside rootfs → guest path) | ignored (loader has no chdir) |
| Path translation | proot ptrace rewrites every syscall path; `/proc`, `/dev`, `/sys` bound from host | shim rewrites selected paths; `/proc`/`/sys` stand-in files still maturing |
| Env | `/usr/bin/env KEY=VAL…` + builder env rewrite | verbatim env pairs (XDG exempt verbatim) |
| Cost | ptrace overhead on every syscall — noticeably slower pacman/file-heavy work | near-native once the loader works |
| Maturity | interim fallback, known UX, known limits (below) | intended end state |

Default remains **manual**; proot is the fallback for guests/workloads the
loader cannot yet run (scripts, cwd-sensitive tools, anything needing real
`/dev`/`/proc` binds). Selection is by **which launcher instance is injected**
(and should become the planned settings toggle — see below); never switch
launchers mid-session: a running pid belongs to the instance that started it,
so stop it through that instance first.

## Wiring

```kotlin
val rootfs = File(filesDir, "rootfs")
val nativeLibDir = File(applicationInfo.nativeLibraryDir) // dir holding libproot.so

val launcher = ProotGuestLauncher(
    rootfs = rootfs,
    nativeLibDir = nativeLibDir,
    waylandRuntimeDir = File(filesDir, ".wayland-rt"), // bound to guest /run/user/1000
    onStdout = { pid, chunk -> logBuffer.append(pid, chunk) },   // optional, fresh copy per chunk
    onStderr = { pid, chunk -> logBuffer.append(pid, chunk) },   // optional
    closeStdinOnExec = true, // provisioning via the manager: guest gets stdin EOF at once
    logger = { message -> Log.w("ProotGuestLauncher", it) },
)

val manager = GuestSessionManager(launcher = launcher, guestEnv = guestEnv)

// Provisioning (unchanged manager API — shebangs and bare names OK):
manager.runProvisioningCommands(listOf(listOf("pacman", "-Syu", "--noconfirm")))

// Direct use — note ProotStreams, NOT adapter GuestStreams:
lifecycleScope.launch(Dispatchers.IO) {                 // blocking calls: never main
    val pid = launcher.exec(listOf("/bin/bash", "-l", "-i"), env, cwd = File(rootfs, "home/archbox"))
    launcher.streamsFor(pid)?.stdin?.apply { write("uptime\n".toByteArray()); flush() }
    val exitCode = launcher.waitFor(pid)                // joins readers, closes streams
}
```

`GuestSessionManager` needs **no changes**: it has no streams map (it tracks
only the pid), and this launcher satisfies the same `GuestLauncher` contract.
The only call sites that must change are ones typed against
`NativeGuestLauncher.streamsFor(pid): GuestStreams` — switch them to
`ProotStreams` (plain `java.io` stdin/stdout/stderr). A `GuestStreams` cannot
be constructed from a `Process`: its fields are fd-backed
`GuestPipe*Stream(FileDescriptor)` wrappers (`PipeStreams.kt:142-150`), while
`Process` exposes streams, not owned fds. If shared code truly needs one type,
adapt at that call site by mapping the three plain streams — do not reach for
reflective fd extraction.

## jniLibs packaging (CI-owned)

1. The rootfs-repo CI build (Termux proot + DroidDeck patches) must emit, for
   `arm64-v8a`: **`libproot.so`** (the proot binary itself, named `.so` so the
   dynamic linker treats it as a loadable library for extraction purposes)
   and its loader helper **`libproot-loader.so`** next to it.
2. Drop both into `app/src/main/jniLibs/arm64-v8a/`. `abiFilters` already pins
   `arm64-v8a`, and `packaging.jniLibs.useLegacyPackaging = true` is already
   set in `app/build.gradle.kts` (verified) — with legacy packaging AGP
   extracts `.so` files into `nativeLibraryDir` as real files, which is what
   allows `ProcessBuilder(File(nativeLibraryDir, "libproot.so"))` to exec
   them. Do **not** `System.loadLibrary("proot")` (proot is exec’d, not
   linked) and do not rely on `chmod +x` (files in `nativeLibraryDir` are
   extracted executable under legacy packaging; the launcher deliberately
   never calls `setExecutable` — **UNVERIFIED on device**, first smoke test
   below will catch an `EACCES` from `pb.start()` immediately).
3. At runtime pass `File(applicationInfo.nativeLibraryDir)` as
   `nativeLibDir`. Verify the shipped names/on-device layout with
   `unzip -l app.apk | grep proot` and `ls -l <nativeLibraryDir>`: the exact
   loader filename is build-specific (upstream proot builds variously ship
   `proot-loader`); if CI’s helper lands under a different name, pass it via
   the `loaderPath` constructor param instead of renaming expectations here.

## Loader discovery: PROOT_LOADER / --loader (UNVERIFIED)

- Primary mechanism (expected): proot finds its loader helper **next to the
  binary**. Both files sit in `nativeLibraryDir`, so this should just work.
- The launcher additionally exports `PROOT_LOADER=<nativeLibraryDir>/libproot-loader.so`
  in the proot process environment when that file exists. **UNVERIFIED**
  whether the bundled build honours this variable; harmless if ignored
  (unknown env vars are inherited by the guest, `/usr/bin/env` pairs win on
  collisions — the launcher never sets a guest `KEY=VAL` named `PROOT_LOADER`
  unless the caller’s env already contains one, in which case the argv copy wins).
- `--loader=<path>` is emitted only with `useLoaderArg = true` (default
  false). **UNVERIFIED** whether the bundled build accepts the option at all;
  on a build without it, proot exits with an unknown-option error on *every*
  exec, so leave it off until `proot --help` on device confirms support.

## Command shape, binds and environment

```text
libproot.so --rootfs=<rootfs> --cwd=<guestCwd>
            --bind=/dev --bind=/proc --bind=/sys
            [--bind=<filesDir>/.wayland-rt:/run/user/1000]   (if waylandRuntimeDir set)
            [--bind=<tmpBindHost>:/tmp]                      (only if tmpBindHost set)
            --kill-on-exit                                    (if killOnExit, default true)
            [/usr/bin/env KEY=VAL... <argv...>]
```

Binds (CronyX Guest-mode pattern):

| Bind | Why |
|---|---|
| `--bind=/dev` | Host device nodes (Binder, GPU/render, input) the guest needs for Wayland/EGL. Same-uid app process only — the bind grants no new privilege, but the guest can now open host devices; treat the guest as same-trust as the app. |
| `--bind=/proc` | Host `/proc` (pid visibility, `/proc/self/fd`, etc.). Android hides some entries from app processes — same blocked-file limitations as the research notes (stat/uptime/loadavg family); proot-distro-style fake stand-in files are **not** layered here. |
| `--bind=/sys` | Host `/sys` (device/driver info). Same Android visibility limits as `/proc`. |
| `--bind=<filesDir>/.wayland-rt:/run/user/1000` | Makes the host compositor’s socket dir appear at the guest’s conventional runtime dir. Paired with the `XDG_RUNTIME_DIR` env rewrite to `/run/user/1000` below. (Task sketch had this bind with a “?” — the pairing with the env rewrite is what makes it work; a verbatim host `XDG_RUNTIME_DIR` would point at a path that does not exist in the guest view.) |
| TMPDIR | **No bind by default.** Guest `/tmp` already resolves into the rootfs (`<rootfs>/tmp`) via `--rootfs`; `TMPDIR` is env-rewritten to `/tmp`. Set `tmpBindHost` to explicitly bind any host dir onto guest `/tmp` instead. |

Environment — proot takes no `--env` pairs, so the launcher uses both channels
(dup is intentional; the `/usr/bin/env` copy is applied last and drives the
guest `PATH` lookup):

1. `ProcessBuilder.environment()`: **cleared** (the app process env must not
   leak into the guest), then set to the guest-rewritten env, plus
   `PROOT_LOADER` when the loader file exists.
2. Argv: `/usr/bin/env KEY=VAL … <argv…>`; bare `argv[0]` (e.g. `pacman`) is
   resolved by the guest `env` against the guest `PATH`. The launcher
   pre-checks `<rootfs>/usr/bin/env` exists and throws `GuestExecException`
   otherwise. (`ProcessBuilder.redirectErrorStream(false)` keeps guest
   stdout/stderr as separate pipes.)

What `ProotArgsBuilder.rewriteEnvForGuest` does to a `GuestEnv.build()` map:

| Key | Guest value | Rule |
|---|---|---|
| `HOME` | `/home/archbox` | rootfs-strip (host `<rootfs>/home/archbox` → guest) |
| `TMPDIR` | `/tmp` | rootfs-strip |
| `ARCHBOX_ROOT` | `/` | rootfs-strip (exact root match) — guest scripts must not expect the host rootfs path in proot mode |
| `PATH` | unchanged | guest paths already; segments not under the rootfs pass through |
| `XDG_RUNTIME_DIR` | `/run/user/1000` | rewritten only when it equals the configured `waylandRuntimeDir`; otherwise verbatim (launcher logs a warning) — the manual-loader “verbatim host path” exemption does not survive proot unless you also bind that exact host path |
| `WAYLAND_DISPLAY`, `LANG`, `DISPLAY` | unchanged | names/constants, not host paths |
| `LD_PRELOAD` | verbatim (warned) | proot mode should pass **no shim** — drop `shimPath` from `GuestEnv` when wiring proot (`guestEnv.copy(shimPath = null)`); a host `.so` outside rootfs/binds cannot load in the guest |

cwd: the manager passes a host `File`; proot mode translates a host path
*inside* the rootfs to the guest `--cwd` (`File(rootfs, "home/archbox")` →
`--cwd=/home/archbox`); `null` → `--cwd=/`; a host path outside the rootfs
throws `IllegalArgumentException` before spawn. (Contrast: the manual adapter
logs and ignores cwd.)

## Lifecycle semantics worth knowing

- **Pid identity.** The returned pid is the host pid of the **proot tracer**,
  not the guest pid. `GuestSessionManager` only ever compares/polls/reaps
  the pid it was handed, so this is transparent to it — but logs, `ps`, and
  any external tooling must not mistake it for the guest’s pid. Grandchildren
  are traced by proot (ptrace follows forks) but have no launcher-visible pid.
- **Pid discovery.** `java.lang.Process` has no portable public pid accessor
  on Android, so after `pb.start()` the launcher tries reflective `pid()`,
  then scans `/proc` for the youngest direct child whose exe/cmdline is
  `libproot.so` (the path expected to work under hidden-API rules), then a
  reflective `pid` field. If all fail, the just-started proot is destroyed
  and `GuestExecException` thrown — never a guest we cannot signal/reap.
  Concurrent `exec` calls can race the `/proc` scan; the manager serialises
  execs, direct callers should too.
- **kill.** `kill(pid, sig)` signals the proot pid, primarily via
  `NativeLoader.killGuest(pid, sig)` if `libarchloader.so` is present — plain
  same-uid `kill(2)`, no proot cooperation needed. Fallbacks, in order:
  injected `killGuestFn`, `android.system.Os.kill`, then
  `Process.destroy()`/`destroyForcibly()` for SIGTERM/SIGKILL on tracked pids
  (`Process` cannot deliver other signals). So a proot-only APK without
  `libarchloader.so` still satisfies the manager’s TERM→KILL escalation.
- **--kill-on-exit.** proot kills its tracee when proot exits (default on
  here, upstream proot-distro also uses it), so SIGKILL on the proot pid
  does not leave a detached, still-translated guest running. Without it a
  killed tracer can orphan the tracee. Grandchildren may still survive —
  there is no process-group kill.
- **isAlive.** `/proc/<pid>/stat` state is authoritative (`Z`/`X` = dead),
  same lesson as `NativeGuestLauncher`: a zombie answers `kill(pid, 0)`.
- **waitFor.** `Process.waitFor()` on the proot process; proot propagates
  the tracee’s exit status. Normal exit → 0..255; signal death is expected
  as 128+signal under Android libcore (143/137) — **UNVERIFIED** for the
  bundled build; verify with a sleeper + `manager.stop()`. Because proot
  exec success is not confirmed synchronously, a missing guest program
  shows up here as `/usr/bin/env`’s 127, not as an `exec` exception.
- **stdin.** Same provisioning rule as the manual adapter: with
  `closeStdinOnExec = true` the guest reads EOF immediately; otherwise the
  caller feeds `streamsFor(pid).stdin` and must close it.

## Error mapping

| Situation | Surface |
|---|---|
| `libproot.so` missing in `nativeLibraryDir` | `exec` throws `GuestExecException(-1)` before spawn |
| Guest `/usr/bin/env` missing, bad cwd (outside rootfs), bad argv/env | `exec` throws (`GuestExecException(-1)` / `IllegalArgumentException`) before spawn |
| `pb.start()` fails (EACCES/noexec, ENOENT race) | `GuestExecException(-1, cause=IOException)` — Java exposes no errno |
| Pid undiscoverable after spawn | child destroyed+reaped (bounded), `GuestExecException(-1)` |
| Loader helper missing/misnamed | warning logged; guest fails inside proot → non-zero `waitFor` |
| Guest program missing / not executable | `waitFor` returns 127 (env) — **not** an exec exception |
| Killed by signal | `waitFor` returns 128+signal (expected; UNVERIFIED) |
| `waitFor` unknown/already-reaped pid | `IllegalStateException`, mirroring the manual adapter’s ECHILD path |
| `kill` to a dead pid | `false`, quiet (ESRCH race) |

## Limitations (inherited from proot / Android, not fixable here)

- **ptrace overhead.** Every guest syscall is intercepted and path-translated;
  expect pacman transactions and file-heavy builds to run markedly slower
  than on a real chroot/manual loader. Fine for fallback/interactive use.
- **`/proc`, `/sys` fakes.** Binding the host dirs inherits Android’s
  visibility restrictions (the same stat/uptime/loadavg/vmstat family the
  research report flags); `ps`/`top`/`uptime` inside the guest will be
  partial or host-flavoured. No proot-distro-style stand-in files are
  layered by this module.
- **No namespaces/isolation.** Translation is ptrace path rewriting in the
  same uid; binds intentionally expose host `/dev`, `/proc`, `/sys` and the
  Wayland socket dir to the guest.
- **Signals/process groups.** Only the proot pid is signalled; guest
  grandchildren and foreground/background job control under pipes (no PTY —
  same pipes-mode caveat as the manual adapter; interactive terminals
  belong to the PTY launcher) are out of scope.
- **Seccomp/Hidden-API fragility.** Android’s seccomp filter and hidden-API
  enforcement may differ across OS builds (pid reflection is the known
  pinch point; the `/proc` scan is the fallback). **UNVERIFIED** per-device.
- **Pid reuse** races are theoretical here (manager queries only pids it
  just started and reaps promptly), same as the manual adapter.

## Planned toggle: ARCHBOX_RUNTIME=proot|manual

Not wired yet (settings later). Intended shape, at the one place the
`GuestLauncher` instance is constructed:

```kotlin
val launcher: GuestLauncher = when (settings.getString("ARCHBOX_RUNTIME", "manual")) {
    "proot" -> ProotGuestLauncher(rootfs, nativeLibDir, waylandRuntimeDir = File(filesDir, ".wayland-rt"))
    else -> NativeGuestLauncher(rootfs, /* ... */)
}
```

Construction-time only: changing the setting must not retroactively move a
running session; stop the tracked pid through the old launcher first
(the manager already retains that pid — call `stop()` before rebuilding).

## Integration checklist

1. Copy `src/main/java/com/archbox/session/proot/` into the app module
   (package path as-is). Requires app-side `GuestLauncher`,
   `GuestExecException`, `GuestEnv` already present; `NativeLoader` only for
   the preferred kill path (fallbacks cover its absence).
2. Ship `libproot.so` + loader helper in `app/src/main/jniLibs/arm64-v8a/`
   from CI (confirm exact loader filename from the artifact listing).
3. Construct with `File(applicationInfo.nativeLibraryDir)`; for proot mode
   use `guestEnv.copy(shimPath = null)` and a `waylandRuntimeDir` matching
   the env’s `XDG_RUNTIME_DIR` if you want the `/run/user/1000` rewrite.
4. Point existing `streamsFor` call sites at `ProotStreams`.
5. On-device smoke test (records the UNVERIFIED items):
   - `listOf("/bin/true")` → `waitFor` 0; `listOf("false")` → 1;
     missing program → 127; a `#!/bin/sh` guest script → runs.
   - `proot --help`/`--version` equivalents via exec: confirm
     `--kill-on-exit` (and `--loader`) support in the bundled build.
   - Sleeper + `manager.stop()` → SIGTERM path 143, SIGTERM-ignoring
     sleeper → 137 after grace; `isAlive` flips false before reap.
   - Guest `pwd` equals the translated `--cwd`; `echo $HOME` → `/home/archbox`;
     `ls -l $XDG_RUNTIME_DIR` shows the host `wayland-0` socket.
   - Desktop launch under proot: Wayland socket reachable via
     `/run/user/1000/wayland-0`.
