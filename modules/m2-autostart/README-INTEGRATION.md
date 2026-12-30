# m2-autostart — integration (staging, not yet wired)

Auto-start policy for the guest shell, staged on top of the integrated
`com.archbox.host.ArchBoxHost` (m1-host, already copied into `app/`).
Package `com.archbox.host`. **No new dependencies** and no new Android
surface in the host: it decides *when* a shell should start, the main
session decides *how* (PTY `TermSession` via
`com.archbox.terminal.host.ShellLauncher`, or `GuestSessionManager` via
`GuestLauncher`). The host never references `TermSession` — that is why
there is deliberately **no** `ensureShellStarted(onStarted: (TermSession) -> Unit)`:
the session object belongs to the terminal wiring, so starts are delegated
to a registered `suspend` callback instead (see §3).

This folder is staging only: nothing here is compiled until the main
session copies `ArchBoxHost.kt` over
`app/src/main/java/com/archbox/host/ArchBoxHost.kt` and applies the two
snippets in §4–§5 to `MainActivityHost.kt`. No `gradle` was run for this
staging drop.

## 1. Files

| File | Contents |
|---|---|
| `ArchBoxHost.kt` | Full patched copy of the integrated host. Everything new is marked `// M2-AUTOSTART`. |
| `README-INTEGRATION.md` | This file. |

## 2. What changed vs the integrated `ArchBoxHost.kt`

All changes are additive; no existing behavior, signature, or flow changes
except the three marked touch-points (`refreshRootfs`, `close`, constructor).

| Region | Change |
|---|---|
| Imports | `MutableSharedFlow` / `SharedFlow` / `asSharedFlow` (already on the classpath via coroutines). |
| New top-level types | `sealed interface AutoStartEvent` with `StartShellRequested(generation, generationKey)`; `AutoStartStore` persistence seam; `SharedPrefsAutoStartStore` (`archbox_autostart` prefs file, key prefix `shell_autostart_done_for_gen_`). Mirrors the existing `ArchBoxSettingsStore` pattern — the host itself stays Android-free apart from the pre-existing settings-store deps. |
| Constructor | New trailing parameter `autoStartStore: AutoStartStore? = null` (default keeps every existing call site compiling; `null` = in-memory claim only). |
| New state/callbacks | `autoStartEvents: SharedFlow<AutoStartEvent>` (`replay = 1`, `extraBufferCapacity = 1`); `@Volatile var shellStarter: (suspend () -> Unit)?`; `@Volatile var shellStopper: (suspend () -> Unit)?`; `isShellStarted`. Claim state guarded by a private lock, same style as the existing speed/install locks. |
| `refreshRootfs()` | After republishing `startState`, calls `maybeEmitAutoStartRequested(detection)`: when `rootfsInstalled=true`, no start is claimed, the event was not already emitted for this generation, and the persisted done-flag is not set, it emits `StartShellRequested` **once per generation per host instance**. Also covers the post-install path (`onEngineInstallerState(Ready)` → `refreshRootfsAsync()`), so a freshly installed rootfs auto-starts without a tab switch. Emission does **not** claim the start. |
| New API | `suspend ensureShellStarted(): Boolean` (the single idempotent claim point, §3); `onShellExited()` (any-thread exit notification, resets the claim); `suspend stopShell(): Boolean` (resets, then delegates to `shellStopper`). |
| `close()` | Resets the claim (in-memory + persisted + emitted marker) before cancelling token/scope. |

`onInstallOrOpenClick()` is unchanged: with a rootfs installed it still
returns `false` and the shell switches to the Linux tab; the terminal
slot's entry call (§4) then starts the shell.

## 3. Policy semantics

One claim state machine, all transitions lock-guarded and thread-safe:

| Event | Effect |
|---|---|
| `refreshRootfs` finds installed, unclaimed, not persisted-done | Emit `StartShellRequested` (once per generation per host). Record `lastGenerationKey`. |
| `ensureShellStarted()` | **No-op `false`** if closed, not installed, `shellStarter == null`, already claimed, or persisted-done for the current generation. Otherwise: claim + persist done-flag *before* invoking `shellStarter` (outside the lock, in the caller's coroutine), return `true` on completion. |
| Starter throws / caller cancelled | Claim + persisted flag reset, so the next tab entry retries. Non-cancellation failures return `false`; `CancellationException` resets and is rethrown. |
| `onShellExited()` | Reset claim + persisted flag + emitted marker. Never starts anything itself. |
| `stopShell()` | Reset first (so the exit the stop provokes is a harmless second reset), then invoke `shellStopper`; `true` iff a stopper ran to completion. |
| `close()` | Reset claim + persisted flag (next host/process may auto-start again). |

Loop guards, in order: (1) claim-before-invoke inside `ensureShellStarted`;
(2) once-per-generation emission dedupe in `refreshRootfs`;
(3) persisted done-flag across host instances (§6); (4) `onShellExited`
never self-starts — a shell that crashes instantly can only restart on the
*next* tab entry or refresh, not in a tight loop; (5) the terminal slot
must not stop/reset on dispose (§4): leaving a tab disposes the slot
composable but must keep the shell alive.

Consequence: `shellStarter`/`shellStopper` **must be idempotent**. After a
reset (failure, cancellation, exit, stop) the starter can legitimately be
re-invoked for a shell that actually did start; and after rotation the
starter may be re-invoked while the old session still lives (§6). Both
snippets in §5 guard on live-session state first. Also do not call
`ensureShellStarted()` concurrently from two places racing `stopShell()`
— serialize tab actions in the UI as usual.

## 4. Exact integration: `MainActivityHost.kt` + terminal slot

Step 1 — wire the persisted store in `createArchBoxHost` (same file):

```diff
     val host = ArchBoxHost(
         settingsStore = SharedPrefsArchBoxSettingsStore.create(appContext),
         archrootDir = File(appContext.filesDir, RootfsInstaller.ROOTFS_DIR_NAME),
+        autoStartStore = SharedPrefsAutoStartStore.create(appContext), // M2-AUTOSTART
         installerFactory = {
```

Step 2 — consume the events. Add next to the existing
`LaunchedEffect(host) { host.refreshRootfs() }` in `MainActivityHost`
(new import: `com.archbox.host.AutoStartEvent`, same package, so none needed):

```kotlin
    LaunchedEffect(host) {
        host.autoStartEvents.collect { event ->
            when (event) {
                is AutoStartEvent.StartShellRequested -> host.ensureShellStarted()
            }
        }
    }
```

`collect` never returns, hence the separate `LaunchedEffect` (cancelling
one must not cancel the other). Treat the event as a hint: with
`replay = 1` a re-subscription re-delivers the last request, and
`ensureShellStarted()` makes that a no-op if a shell is already claimed —
never start a session directly in the collector.

Step 3 — terminal-tab entry. In the `terminalContent` lambda the main
session passes to `MainActivityHost` (i.e. around the real terminal
composable), add an entry call. `LaunchedEffect` form:

```kotlin
    // Inside the terminal slot content:
    LaunchedEffect(Unit) { host.ensureShellStarted() }
```

`DisposableEffect` form, for slots that already keep a
`rememberCoroutineScope()`:

```kotlin
    val scope = rememberCoroutineScope()
    DisposableEffect(host) {
        scope.launch { host.ensureShellStarted() }
        onDispose { /* IMPORTANT: do not stopShell()/onShellExited() here.
                       Tab leave disposes the slot, not the shell. */ }
    }
```

Both paths (event collector + slot entry) funnel into the same claim, so
their relative order and races do not matter.

## 5. Exact integration: the starter/stopper callbacks

Register once, before the first composition/`ensureShellStarted()` call
(e.g. in `MainActivity.onCreate` after `host` is created, or in a
`remember(host)` block in the terminal wiring). The callbacks close over
whatever the main session already owns (session holder, factory,
`GuestSessionManager`). Pick **one** launch path per shell — PTY or
manager — not both.

PTY path (`TerminalSessionFactory : ShellLauncher`):

```kotlin
host.shellStarter = {
    val existing = holder.session
    if (existing == null || existing.exitCode.value != null) { // else: live/rotation rebind, keep it
        val session = withContext(Dispatchers.IO) {
            shellLauncher.startShell(
                env = emptyMap(), cols = 80, rows = 24,
                cwd = rootfsDir.absolutePath,
            )
        }
        holder.session = session
        session.onExit = { _ ->
            // Waiter thread: onShellExited() is any-thread safe. Identity guard:
            // a late exit from a previous session must not reset a newer claim.
            if (holder.session === session) {
                holder.session = null
                host.onShellExited()
            }
        }
    }
}
host.shellStopper = {
    val session = holder.session
    holder.session = null
    if (session != null) withContext(Dispatchers.IO) { session.close() } // blocking: up to ~1.6 s worst case
}
```

`GuestSessionManager` path (`startShell` via `GuestLauncher`; manager
methods are `suspend` and hop to IO internally):

```kotlin
host.shellStarter = {
    if (guestSessionManager.state.value !is SessionState.Running) {
        guestSessionManager.startShell()
    }
}
host.shellStopper = { guestSessionManager.stop() }
```

On this path wire `host.onShellExited()` to your stop/exit observation
(e.g. the action that calls `guestSessionManager.stop()`, or a
`Running -> Stopped/Failed` transition collector) — there is no PTY
`onExit` to hang it on.

Kill actions that bypass the host (e.g. `onDesktopKillClick`) should end
with `host.onShellExited()` (or route through `host.stopShell()`) so the
next tab entry is allowed to start a fresh shell.

## 6. Rotation / process-death safety (chosen approach)

Facts first: `MainActivity` holds the host as `by lazy` **per activity
instance** and only calls `host.close()` when `!isChangingConfigurations`.
So on rotation the old host is *not* closed, but the new activity instance
creates a *new* host — the in-memory claim is lost, and a naive
`refreshRootfs`-only policy would emit again and start a second shell.

Chosen mitigation (implemented): the claim is **also persisted** in
`SharedPreferences` (`archbox_autostart` file) under
`shell_autostart_done_for_gen_<suffix>`, written at claim time in
`ensureShellStarted()`. The suffix is the generation-marker content: the
`current` file's value as parsed into `RootfsDetection.generation`
(`gen-<n>` layout); for the direct-layout fallback (no marker generation)
it is the detected version string, else the rootfs directory name,
sanitized to `[A-Za-z0-9._-]`. A new generation (reinstall) yields a new
key, so it is auto-start eligible again; stale keys for old generations
are inert and simply remain.

After rotation the new host therefore sees the done-flag in both
`maybeEmitAutoStartRequested` and `ensureShellStarted` and starts nothing.
The flag is cleared on shell exit (`onShellExited`), on `stopShell()`, on
starter failure/cancellation, and on `host.close()`.

Honest limits of this approach — the starter guards in §5 exist for these:

- The persisted flag prevents *duplicate creation*; it does not rebind the
  UI to a `TermSession` created by the pre-rotation activity. Keeping the
  session holder alive across recreation (process-level holder/ViewModel)
  and rebinding it in the new terminal slot remains the terminal module's
  job, exactly as in the m1-host README. The §5 `existing != null` /
  `SessionState.Running` checks are the second line of defence if the
  flag is absent (no store wired) or was cleared.
- Process death that bypasses `close()` and the exit callback (kill,
  crash) leaves the done-flag set: the next cold start will *not*
  auto-start that generation. If the wiring can positively know no shell
  survives for the generation (e.g. a process-wide holder is empty and
  the manager is not `Running`), it may call `host.onShellExited()` once
  before the first `ensureShellStarted()` to clear the stale flag — do
  **not** do this unconditionally on every entry, or it defeats the
  rotation guard above.
- Checking `GuestSessionManager.state`/pid alone was rejected as the
  primary mechanism: a recreated manager starts `Idle` with no pid even
  while the pre-rotation guest process is still running, so it cannot
  distinguish rotation from cold start. It is retained in §5 as the
  starter-level idempotency guard, where that ambiguity is harmless.

## 7. Threading

| API | Thread rule |
|---|---|
| `host.autoStartEvents.collect {}` | Main (`LaunchedEffect` in composition). Emissions arrive on whatever thread called `refreshRootfs` (IO inside the host); `SharedFlow` delivery is thread-safe. |
| `host.ensureShellStarted()` | Any coroutine context. Does **not** switch dispatchers and never invokes the starter under the host lock. A blocking PTY starter must `withContext(Dispatchers.IO)` itself (§5); `GuestSessionManager.startShell()` hops to IO internally and is main-safe. |
| `host.onShellExited()` | **Any thread**, including the `TermSession` waiter thread. Lock + `SharedPreferences.apply()` only; never blocks on session teardown. |
| `host.stopShell()` | Any coroutine context; same rule as the starter — the stopper hops to IO (`TermSession.close()` blocks; `GuestSessionManager.stop()` is IO-internal). |
| `host.shellStarter` / `shellStopper` assignment | Set once before first use (main is fine); `@Volatile` read afterwards from any thread. |
| `host.refreshRootfs()` | Unchanged: suspend, file I/O on the host IO dispatcher; this is now also the auto-start emission point. |

## 8. Main-session checklist / manual test

1. Copy `ArchBoxHost.kt` over the integrated file; apply §4 steps 1–2.
2. Register starter/stopper (§5); compile (no new deps).
3. Fresh install → `Ready` → shell starts without touching the Linux tab
   (event path via `refreshRootfsAsync`), and again via slot entry if the
   user opens the tab first — exactly one guest shell either way.
4. Exit the shell (`exit` in bash) → re-enter the terminal tab → a fresh
   shell starts (claim was cleared by `onShellExited`).
5. Rotate mid-session → no second shell; terminal rebinds the existing
   session (§6 limit applies if the holder is activity-scoped).
6. Kill via the desktop kill action → next tab entry starts a fresh shell.
7. Known caveat to verify on device: hard process kill, relaunch → §6
   stale-flag behavior (no auto-start until the wiring clears it or the
   generation changes).

Unit-test seams are already shaped for this: fake `AutoStartStore`
(in-memory set), counting `shellStarter`/`shellStopper` lambdas, and a
temp-dir rootfs for `RootfsDetector`; assert starter invocation counts
across repeated `refreshRootfs`/`ensureShellStarted` and across two host
instances sharing one store.
