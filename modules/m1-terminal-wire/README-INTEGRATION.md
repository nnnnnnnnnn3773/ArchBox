# m1-terminal-wire — integration

Staging module (not yet part of the build; no `build.gradle.kts` here — the
integrating session adds one, §1). It wires the existing terminal module
(`com.archbox.terminal.TermSession` / `TerminalView`) into the app-shell
slots. Package: `com.archbox.terminal.host`.

Files:

| File | What |
|---|---|
| `src/main/java/com/archbox/terminal/host/TerminalHost.kt` | `@Composable TerminalHost(session, onClear, …)` — the slot content |
| `src/main/java/com/archbox/terminal/host/TerminalSessionFactory.kt` | `ShellLauncher` seam + `GuestPtyLauncher`/`GuestShellSpec` + default `TerminalSessionFactory` |

Verified against source (do not re-derive): `TermSession.kt` (app +
`modules/terminal` copies are identical), `TerminalView.kt:78-84`
`TerminalView(session, modifier, extraKeysEnabled, backgroundColor,
foregroundColor)`, `app-shell/ArchBoxApp.kt:83-91,165-172`,
`app-shell/TerminalScreen.kt:38-45,69-78`.

## 1. Dependencies (for the integrating build file)

- Compose BOM **2025.02.00** (root `gradle/libs.versions.toml`):
  `androidx.compose.ui:ui`, `androidx.compose.ui:ui-text`,
  `androidx.compose.foundation:foundation`,
  `androidx.compose.runtime:runtime` via `platform(...)`.
- The terminal module (`TermSession`, `TerminalView`, `NativePty`,
  `AnsiStripper`) — provides `kotlinx.coroutines` transitively; this host
  also uses `kotlinx.coroutines.delay`/`Dispatchers` from it.
- No Material3 (deliberate, matching `TerminalView`): placeholders use
  `foundation.text.BasicText`.

APIs used are all BOM-2025.02-compatible and older: `collectAsState()`
(StateFlow overload), `DisposableEffect`, `onSizeChanged`,
`rememberTextMeasurer()`/`TextMeasurer.measure` (ui-text ≥ 1.2),
`FocusRequester`, semantics `onClick`.

## 2. Slot wiring (`ArchBoxApp.terminalContent` + header clear)

`ArchBoxApp` renders `TerminalScreen(onClearClick = onClearTerminal,
content = terminalContent)` on the Linux tab. So the *same* clear lambda
must be passed to both the header callback and `TerminalHost(onClear)`:

```kotlin
// in MainActivity.setContent { … } — session owned HERE, above ArchBoxApp (§3)
ArchBoxTheme {
    ArchBoxApp(
        startState = startState,
        onClearTerminal = clearTerminal,          // header Delete button
        showTerminalClearButton = true,
        terminalContent = {
            TerminalHost(
                session = terminalSession,        // TermSession?
                onClear = clearTerminal,          // same lambda instance
                owned = false,                    // production default
            )
        },
    )
}
```

### Clear — no API exists yet (read before wiring the button)

`TermSession` has **no clear method** (checked: only `sendInput`,
`sendBytes`, `resize`, `signal`, `close`; the only `clear()` hits in the
file are `CharBuffer.clear()`). There is also no view-side scrollback
offset in `TerminalView` — it renders `session.lines` verbatim. Sending
Ctrl-L (`"\u000C"`) does **not** visually clear: the ANSI erase sequence
is stripped by `AnsiStripper` and the old lines stay in the transcript.

Therefore, per the module brief, wire the header button to a **documented
no-op** until upstream grows the API:

```kotlin
// TODO(upstream): implement clear in TermSession, then replace this.
val clearTerminal: () -> Unit = { /* no-op: TermSession has no clear() yet */ }
```

Proposed upstream fix (one session-local change, in `TermSession`; the
reader thread appends under `builderLock`, so clearing must take the same
lock — a `clear()` that only resets the StateFlows would race the reader
and resurrect lines):

```kotlin
/** Drops all retained output. Safe from any thread. */
fun clear() {
    synchronized(builderLock) {
        transcriptBuilder.setLength(0)
    }
    _transcript.value = ""
    _lines.value = emptyList()
}
```

Then `clearTerminal = { terminalSession?.clear() }`. Note this discards
scrollback entirely (transcript is the only store) — acceptable at this
milestone, flagged as a limitation below.

## 3. Lifecycle — who owns the session

**Owner: `MainActivity`, ViewModel-less `remember` above `ArchBoxApp`.**
This is required, not stylistic: `ArchBoxApp` uses `AnimatedContent`, so
leaving the Linux tab **disposes** `TerminalHost`/`TerminalView`
(`TerminalScreen.kt` doc says the same). A session held inside the slot
would die (or leak) on every tab switch. Held above `ArchBoxApp`, it
survives tab switches; `TerminalHost(owned = false)` then only rebinds the
StateFlows on return — shell, scrollback and cwd all intact.

```kotlin
var terminalSession by remember { mutableStateOf<TermSession?>(null) }
var launchError by remember { mutableStateOf<String?>(null) }
val scope = rememberCoroutineScope()
val launcher = remember(guestPtyLauncher) { TerminalSessionFactory(guestPtyLauncher) }

// Launch lazily, off-main: TermSession's constructor does JNI PTY+fork.
LaunchedEffect(rootfsReady) {
    if (rootfsReady && terminalSession == null) {
        try {
            terminalSession = withContext(Dispatchers.IO) {
                launcher.startShell(
                    env = emptyMap(),
                    cols = 80, rows = 24,          // ← cols before rows on this seam
                    cwd = rootfsDir.absolutePath,
                )
            }
        } catch (e: IllegalStateException) {
            launchError = e.message               // PTY/exec failure: show + retry
        }
    }
}

// The activity-level remember is the real owner: close on a daemon thread
// (close() blocks up to ~1.6s; never inline on main). Runs on finish AND
// on rotation — see limitations.
DisposableEffect(terminalSession) {
    val s = terminalSession
    onDispose { if (s != null) Thread({ s.close() }, "archpty-main-close").apply { isDaemon = true }.start() }
}
```

Rules that follow from the code:

- `TerminalHost(owned = true)` closes the session on dispose. Use **only**
  for previews/tests/ephemeral hosts. In production it would kill the
  shell on every tab switch.
- `onExit` (factory/guest spec) fires **exactly once on the waiter
  thread**, never main — hop (`scope.launch(Dispatchers.Main)`) before
  touching UI/state. `session.exitCode` StateFlow is the main-safe mirror;
  `TerminalHost` already renders an "exited (code N)" hint from it.
- `session.resize/sendInput` are thread-safe and serialized internally;
  `sendInput` returns `Boolean` (false once exited).

### Launching guests (`ShellLauncher` / `GuestPtyLauncher`)

`TerminalSessionFactory(guestPtyLauncher)` is the production binding.
`m1-pty-guest`'s `GuestPtyLauncher.prepare(env, cols, rows, cwd)` returns a
`GuestShellSpec(command, env, cwd, onExit)` and must handle: rootfs
validation, absolute/rootfs-prefixed argv (e.g. `"$cwd/bin/sh", "-l"` or a
proot prefix — bare `"/bin/sh"` falls back to **host** paths), guest env
merge, and exit-watcher wrapping. The factory then calls
`TermSession(command, env, cwd, rows, cols, onExit)` with named arguments
(**mind the order swap**: seam is `(cols, rows)`, constructor is
`(rows, cols)`).

**pid/fd correction:** the original brief said the factory should build
`TermSession` "with given pid/fd/exit watcher from launcher result". That
is impossible against the current constructor — `TermSession.init`
creates the PTY and forks itself (`val pid`/`val masterFd` are outputs,
not inputs). The factory therefore passes the constructor's real inputs
only; the exit watcher maps to `onExit`. Attaching to a pre-forked guest
would need a new upstream constructor — `TerminalSessionFactory` is the
single place to change then. (`TerminalSessionFactory(null)` with the
default `listOf("/bin/sh", "-l")` is the host-native bring-up binding.)

## 4. Focus & keyboard

`TerminalView` owns the hidden (transparent) `BasicTextField`: it creates
its own `FocusRequester`, requests focus on first composition, and
re-requests on tap. `TerminalHost`'s own `FocusRequester` is attached to
the root container as an anchor for a planned upstream `TerminalView`
parameter; requesting it is a no-op today (guarded with `runCatching`).
**Do not** add `.focusable()` on the host container — it would steal focus
from `TerminalView`'s field and break the soft keyboard. The hidden-field
diff/Enter→CR/DEL logic all stays inside `TerminalView`; the host forwards
nothing itself.

## 5. Auto-resize

`TerminalHost` measures the container (`onSizeChanged`), converts to
cells with a real `TextMeasurer` (10×`M` at 13sp monospace; fallback
7.8sp ≈ `13.sp * 0.6`, 17sp line height — identical to `TerminalView`),
subtracts `TerminalView`'s chrome (8dp×2 horizontal, 6dp×2 vertical, plus
an estimated ~44dp extra-keys row / 2dp hidden field), debounces 150 ms,
and calls `session.resize(rows, cols)` only when the size differs from
`session.currentRows/currentCols.value`.

**Duplication warning:** `TerminalView` *also* auto-resizes from its inner
text box with the same metrics. The `currentRows/currentCols` guard makes
the second report a no-op, so they converge — but the clean integration is
deleting the resize block from `TerminalView` upstream once this host is
adopted (then the host's extra-keys-height estimate can also be dropped).

## 6. Known limitations

1. **Clear button is a no-op until `TermSession.clear()` exists** (§2) —
   and the eventual fix discards all scrollback (no separate store).
2. **No VT emulation** (inherited from `TerminalView`/`AnsiStripper`):
   colours, cursor addressing, alt-screen are stripped; vim/less/top look
   wrong. Transcript capped at 262k chars, oldest lines dropped.
3. **Resize is approximate** (±1–2 rows/cols; extra-keys height guessed;
   `TerminalView`'s internal resize duplicates it until removed upstream).
4. **No pid/fd injection** — session creation is all-or-nothing in the
   `TermSession` constructor; guest rooting (proot/chroot, argv) is
   `m1-pty-guest`'s job (§3).
5. **Lifecycle ceiling of ViewModel-less `remember`**: survives tab
   switches, not rotation/process death — rotation disposes the activity
   tree, the `DisposableEffect` above closes the shell, scrollback is
   lost. A `ViewModel` (with `onCleared { close() }`) is the proper fix
   when the host migrates; this module's API (`session: TermSession?` in,
   `owned` flag) does not change.
6. `close()` can block ~1.6 s worst case — both dispose paths here run it
   on a daemon thread; never call it inline on main.
