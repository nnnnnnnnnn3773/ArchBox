# MANIFEST — m2-states staging copies

Merge = copy each staging `.kt` over the same-named file in
`app/src/main/java/com/archbox/shell/`. All new parameters have defaults,
so existing `ArchBoxApp.kt` / preview call sites compile unchanged
(details + optional wiring below). String keys: see `README.md`
(m2-ru-shell must add them before/with this merge or `R.string` refs fail).

## InstallerScreen.kt

Signature diff (new params appended **after** `modifier` to preserve
positional order; `state` widened to nullable):

```kotlin
fun InstallerScreen(
    state: InstallerUiState? = null,          // was: InstallerUiState (required)
    onCancel: () -> Unit = {},
    onRetry: () -> Unit = {},
    modifier: Modifier = Modifier,
    onInstallClick: () -> Unit = onRetry,     // NEW — defaults to onRetry
    onOpenLinuxClick: () -> Unit = {},        // NEW
)
```

Added params:

| Param | Type | Default | Meaning |
|---|---|---|---|
| `state` | `InstallerUiState?` | `null` | `null` ⇒ `InstallerUiState()` (Idle). Non-null callers unaffected. |
| `onInstallClick` | `() -> Unit` | `onRetry` | Idle big Install button. Defaulting to `onRetry` means the existing `onRetryInstall` wiring already starts the install from Idle. |
| `onOpenLinuxClick` | `() -> Unit` | `{}` | Done "Open Linux" button. Host must switch to the terminal (see wiring). |

Presentation changes: Idle headline/subtitle + Install button; Done
large check + Open Linux button; Cancel/Retry button texts now
`stringResource`. Downloading (progress + speed) and Extracting states
already existed and are unchanged. `headlineFor`/`subtitleFor` became
`@Composable` (private helpers).

`ArchBoxApp.kt` wiring (optional but recommended):

```kotlin
InstallerScreen(
    state = installerState,                 // was: installerState ?: InstallerUiState()
    onCancel = onCancelInstall,
    onRetry = onRetryInstall,
    // onInstallClick omitted -> defaults to onRetryInstall; pass a
    // dedicated start callback here if the host distinguishes start vs retry.
    onOpenLinuxClick = { /* host: show terminal, e.g. linuxDestination = Terminal */ },
)
```

Note: in `Auto` routing a Done installer usually already falls through
to the terminal (`rootfsInstalled`); `onOpenLinuxClick` matters mainly
when the Installer destination is pinned. The host action itself is not
implemented in this staging copy.

## DesktopScreen.kt

Signature diff (new params inserted **before** `surfaceContent` so it
stays the last/trailing-lambda param; known call sites use named args):

```kotlin
fun DesktopScreen(
    modifier: Modifier = Modifier,
    title: String = "Desktop",
    subtitle: String = "Graphical Linux session",
    onKeyboardClick: () -> Unit = {},
    onClipboardClick: () -> Unit = {},
    onFullscreenClick: () -> Unit = {},
    onKillClick: () -> Unit = {},
    surfaceReady: Boolean = true,              // NEW
    desktopErrorMessage: String? = null,       // NEW
    onDesktopRetryClick: () -> Unit = {},      // NEW
    surfaceContent: @Composable () -> Unit = { DesktopPlaceholderContent() },
)
```

Added params:

| Param | Type | Default | Meaning |
|---|---|---|---|
| `surfaceReady` | `Boolean` | `true` | `false` ⇒ pending overlay (spinner + `shell_state_desktop_starting`); toolbar disabled. |
| `desktopErrorMessage` | `String?` | `null` | Non-null ⇒ error overlay with this host message + Retry; toolbar disabled (takes precedence over pending). |
| `onDesktopRetryClick` | `() -> Unit` | `{}` | Error-overlay Retry button; host restarts the desktop session. |

Also in this file: `DesktopGlassToolbar(..., enabled: Boolean = true)`
appended after its `modifier` — `false` dims the toolbar (alpha 0.38)
and no-ops all four clicks (`GlassToolbarButton` has no `enabled`
param, so the guard is local). `DesktopScreen` passes
`enabled = surfaceReady && desktopErrorMessage == null`.
`surfaceContent()` is always composed underneath the overlays so the
host surface can still deliver its first frame.

`ArchBoxApp.kt` wiring (required for the new states to ever appear;
today's call site compiles and behaves as before because of defaults).
`ArchBoxApp` needs matching pass-through params with the same defaults:

```kotlin
// ArchBoxApp params to add: desktopSurfaceReady: Boolean = true,
// desktopErrorMessage: String? = null, onDesktopRetryClick: () -> Unit = {}
DesktopScreen(
    onKeyboardClick = onDesktopKeyboardClick,
    onClipboardClick = onDesktopClipboardClick,
    onFullscreenClick = onDesktopFullscreenClick,
    onKillClick = onDesktopKillClick,
    surfaceReady = desktopSurfaceReady,          // host state: first frame arrived
    desktopErrorMessage = desktopErrorMessage,   // host state: timeout/failure text or null
    onDesktopRetryClick = onDesktopRetryClick,   // host action: restart desktop session
    surfaceContent = desktopSurfaceContent,
)
```

Positional-call note: anyone calling `DesktopScreen` with `surfaceContent`
as the 8th positional argument must switch to the named form (no such
call site exists in `app/`; `ArchBoxApp` and previews use named args).

## TerminalScreen.kt

Signature diff (new params inserted **before** `content` so it stays
the last/trailing-lambda param):

```kotlin
fun TerminalScreen(
    modifier: Modifier = Modifier,
    title: String = "Linux terminal",
    subtitle: String = "Arch Linux · rootfs",
    onClearClick: (() -> Unit)? = null,
    terminalExitCode: Int? = null,             // NEW
    onTerminalRestartClick: () -> Unit = {},   // NEW
    content: @Composable () -> Unit = { TerminalPlaceholderContent() },
)
```

Added params:

| Param | Type | Default | Meaning |
|---|---|---|---|
| `terminalExitCode` | `Int?` | `null` | Non-null ⇒ exited banner «Сессия завершена (код N)» above the terminal; content stays visible underneath. |
| `onTerminalRestartClick` | `() -> Unit` | `{}` | Banner Restart button; host restarts the terminal session. |

`ArchBoxApp.kt` wiring (`ArchBoxApp` needs matching pass-through params
with the same defaults):

```kotlin
// ArchBoxApp params to add: terminalExitCode: Int? = null,
// onTerminalRestartClick: () -> Unit = {}
TerminalScreen(
    onClearClick = if (showTerminalClearButton) onClearTerminal else null,
    terminalExitCode = terminalExitCode,
    onTerminalRestartClick = onTerminalRestartClick,
    content = terminalContent,
)
```

## StartScreen.kt

**No new parameters.** Only change: when `state.rootfsInstalled == false`,
a storage-explainer line (`shell_state_start_storage_explainer`) is shown
under the existing supporting text. The `rootfsInstalled = true` variant
(primary button label/icon from `StartUiState.primaryActionLabel`) already
existed and is unchanged. No `ArchBoxApp.kt` change needed.

## Merge checklist for the main session

1. m2-ru-shell lands the 12 `shell_state_*` keys (`README.md` table) in
   `values` + `values-ru` — staging files reference `com.archbox.app.R`.
2. Copy the four `.kt` files over `app/src/main/java/com/archbox/shell/`.
3. (Optional, enables new states) Apply the `ArchBoxApp.kt` wiring above:
   pass `installerState` through directly, add `onOpenLinuxClick`, and add
   defaulted pass-through params for desktop surface state/retry and
   terminal exit code/restart.
4. Build/preview: new previews cover Installer Idle/Done, Desktop
   pending/error, Terminal exited.
