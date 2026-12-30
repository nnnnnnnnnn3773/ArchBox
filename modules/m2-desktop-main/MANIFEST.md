# m2-desktop-main — staging manifest

Staging only. Nothing under `app/` was touched, no Gradle run, nothing on `D:\`.
The integrating (main) session copies `MainActivity.kt` over
`app/src/main/java/com/archbox/app/MainActivity.kt` (same package
`com.archbox.app`, same `host` lazy + `onDestroy` behaviour as the current file).

## Files delivered

| File | What |
| --- | --- |
| `MainActivity.kt` | Full patched `MainActivity` (see wiring table below). |
| `MANIFEST.md` | This file: API mapping, missing-helper list, integration warnings. |

## Sources read (integrated tree, as instructed)

- `desktop/DesktopHost.kt` — `DesktopHost` composable, `onSessionReady`, `registerKeyForwarding` overloads, `DesktopEvdevKeys`.
- `desktop/GuestDesktopStarter.kt` — `env()`, `runtimeDir()`, `primaryCommand()` (`dbus-launch --exit-with-session labwc`), weston fallback descriptor.
- `shell/DesktopScreen.kt` — toolbar callbacks `onKeyboardClick/onClipboardClick/onFullscreenClick/onKillClick`, `surfaceContent` slot.
- `session/adapter/NativeGuestLauncher.kt` — pipes-mode `GuestLauncher.exec(argv, env, cwd)`; rootfs is a **constructor** argument, there is no `exec(program=, args=, envPairs=)` overload.
- `session/GuestEnv.kt` — `GuestEnv(rootfs, waylandRuntimeDir, …).build()`.
- `host/MainActivityHost.kt` — params `desktopSurfaceContent`, `onDesktopKeyboardClick`, `onDesktopClipboardClick`, `onDesktopFullscreenClick`, `onDesktopKillClick`.
- Supporting reads: current `app/MainActivity.kt`; `wayland/WaylandSession.java` (`onUserToggledKeyboard()`, `onResume()` → clipboard), `wayland/WaylandClipboardSync.java` (no `refreshNow`), `wayland/WaylandTextInput.java`, `NativeLoader.kt`, `host/ArchBoxHost.kt` (`RootfsDetector`), `installer/RootfsInstaller.kt` (layout + `ROOTFS_DIR_NAME`), `app/build.gradle.kts` + `gradle/libs.versions.toml` (deps).

## Wiring in the delivered file

| Slot / callback | Implementation | Evidence |
| --- | --- | --- |
| `desktopSurfaceContent` | `DesktopHost(activity = activity /* captured `this@MainActivity` */, sessionStarter = { env -> startGuestDesktop(env) }, autoRegisterKeyboard = false, onSessionReady = { desktopSession = it })` | `DesktopHost(activity: ComponentActivity, sessionStarter: (Map<String,String>) -> Unit, …, autoRegisterKeyboard, …, onSessionReady)` — DesktopHost.kt:82-98 |
| guest desktop start | IO (`lifecycleScope.launch(Dispatchers.IO)`): resolve rootfs → build/reuse `NativeGuestLauncher(rootfs)` → `exec(argv=["/usr/bin/dbus-launch","--exit-with-session","labwc"], env=merged, cwd=null)` → store pid, log pid. Rootfs missing/unresolvable or `GuestExecException` → log + return. | NativeGuestLauncher.kt:63-103 (ctors), :142 (exec); starter is UI-thread-called, exec blocks (KDoc :50-53) |
| env merge | `GuestEnv(display=null).build() + envFromDesktopHost + GuestDesktopStarter.env(filesDir)` (last wins: `WAYLAND_DISPLAY=wayland-0`, `XDG_RUNTIME_DIR=<filesDir>/.wayland-rt`) | GuestEnv.kt:46-61; GuestDesktopStarter.kt:81-88 (DesktopHost already passes exactly this map, DesktopHost.kt:182 — recompute is idempotent and makes ordering explicit) |
| rootfs resolution | `RootfsDetector.detect(File(filesDir, RootfsInstaller.ROOTFS_DIR_NAME), includeSize=false).rootfsDir` — i.e. `archroot/gen-<current>/`, **not** `archroot/` itself | RootfsInstaller.kt:227-235 layout; ArchBoxHost.kt:240-264 resolve rules; `detect(..., includeSize)` at :175-191 |
| Keys toolbar | `desktopSession?.onUserToggledKeyboard()` (session stored from `onSessionReady`); null → logged no-op | WaylandSession.java:325-327 → WaylandTextInput.java:82-87; DesktopHost KDoc anticipates this exact use (DesktopHost.kt:77-79) |
| Paste toolbar | `desktopSession?.onResume()` (= `WaylandClipboardSync.refresh()` internally); null → logged no-op | WaylandSession.java:317-319; WaylandClipboardSync.java:51-58. **No `refreshNow` exists** (see missing list). |
| Full toolbar | Toggle `WindowInsetsControllerCompat` hide/show of `Type.systemBars()` (transient-by-swipe behaviour), via `WindowCompat.getInsetsController(window, decorView)` | Deps verified: `androidx.core:core-ktx 1.13.1` in `gradle/libs.versions.toml:8,16` + `app/build.gradle.kts:74` — available, so no TODO stub needed |
| Kill toolbar | `NativeLoader.killGuest(desktopPid.toLong(), SIGTERM=15)`; pid from `AtomicInteger` stored at exec; rc==0 clears pid; failures logged with `lastError()` | NativeLoader.kt:26; NativeGuestLauncher.kt:255-272 shows the same call/errno pattern |
| Key forwarding | `registerKeyForwarding(this) { desktopSession }` in `onCreate` **before** `setContent`; handle closed in `onDestroy`. `DesktopHost(autoRegisterKeyboard=false)` so it never double-registers. | DesktopHost.kt:470-509 (two overloads); single-registration `require` at :476-479; auto-path at :134-147 |
| Everything else | Unchanged: `host` lazy, `enableEdgeToEdge()`, `ArchBoxTheme { MainActivityHost(host = host, …) }`, `onDestroy` host-close semantics, all other `MainActivityHost` params left at their defaults | Current `app/MainActivity.kt:15-31`; MainActivityHost.kt:66-87 |

Non-obvious choices, deliberately:

1. **`display = null` in `GuestEnv`.** `GuestEnv` defaults `DISPLAY=":0"`, but
   `GuestDesktopStarter` deliberately exports no `DISPLAY` until
   `xwayland-satellite` exists (GuestDesktopStarter.kt:41-51). Merging a dead
   `DISPLAY=:0` would mislead X11 clients. Flagged here in case the main
   session disagrees.
2. **Manual key registration instead of the `DesktopHost` default.** The spec
   asked for an explicit `registerKeyForwarding` call in `onCreate`; the API
   supports it (provider lambda over the `onSessionReady` session), but only
   with `autoRegisterKeyboard = false` on the composable — otherwise the
   second registration throws via `require()`. Main session must keep exactly
   one of the two paths (see warning below).
3. **Pipes drained via log callbacks + `closeStdinOnExec = true`.** With no
   `onStdout/onStderr` reader threads, a chatty guest can block on a full
   pipe nobody drains (NativeGuestLauncher.kt:43-48).
4. **Duplicate-start guard** (`AtomicBoolean` in-flight + live-pid check):
   `DesktopHost` only calls the starter on fresh attach, but two rapid
   fresh attaches must not put two `labwc` processes on `wayland-0`.

## ⚠ Integration warnings for the main session

1. **Copy as-is or adapt the key path — never both.** Either (a) keep the
   delivered file unchanged (`autoRegisterKeyboard = false` + manual
   registration), or (b) delete the manual registration/handle and use the
   `DesktopHost` default (`autoRegisterKeyboard = true`, i.e. drop the
   argument). Mixing them crashes on first composition.
2. **Guest binary prerequisites:** `/usr/bin/dbus-launch` and `labwc` must
   exist in the rootfs; otherwise exec fails with `GuestExecException`
   (ENOENT) which is logged, and the desktop surface stays black. The weston
   fallback (`GuestDesktopStarter.fallbackCommand()`) is **not** wired —
   detecting "labwc exited immediately" needs a `waitFor`/exit watch that
   the pid-only `exec` contract does not provide (see TODO 4).
3. **Kill is SIGTERM-only, per spec.** It signals the `dbus-launch` pid; it
   does not reap (`waitFor`), close launcher streams, end the host Wayland
   session (`session.end()`), or kill a process group. With
   `--exit-with-session`, `dbus-launch` exiting should take `labwc` with it,
   but the main session should verify no orphan `labwc` survives Kill and
   decide the full teardown sequence (TODO 3).

## Missing / optional helpers — explicit list

Nothing below blocks integration of the delivered file; each item states
whether the delivered code already works around it.

1. **`DesktopHost` keyboard helper — absent, worked around (not a TODO).**
   There is no `showKeyboard()/toggleKeyboard()` on `DesktopHost`. The
   intended hook already exists indirectly: `onSessionReady` publishes the
   `WaylandSession`, whose `onUserToggledKeyboard()` is used. *Optional
   nicety for the desktop module:* a documented `WaylandSession` passthrough
   is already public, so adding a `DesktopHost`-level helper is cosmetic.
2. **`WaylandClipboardSync.refreshNow()` — does not exist, worked around.**
   Real API is `refresh()` (WaylandClipboardSync.java:51), private-instance
   inside `WaylandSession` (no getter, field at WaylandSession.java:100).
   Delivered code calls the public equivalent `WaylandSession.onResume()`.
   *Optional:* add `WaylandSession.refreshClipboardNow() { clipboard?.refresh() }`
   (and/or a `refreshNow()` alias) if the main session wants the toolbar
   code to read literally. Not required for correctness.
3. **Kill teardown sequence — missing by spec, TODO for main session.**
   Decide and implement: SIGTERM → bounded wait/reap on IO
   (`launcher.waitFor(pid)` or manager stop) → `launcher.closeStreams(pid)`
   → `desktopSession?.end()` → clear stored session/pid. Also decide
   process-group signalling if `dbus-launch` can outlive/orphan `labwc`.
   Delivered code intentionally does only `killGuest(SIGTERM)` + logging.
4. **Guest-exit detection / weston fallback — missing, TODO if desired.**
   `DesktopHost` offers `onFirstFrame`/`onFirstFrameTimeout` (unused here,
   defaults are no-ops) and `GuestDesktopStarter.fallbackCommand()` exists,
   but nothing watches the guest pid's exit. If labwc fails fast, the
   surface is black with only a log line. Optional: pass an
   `onFirstFrameTimeout` logger and/or a pid-exit watcher that retries
   with the weston argv.
5. **Tab-aware fullscreen exit — missing, TODO if desired.**
   Immersive hiding is activity-wide and the toggle flag survives tab
   switches (transient swipe reveals bars; tapping Full again restores).
   `DesktopScreen`/`MainActivityHost` expose no "left desktop tab" event to
   auto-exit immersive. Add one at shell level if that UX matters.
6. **`RootfsDetector.resolveRootfsDir()` is private** (ArchBoxHost.kt:240) —
   delivered code uses public `detect(candidate, includeSize=false)`.
   *Optional:* expose a public `resolveRootfsDir(candidate): File?` in the
   host module if other callers need the same cheap resolution.
7. **`ArchBoxHost.startState.rootfsDir` is never populated** —
   `refreshRootfs()` only writes installed/size/version
   (ArchBoxHost.kt:558-570), so it cannot be the single source for the
   launcher rootfs. Delivered code bypasses it via `RootfsDetector`.
   *Optional:* populate `rootfsDir` in `refreshRootfs()` and read it here
   later; do not change the delivered file to depend on it as-is.

## Verification performed (no Gradle, per instructions)

- Every referenced symbol checked against the integrated sources above
  (signatures, parameter names/order, nullability): `DesktopHost`,
  `registerKeyForwarding` (both overloads), `GuestDesktopStarter.env/runtimeDir`,
  `GuestEnv(...).build()`, `NativeGuestLauncher(File, onStdout, onStderr,
  closeStdinOnExec, logger)` + `exec(argv, env, cwd)` + `isAlive`,
  `RootfsDetector.detect`, `RootfsInstaller.ROOTFS_DIR_NAME`,
  `WaylandSession.onUserToggledKeyboard/onResume`, `NativeLoader.killGuest/lastError`,
  `MainActivityHost` desktop params.
- Confirmed absences by search: no `refreshNow`, no `DesktopHost`-level
  keyboard/clipboard helper, no `exec(program=, args=, envPairs=)` overload.
- Confirmed deps for `WindowInsetsControllerCompat` (`core-ktx 1.13.1`),
  `lifecycleScope` (`lifecycle-runtime-ktx 2.8.4`), coroutines (`1.10.2`).
- **Not compiled** (explicit instruction: do not run Gradle). First main-session
  build may surface minor issues (e.g. platform-type `window` nullability
  warnings); logic/threading reviewed manually as above.
