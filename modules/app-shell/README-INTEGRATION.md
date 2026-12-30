# app-shell — integration contract

Self-contained Liquid Glass navigation shell for ArchBox.
Package: `com.archbox.shell`. No dependency on any other ArchBox module,
no ViewModel, no Navigation component, no Android API beyond `android.os.Build`.

Future modules (installer engine, terminal, desktop) are plugged in by
`MainActivity` through the plain data classes and callbacks below.

## 1. Gradle

Root project declares plugin versions (this module's `build.gradle.kts`
has no versions of its own):

```kotlin
// root build.gradle.kts
plugins {
    id("com.android.library") version "8.7.2" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.0.21" apply false
}
```

App module:

```kotlin
android {
    buildFeatures { compose = true }
    // minSdk >= 26, compileSdk 35 recommended
}

dependencies {
    implementation(project(":modules:app-shell"))
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    // app-shell already brings material3, foundation, material-icons-extended
}
```

`activity-compose` belongs to the app (`ComponentActivity.setContent`);
the shell itself does not need it.

## 2. Minimal `MainActivity`

```kotlin
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            ArchBoxTheme {
                var startState by remember { mutableStateOf(StartUiState()) }
                var installerState by remember { mutableStateOf<InstallerUiState?>(null) }
                var settings by remember { mutableStateOf(SettingsUiState()) }

                ArchBoxApp(
                    startState = startState,
                    installerState = installerState,
                    settingsState = settings,
                    onSettingsChange = { settings = it /* persist here */ },
                    onInstallOrOpenClick = { /* start install, or just navigate */ },
                    onCancelInstall = { installerEngine.cancel() },
                    onRetryInstall = { installerEngine.start() },
                    onLicensesClick = { openLicenses() },
                    terminalContent = { TerminalView(/* terminal module */) },
                    desktopSurfaceContent = { DesktopSurface(/* desktop module */) },
                )
            }
        }
    }
}
```

Wrap `ArchBoxApp` in `ArchBoxTheme` (it follows `isSystemInDarkTheme()` by
default, or pass `darkTheme = …`). Without the wrapper the glass palette
falls back to light.

## 3. `ArchBoxApp` parameters

| Parameter | Type | Default | Meaning |
|---|---|---|---|
| `modifier` | `Modifier` | `Modifier` | Root modifier for the `Scaffold`. |
| `startState` | `StartUiState` | `StartUiState()` | Device + rootfs status for Start. Device fields default from `Build`. |
| `installerState` | `InstallerUiState?` | `null` | Current installer progress. `null` = no install started this session. |
| `linuxDestination` | `LinuxDestination` | `Auto` | Which host the Linux tab shows (see §5). |
| `settingsState` | `SettingsUiState` | `SettingsUiState()` | Controlled settings state. |
| `onSettingsChange` | `(SettingsUiState) -> Unit` | `{}` | Every settings edit. Host persists. |
| `initialTab` | `ShellTab` | `Start` | First tab; afterwards the shell remembers the tab across config changes and notifies via `onTabSelected`. |
| `onTabSelected` | `(ShellTab) -> Unit` | `{}` | Analytics / external sync. |
| `onInstallOrOpenClick` | `() -> Unit` | `{}` | Big Start button. Shell also switches to the Linux tab before invoking it. Start install here if not installed. |
| `onCancelInstall` | `() -> Unit` | `{}` | Installer “Cancel install” (shown only while active). |
| `onRetryInstall` | `() -> Unit` | `{}` | Installer error-card “Retry install”. |
| `onClearTerminal` | `() -> Unit` | `{}` | Terminal header clear button (terminal module acts). |
| `showTerminalClearButton` | `Boolean` | `true` | Set `false` to hide the clear button. |
| `onDesktopKeyboardClick` | `() -> Unit` | `{}` | Toolbar “Keys”: toggle soft keyboard for the desktop session. |
| `onDesktopClipboardClick` | `() -> Unit` | `{}` | Toolbar “Paste”: push clipboard into the session. |
| `onDesktopFullscreenClick` | `() -> Unit` | `{}` | Toolbar “Full”: toggle fullscreen in the desktop module. |
| `onDesktopKillClick` | `() -> Unit` | `{}` | Toolbar “Kill”: terminate the desktop session. Shell never kills anything itself. |
| `onLicensesClick` | `() -> Unit` | `{}` | Settings “Open-source licenses” row. Open your licenses screen/WebView here. |
| `onThirdPartyNoticesClick` | `() -> Unit` | `{}` | Settings “Third-party notices” row. |
| `terminalContent` | `@Composable () -> Unit` | placeholder | Slot filled by the terminal module (§6). |
| `desktopSurfaceContent` | `@Composable () -> Unit` | placeholder | Slot filled by the desktop module (§7). |

## 4. State data classes (all defined locally in this module)

### `StartUiState`
`rootfsInstalled: Boolean`, `rootfsSizeBytes: Long?` (`null` = unknown),
`rootfsVersion: String?`, `deviceModel`, `androidVersion`, `androidSdk`,
`abi` (last four default from `Build`). Derived: `primaryActionLabel` =
“Install Linux” / “Open Linux”.

Host duties: detect the installed rootfs (size from its directory, version
from its release file) and produce this state. Size formatting
(`formatBytes`) is provided here.

### `InstallerUiState`
`phase: InstallerPhase` (`Idle, Downloading, Verifying, Extracting, Done, Error`),
`progress: Float` (0..1 of the current phase), `downloadedBytes: Long`,
`totalBytes: Long?`, `downloadSpeedBytesPerSecond: Long?`,
`errorMessage: String?`, `failedStepIndex: Int?`,
`steps: List<InstallerStep>` (defaults to the Download/Verify/Extract list
for the phase — override only for custom steps).
Derived: `isActive`, `isDone`, `isError`.

Suggested mapping from the installer engine:

| Engine event | UiState |
|---|---|
| start | `phase = Downloading`, byte counts as they arrive |
| periodic tick | same phase + `downloadSpeedBytesPerSecond` (smoothed) |
| checksum ok | `phase = Verifying` → `Extracting` (+ extract progress) |
| finished | `phase = Done` (steps all done), then host updates `StartUiState` |
| failure | `phase = Error`, `errorMessage = …`, `failedStepIndex = 0/1/2` |

### `SettingsUiState`
`edition: Edition` (`Full`/`Lite`), `gpuDriver: GpuDriver`
(`Auto`/`Turnip`/`Software`), `screenScale: Float` (0.75..1.5, slider snaps
in 0.05 steps), `languageLabel: String`.

Persist by enum **name** (never ordinal), e.g. DataStore keys
`edition="Full"`, `gpu_driver="Turnip"`, `screen_scale=1.25`.
`languageLabel` is display-only; the shell follows the system locale.

## 5. Linux tab routing (`LinuxDestination.Auto`)

Installer is shown when any of these holds: `installerState == null` with no
rootfs installed, install active, or install in error. Otherwise (installed,
idle/done) the terminal host is shown. Pin with `Installer`/`Terminal` for
tests/previews or host-driven navigation.

## 6. Terminal slot contract

`terminalContent` receives a bounded surface (fills the glass card).
Requirements for the terminal module:

- Keep the session in a ViewModel/store **outside** the composable: the
  slot leaves composition when the user switches tabs and rebinds on return.
- Treat `onClearTerminal` as “clear the visible buffer”.
- No assumptions about background colour — draw your own terminal colours.

Until a terminal module exists, the default `TerminalPlaceholderContent`
shows a simple placeholder.

## 7. Desktop slot contract

`desktopSurfaceContent` receives the full surface area; the shell draws the
mock floating toolbar (Keys / Paste / Full / Kill) over the bottom centre.
The desktop module:

- Fills all available space; anything under the toolbar area may be obscured.
- Implements the four toolbar callbacks in the host (keyboard toggle,
  clipboard sync, fullscreen, session kill) — the shell only reports taps.
- Owns session lifecycle; leaving the tab disposes the surface composable.

Until a desktop module exists, the default `DesktopPlaceholderContent`
shows a simple placeholder.

## 8. Screen signatures (usable standalone, e.g. in tests)

```kotlin
StartScreen(state, onInstallOrOpenClick, modifier)
InstallerScreen(state, onCancel, onRetry, modifier)
TerminalScreen(modifier, title, subtitle, onClearClick: (() -> Unit)?, content)
DesktopScreen(modifier, title, subtitle, onKeyboardClick, onClipboardClick,
              onFullscreenClick, onKillClick, surfaceContent)
DesktopGlassToolbar(onKeyboardClick, onClipboardClick, onFullscreenClick, onKillClick, modifier)
SettingsScreen(state, onStateChange, modifier, onLicensesClick, onThirdPartyNoticesClick)
GlassNavBar(items: List<GlassNavItem>, selectedIndex, onTabSelected, modifier)
```

Glass helpers (`com.archbox.shell.theme`): `GlassCard`, `GlassButton`,
`GlassToolbarButton`, `GlassSegmentedControl<T>`, `Modifier.liquidGlass`,
`GlassPalette`/`LocalGlassPalette`. All default to a 28dp corner (999dp =
pill), a translucent fill, a hairline border and a specular top edge.

## 9. Notes / limitations

- Translucency only — no backdrop blur, so it works on minSdk 26 with no
  Android-version branches.
- Icons come from `material-icons-extended` (declared by this module).
- The shell contains no business logic: installing, rootfs detection,
  persistence, licenses UI and session control all live in `MainActivity`
  or the future modules, adapted to the UiState types above.
- Previews for every screen are included in the screen files.
