# m1-desktop-wire — integration contract

Staging sources for the Wayland desktop host. Package `com.archbox.desktop`.

| File | Contents |
|---|---|
| `src/main/java/com/archbox/desktop/DesktopHost.kt` | `DesktopHost` composable, `desktopConfig`, touch/key forwarding (`forwardTouchEvent`, `DesktopEvdevKeys`, `registerKeyForwarding`). |
| `src/main/java/com/archbox/desktop/GuestDesktopStarter.kt` | Pure env/command descriptors for the nested guest compositor. No Android APIs. |
| this file | Lifecycle, wiring and failure-mode contract. |

These files are staging-only (no `build.gradle.kts` here). Integration copies
them into the app module (next to `com.archbox.wayland`) or into a library
module that depends on the wayland package; namespaces/gradle wiring are the
integrator's. This module was not compile-checked with Gradle at staging
time — first integration build is the check.

## 1. Dependencies

```kotlin
// app module (versions as in modules/app-shell/README-INTEGRATION.md)
android { buildFeatures { compose = true } } // minSdk >= 26, compileSdk 35

dependencies {
    implementation(project(":modules:app-shell"))       // DesktopScreen slot
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")            // AndroidView interop
    implementation("androidx.activity:activity-compose:1.9.3")
    // com.archbox.wayland (WaylandSession/WaylandCompositor, libwnwayland)
    // and com.archbox.session (GuestEnv/GuestSessionManager) come from the app.
}
```

Read-first facts this module is built against (integrated copies in `app/`):

- `WaylandSession(Activity, Host)`; `attach(FrameLayout, index, Config, reattach)`;
  `Host` = `onPointerLockChanged`, `onFirstFrame`, `onFirstFrameTimeout`,
  `onPointerUnlockedAt`.
- `Config` fields `driverPath`, `libraryName`, `logDir`, `zeroCopy`,
  `scaleMode`, `outputWidth/Height`, `refreshHz`, `fpsLimit`, `hideShell`,
  `ubwc` (default `true`), `noRenderNode` (default `false`).
- `WaylandCompositor.SCALE_FIT = 1`; native setters for listeners/log dir/output.
- `DesktopScreen` (app-shell) draws the glass toolbar over
  `surfaceContent` and only reports taps: Keys / Paste / Full / Kill. The
  shell never talks to the session; the host implements every callback.

## 2. Minimal wiring in `MainActivity`

Sketch (host owns session + guest lifecycle, `DesktopHost` owns the surface):

```kotlin
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ArchBoxTheme {
                var desktopSession by remember { mutableStateOf<WaylandSession?>(null) }

                ArchBoxApp(
                    // ... other params ...
                    desktopSurfaceContent = {
                        DesktopHost(
                            activity = this@MainActivity,
                            sessionStarter = { env ->
                                // Launch the guest compositor without blocking the UI
                                // thread, e.g.:
                                //   lifecycleScope.launch(Dispatchers.IO) {
                                //       val cmd = GuestDesktopStarter.primaryCommand()
                                //       guestLauncher.exec(
                                //           cmd.argv,
                                //           guestEnv.build() + env, // desktop env last
                                //           cwd = null)
                                //   }
                                // `env` is GuestDesktopStarter.env(filesDir):
                                // WAYLAND_DISPLAY + verbatim XDG_RUNTIME_DIR.
                            },
                            modifier = Modifier.fillMaxSize(),
                            onSessionReady = { desktopSession = it },
                            onFirstFrameTimeout = { /* show "starting…" / error */ },
                        )
                    },
                    onDesktopKeyboardClick = { desktopSession?.onUserToggledKeyboard() },
                    onDesktopClipboardClick = { desktopSession?.onResume() }, // pushes Android clipboard to guest
                    onDesktopFullscreenClick = { /* host toggles fullscreen/orientation */ },
                    onDesktopKillClick = {
                        desktopSession?.end()        // ends native session
                        scope.launch { guestManager.stop() } // and kills guest processes
                    },
                )
            }
        }
    }
}
```

Toolbar mapping rationale:

- **Keys** → `WaylandSession.onUserToggledKeyboard()` toggles the soft IME
  the same way the original host did.
- **Paste** → `onResume()` calls `WaylandClipboardSync.refresh()`, which
  re-reads the Android clipboard and pushes text to the guest. Live sync in
  the other direction already runs from `attach()` (`WaylandClipboardSync`
  started by the session; guest text lands on the Android clipboard).
- **Kill** → `session.end()` (detach + `nativeEndSession`) *plus* stopping
  the guest session through the host's own manager. `DesktopHost` defaults
  to detach-only on dispose, so Kill must be explicit.
- **Full** → host concern (activity fullscreen flag / orientation lock);
  the surface then letterboxes with `SCALE_FIT`.

## 3. Touch wiring — decision after reading `WaylandSession`

**The container touch listener in `DesktopHost` is the only forwarder.**

Evidence: `WaylandSession.attach` creates a
`WaylandTextInput.SurfaceInputView` — a plain `SurfaceView` subclass with
**no `onTouchEvent` override**, not clickable, and `focusable = false`
except while IME text mode takes focus (`WaylandTextInput`). Touches on
that child are therefore not consumed and bubble to the parent
`FrameLayout`, where `DesktopHost` forwards them via
`session.sendTouch(action, rawX, rawY)` (0 = down, 1 = move, 2 = up; CANCEL
is sent as up). `sendTouch` expects *screen* coordinates and subtracts the
surface origin itself, hence `rawX/rawY`, not `x/y`.

Do not also attach a Compose `pointerInput` detector or a touch listener to
the child: that is exactly how double-forwarding (double clicks/drags in
the guest) would happen. Note the `SurfaceInputView` is private inside the
session, so there is no way to hook it directly anyway.

Scope limits: only the primary pointer is forwarded (extra pointers,
hover/stylus are ignored). External mouse/trackpad and pointer-lock motion
are separate session APIs (`sendPointerMove`, `sendPointerButton`,
`sendPointerDelta`) available on the session from `onSessionReady`; wiring
them (e.g. from `MotionEvent` mouse source or a pointer-lock capture flow)
is integrator work, TODO in §9.

## 4. Keyboard wiring

`DesktopHost` registers forwarding for its lifetime via
`registerKeyForwarding(activity, sessionProvider)` (disable with
`autoRegisterKeyboard = false`). It returns an `AutoCloseable` handle;
`DesktopHost` closes it on dispose so keys stop being swallowed for a dead
session.

Why two hooks (single-send via consumption): framework input enters through
the window callback, while IME-synthesised keys enter through
`activity.dispatchKeyEvent` directly (`GuestInputConnection.sendKeyEvent` /
`performEditorAction`). The registration installs a `Window.Callback`
wrapper for the first path and a decor-view `OnKeyListener` for the second
(and as a fallback if the wrapper was installed after the window was
added). A forwarded, mapped event is consumed (`true`) in either path, so
the other path never re-sends it. Unmapped keys fall through untouched.

The mapping core is reusable: a host activity that prefers its own
`dispatchKeyEvent` override calls
`DesktopEvdevKeys.forwardKeyEvent(session, event)` first and returns on
consumption (snippet in the KDoc), with `autoRegisterKeyboard = false` and
no manual `registerKeyForwarding` call.

Mapping (`DesktopEvdevKeys.KEYCODE_TO_EVDEV`): letters `KEYCODE_A..Z` →
evdev `KEY_A..KEY_Z` codes (A=30, B=48, Q=16, …), digits, F1–F12, numpad
subset,`Escape/Tab/Space/Enter/Backspace/Delete/Insert/Home/End/PageUp/
PageDown`, arrows (DPAD), Caps/Shift/Ctrl/Alt/Meta/Menu, punctuation.
Auto-repeat downs are consumed without resending (guest-side `wl_keyboard`
repeat handles repetition). `KEYCODE_BACK` is deliberately unmapped so
shell back navigation keeps working on the Desktop tab; hardware Escape
arrives as `KEYCODE_ESCAPE` and is forwarded.

Unicode fallback: keys absent from the table are resolved through
`event.unicodeChar`, which Android already resolves with `event.metaState`
(shift applied). The character's US base position is forwarded
(letter/digit/punct subsets); Ctrl/Alt combos (control chars) are caught by
the keycode table first. This fallback is only for physical-key leftovers:
soft-IME *text* must travel the `InputConnection.commitText` path into the
guest (`WaylandTextInput`), never be re-synthesised as keys — that would
double every character. For the same reason the source is not filtered:
IME-synthesised events carry `SOURCE_UNKNOWN` and must still reach the
guest (e.g. Enter from `performEditorAction`).

## 5. Guest starter descriptors

`GuestDesktopStarter` is pure (no Android, no I/O):

| Addition | Value |
|---|---|
| `WAYLAND_DISPLAY` | `wayland-0` (socket name) |
| `XDG_RUNTIME_DIR` | `<filesDir>/.wayland-rt`, absolute host path, **verbatim** |

`.wayland-rt` must match `WaylandSession.attach`, which creates
`File(activity.filesDir, ".wayland-rt")` and passes it to the native
compositor. The guest runs under the same uid and opens the host socket
directly; the launcher must **not** rootfs-prefix `XDG_RUNTIME_DIR`
(same exemption as `GuestEnv.waylandRuntimeDir` — if you merge with
`GuestEnv.build()`, pass the same `File(filesDir, ".wayland-rt")` to both
and apply the desktop env last; `extra` in `GuestDesktopStarter.env`
wins over built-ins).

Commands, tried in order by the host's `sessionStarter`:

1. Primary: `dbus-launch --exit-with-session labwc` (argv and shell forms
   provided). Needs `labwc` + `dbus-launch` in the rootfs.
2. Fallback: `weston --backend=wayland` — only if labwc is missing or
   exits immediately. Plain nested desktop, no window-management extras;
   the integrator may append `--width/--height` matching the host output.

`DesktopHost` calls `sessionStarter` once per *fresh* native session,
right after `attach` (so the socket exists or is imminent). It is not
called on re-attach. The starter must be non-blocking (launch on IO) and
idempotent per its own bookkeeping.

**Xwayland TODO:** `DISPLAY` is intentionally not set. Later,
`xwayland-satellite` runs inside the labwc session as a Wayland client and
exposes the X11 socket; only then export `DISPLAY` (e.g. `:0`) for X11
clients. Until then X11 apps have no display, whatever a base env contains.

## 6. Lifecycle: attach once, detach vs end

| Event | What happens | Guest / native compositor |
|---|---|---|
| First layout with size > 0 | `session.attach(container, 0, cfg, reattach = hasActiveSession())`; fresh → `sessionStarter(env)` | Fresh start, or re-attach to surviving one |
| Tab switch away (composable disposed) | `DesktopHost` dispose → close key forwarding → `session.detach()` (default) | **Keep running** (background session) |
| Return to Desktop tab | New `WaylandSession`, attach with `reattach = true` → surface re-bound via `nativeSetSurface` | Same guest process, starter not recalled |
| Toolbar Kill | `session.end()` + host stops guest manager | **Ended**: `detach` + `nativeEndSession`; next attach is fresh and starter runs again |
| Activity destroyed (rotation without `configChanges`) | Old composition detaches (not ends) | Survives; new activity re-attaches |
| `endSessionOnDispose = true` | Dispose calls `end()` instead of `detach()` | Session ends whenever the surface leaves composition |

`attach` is called only from the first-layout listener, guarded by the
holder flag; `WaylandSession.attach` additionally early-returns while
already attached. Config parameters (`driverPath`, output size, …) are
captured at attach time — changing them means ending the session and
recreating `DesktopHost`, not recomposition.

Rotation detail: if the manifest handles
`android:configChanges="orientation|screenSize|screenLayout|keyboardHidden"`,
the activity/composition survive, the `SurfaceView` resizes, and
`SCALE_FIT` letterboxing plus the session's own touch mapping absorb the
aspect change — no re-attach needed (the session's `surfaceChanged` is a
no-op by design). Without that manifest entry, rotation recreates the
activity and the detach/re-attach path above re-binds the surface; either
way the guest is not restarted by rotation alone.

## 7. Config: driver and zero-copy warnings

Defaults built by `desktopConfig(...)`: `driverPath = ""`,
`libraryName = ""`, `logDir = File(filesDir, "wayland-logs")`,
`zeroCopy = false`, `scaleMode = SCALE_FIT`, output `1920x1080`, refresh
hint `60 Hz`, `fpsLimit = 0`, `hideShell = false`, `ubwc` left at the Java
default `true`.

- **Empty `driverPath` → system Vulkan fallback, possible black screen.**
  With no Turnip driver path the native compositor falls back to the
  system Vulkan ICD. Clients that present GPU/dmabuf buffers (GPU-backed
  labwc/weston rendering, games, video) then commonly fail buffer import
  and show a **black screen**, even though the session is up and the first
  frame may still be reported. Software clients using `wl_shm` CPU buffers
  can still render, so a black desktop does not prove the guest is dead —
  check `filesDir/wayland-logs` and whether the guest compositor started.
  For GPU presenting, the integrator must supply the Turnip
  `driverPath`/`libraryName` (e.g. from the Settings GPU-driver choice)
  before blaming the guest command.
- **`zeroCopy = false` is deliberate (multi-window copy path).** Zero-copy
  presents a single client dmabuf directly as the Android layer, bypassing
  scene composition. With several overlapping guest windows the compositor
  must composite/copy frames into the output surface instead; the copy
  path is the correct general behaviour. Only re-enable zero-copy for a
  measured single-window fullscreen workload.

## 8. First-frame timeout

`WaylandSession` posts its own 60 s timer at surface creation and calls
`Host.onFirstFrameTimeout()` (forwarded by `DesktopHost` to its
`onFirstFrameTimeout` parameter) if no client frame was presented in time.
`DesktopHost` does not retry on its own. On timeout the host should, in
order of likelihood: check the guest compositor actually started
(`sessionStarter` ran, guest pid alive, labwc/weston binary present in the
rootfs), check the socket env reached the guest (§5), read
`filesDir/wayland-logs`, and only then suspect the dmabuf/driver issue in
§7. Typical host UX: keep a "Starting desktop…" placeholder until
`onFirstFrame`, replace it with an error + Kill/Retry on timeout; Retry =
`session.end()`, stop the guest, and recreate `DesktopHost` (new session →
starter runs again, fallback command if labwc already failed once).

## 9. Limitations / TODO

- Mouse/stylus hover and pointer-lock capture are not wired in
  `DesktopHost` (session APIs are ready; see §3). Pointer-lock state is
  forwarded via `onPointerLockChanged` / `onPointerUnlockedAt`.
- Single-pointer touch only; no pinch/multi-touch gestures to the guest.
- Output/input space is fixed at 1920x1080 (the Java session's input
  space); other sizes need the Java side changed consistently.
- Key map is a US-layout subset (§4); numpad `=` and \`KEYCODE_FUNCTION\`
  etc. are intentionally omitted rather than guessed.
- `registerKeyForwarding` overwrites the decor-view key-listener slot
  while active and must be closed before re-registering (§4).
- Xwayland/`DISPLAY` (§5), and applying Settings choices (GPU driver →
  `driverPath`, screen scale → output size) at session creation.
