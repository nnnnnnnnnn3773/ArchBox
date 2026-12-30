# m2-terminal-main — staging manifest

Staging only: nothing in `app/` was touched and gradle was **not** run.
The integrating session copies the one file below over the integrated
`MainActivity` after resolving the blocker in §3.

## 1. Deliverable

| Staging file | Integrate as |
|---|---|
| `src/main/java/com/archbox/app/MainActivity.kt` (package `com.archbox.app`, full replacement file) | `app/src/main/java/com/archbox/app/MainActivity.kt` |
| `MANIFEST.md` (this file, module root) | not integrated; reference only |

No manifest, build-file, or dependency changes are expected: every API
used (`host.startState`/`collectAsStateWithLifecycle`, `TerminalHost`,
`TerminalSessionFactory`, `GuestEnv`, `RootfsInstaller`, `GuestArgvBuilder`,
`kotlinx.coroutines`) already exists in the integrated app source. The
integrator should still confirm that when applying the copy.

## 2. Behaviour of the patched MainActivity

- Collects `host.startState` at the `setContent` root (above
  `MainActivityHost`/`ArchBoxApp`) and, in
  `LaunchedEffect(startState.rootfsInstalled)`, starts **one** guest
  `TermSession` when `rootfsInstalled` flips to `true`. Resolution +
  start run inside `withContext(Dispatchers.IO)`; failures are logged
  under tag `ArchBoxTerm` and leave the session `null`.
- Rootfs: `RootfsInstaller(filesDir).currentRootfsDir()` (see §4 for the
  exact real signature). Missing rootfs or missing
  `<rootfs>/usr/bin/bash` → log + placeholder fallback.
- Program: `"/usr/bin/bash"` with args `listOf("-l")` (merged-usr;
  assumption — callers with different login-shell needs edit the one
  constant). Guest exec is bound through the factory seam
  `TerminalSessionFactory(GuestShellPtyLauncher(rootfs))` (see §3).
- Env: `GuestEnv(rootfs, waylandRuntimeDir = File(filesDir, ".wayland-rt")).build()`
  passed as the seam's `Map<String,String>` (TermSession converts to
  `KEY=value` arrays internally and merges TERM/PATH/HOME defaults
  underneath). cwd: `<rootfs>/home/archbox` (mkdirs'd on IO first).
  Initial winsize 80×24 (`cols = 80, rows = 24` on the seam).
- Session state: `remember` at the `setContent` root (not inside the
  slot — tab switches dispose the slot, not this). The activity also
  keeps a `@Volatile` mirror ref, set on successful start.
- Slot: `terminalContent` passed to `MainActivityHost` renders
  `TerminalHost(session, onClear, owned = false)` when a session
  exists, else `TerminalPlaceholderContent()` (missing rootfs, start
  in flight, or start failed).
- `onClearTerminal`: documented no-op lambda (same instance to
  `MainActivityHost` and `TerminalHost`). `TermSession` has no
  `clear()` upstream (m1-terminal-wire README §2) — only
  `sendInput`/`sendBytes`/`resize`/`signal`/`close`.
- `onDestroy`: if `!isChangingConfigurations`, `host.close()` (retained
  verbatim) plus `session.close()` for the stored ref on a daemon
  thread (close blocks up to ~1.6 s; never inline on main). The app
  manifest declares `configChanges="orientation|screenSize|keyboardHidden"`
  for `MainActivity`, so rotation does not destroy/recreate it.

## 3. ⚠ Load-bearing integration blocker: native `forkExecGuestOnPty` is unreachable through current `TermSession`

The brief asked for the session to start "via factory seam using
`GuestPtyLauncher.forkExecGuestOnPty(...)`". Against the integrated
sources that direct call is **impossible without changing
`TermSession` upstream**, verified:

- Native seam (object `com.archbox.terminal.GuestPtyLauncher`):
  `external fun forkExecGuestOnPty(masterFd: Int, slaveName: String, rootfsPath: String, guestProgramAbsPath: String, args: Array<String>, env: Array<String>, cwdHostPath: String): Int`.
- `com.archbox.terminal.TermSession(command: List<String>, env: Map<String,String> = emptyMap(), cwd: String, rows: Int = 24, cols: Int = 80, var onExit: ((exitCode: Int) -> Unit)? = null)`:
  no constructor/parameter accepts `masterFd`/`slaveName`/pid or a
  launcher lambda; `init` itself calls `NativePty.createPty()` then
  `NativePty.forkExecOnPty(...)` and exposes `pid`/`masterFd` as
  outputs only (`TerminalSessionFactory.kt` KDoc documents the same
  correction).
- Factory seam `com.archbox.terminal.host.GuestPtyLauncher.prepare(env, cols, rows, cwd): GuestShellSpec`
  runs **before** `createPty()`, so no fd exists to pass to
  `forkExecGuestOnPty` at prepare time either. Calling it from
  `MainActivity` with a hand-made PTY would fork a guest that no
  `TermSession` (hence no `TerminalHost`) can drive.

**Decision taken in this staging file (integrator: accept or fix
upstream first):** the adapter's `prepare()` returns
`GuestShellSpec(command = GuestArgvBuilder.build(rootfsPath,
"/usr/bin/bash", args, env, cwdHostPath).argv, env, cwd)`. That argv
(`[<rootfs>/lib/ld-linux-aarch64.so.1, --library-path,
<rootfs>/usr/lib:<rootfs>/lib, <rootfs>/usr/bin/bash, -l]`) is exactly
what `pty_guest.c` builds inside `forkExecGuestOnPty`; `TermSession`
execs it via `NativePty.forkExecOnPty`, so the guest bash still runs
under the guest ld-linux with rootfs-prefixed paths. The only loss vs
the native entry is the weak-symbol `guestTrapInstall()` hook, which
is unreachable through `TermSession` today regardless. If upstream
adds a launcher-lambda `TermSession` constructor, swap only the
`prepare()` body (single place, called out in the file's KDoc).

## 4. Verified real signatures (quoted in the staging file's comments)

- `RootfsInstaller(filesDir: File, ...)`; `archrootDir get() = File(filesDir, ROOTFS_DIR_NAME)`, `ROOTFS_DIR_NAME = "archroot"`;
  `fun currentRootfsDir(): File?` — **instance method, no archroot
  argument** (the brief's `currentRootfsDir(filesDir/archroot)` does
  not exist; the constructor's `filesDir` is the app files dir and
  `archroot/` + `current` marker → `gen-<n>` is derived inside).
- `GuestEnv(rootfs: File, waylandRuntimeDir: File, homeInsideGuest = "/home/archbox", ...)`; `fun build(): Map<String, String>`;
  `fun homeOnHost(): File`.
- `ShellLauncher.startShell(env, cols, rows, cwd): TermSession`
  (cols **before** rows) vs `TermSession(..., rows = 24, cols = 80, ...)`
  — factory maps by named arguments; staging passes named args.
- `TerminalSessionFactory(guestPtyLauncher: GuestPtyLauncher? = null, defaultCommand = listOf("/bin/sh", "-l"), onExit = null)`.
- `GuestShellSpec(command, env, cwd, onExit = null)`; host
  `GuestPtyLauncher.prepare(env, cols, rows, cwd): GuestShellSpec`.
- Native `forkExecGuestOnPty(...)` — full signature in §3 / file KDoc.
- `GuestArgvBuilder.build(rootfsPath: String, guestProgramAbsPath: String, args: List<String> = emptyList(), env: Map<String, String> = emptyMap(), cwdHostPath: String = ""): GuestExecSpec` with `spec.argv: List<String>`.
- `NativePty.createPty(): Array<Any>?`; `NativePty.forkExecOnPty(masterFd, slaveName, argv: Array<String>, env: Array<String>, cwd): Int` (what TermSession uses).
- `TermSession.close()` blocks ≤ ~1.6 s; prefer off-main (class KDoc).
  No `clear()` method exists.
- `MainActivityHost(host, ..., onClearTerminal: () -> Unit = {}, terminalContent: @Composable () -> Unit = { TerminalPlaceholderContent() }, ...)` — staging passes both named.
- `TerminalHost(session: TermSession?, onClear: () -> Unit, modifier = Modifier, owned: Boolean = false, extraKeysEnabled: Boolean = true)`.
- `TerminalPlaceholderContent(modifier: Modifier = Modifier)`.
- `host.startState: StateFlow<StartUiState>`, `StartUiState.rootfsInstalled: Boolean`.

## 5. Diff summary vs current integrated `MainActivity.kt` (32 lines)

Verified read-only with `git diff --no-index --stat` against the
integrated file: 1 file changed, 241 insertions(+), 4 deletions(-).

Unchanged: package/class, `host by lazy { createArchBoxHost(applicationContext) }`,
`enableEdgeToEdge()`, `ArchBoxTheme { ... }`, and `onDestroy`'s
`if (!isChangingConfigurations) host.close()` guard.

Changed/added:

1. **Imports**: Log, Compose runtime (`LaunchedEffect`, `remember`,
   `mutableStateOf`, delegates), `collectAsStateWithLifecycle`,
   `RootfsInstaller`, `GuestEnv`, `TerminalPlaceholderContent`,
   `GuestArgvBuilder`, `TermSession`, host factory/host/spec types,
   `java.io.File`, coroutines (`Dispatchers`, `withContext`,
   `CancellationException`).
2. **New activity field**: `@Volatile terminalSessionRef` (onDestroy
   mirror of the Compose session state).
3. **`setContent` body**: was only `MainActivityHost(host = host)`.
   Now, above `MainActivityHost`: collect `startState`; `remember`ed
   `terminalSession` state; no-op `onClearTerminal` lambda;
   `LaunchedEffect(rootfsInstalled)` doing the one-shot IO start
   (`startGuestShell(filesDir)`), storing session + ref, logging
   failures under `ArchBoxTerm` and keeping the placeholder on any
   throwable (except rethrown cancellation).
4. **`MainActivityHost(...)` call**: additionally passes
   `onClearTerminal` and `terminalContent` =
   `TerminalHost(session, onClear, owned = false)` if a session
   exists, else `TerminalPlaceholderContent()`.
5. **`onDestroy`**: inside the existing
   `!isChangingConfigurations` guard, after `host.close()` — take and
   clear `terminalSessionRef`, close it on a daemon thread
   (`archpty-main-close-<pid>`).
6. **New file-private helpers/constants**: `TAG = "ArchBoxTerm"`,
   `GUEST_PROGRAM_ABS_PATH = "/usr/bin/bash"`, login args, 80×24,
   `.wayland-rt`; `startGuestShell(filesDir)` (rootfs resolution,
   bash existence check, `GuestEnv`, cwd, factory `startShell` on
   the caller-supplied IO dispatcher); `GuestShellPtyLauncher(rootfs)`
   adapter implementing host `GuestPtyLauncher.prepare` via
   `GuestArgvBuilder` argv (see §3).

## 6. Limitations / assumptions for the integrator

- Failed start is **not retried** until the activity is recreated or
  `rootfsInstalled` flips false→true again (one-shot by design); the
  placeholder + logcat (`ArchBoxTerm`) are the signals.
- Reinstalling a newer rootfs generation while the shell runs does
  not restart the session (key is the Boolean, and a live session is
  never replaced) — restart-to-upgrade semantics.
- Guest cwd/HOME are host paths (`<rootfs>/home/archbox`) as
  specified; without a namespace layer the guest shell sees host
  paths (documented in `GuestPtyLauncher` KDoc).
- `.wayland-rt` directory is **not** created here (`GuestEnv` is a
  pure builder; the compositor/runtime owner must provide it) —
  `XDG_RUNTIME_DIR` is still exported verbatim per `GuestEnv`.
- Bash args assumed `["-l"]` (login shell, matching the factory
  default shell convention); change `GUEST_PROGRAM_ARGS` if unwanted.
