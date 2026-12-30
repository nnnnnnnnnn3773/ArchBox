# m1-host — integration (staging, not yet wired)

Compose-friendly host controller between the integrated shell
(`com.archbox.shell.ArchBoxApp` in `app/`), the installer engine
(`modules/installer`, package `com.archbox.installer`) and
`SharedPreferences`. Package `com.archbox.host`. **Pure Kotlin/Compose —
no new dependencies** beyond what `app/build.gradle.kts` already declares
(coroutines-android, lifecycle-runtime-ktx 2.8.4, Compose/Material3).

This folder is staging only: nothing here is compiled until the main
session copies the two `.kt` files into the app (e.g.
`app/src/main/java/com/archbox/host/`) and applies the `MainActivity`
diff in §2. No `gradle` was run for this staging drop.

## 1. Files

| File | Contents |
|---|---|
| `ArchBoxHost.kt` | `ArchBoxHost` (the three `StateFlow`s, install run/cancel/retry, settings plumbing, engine-state entry point); `InstallerUiStateMapper` (pure engine→shell mapping); `SharedPrefsArchBoxSettingsStore` (+ `ArchBoxSettingsStore` seam); `RootfsDetector`/`RootfsDetection` (marker check + capped size walk). |
| `MainActivityHost.kt` | `MainActivityHost(...)` composable wiring `ArchBoxApp` to a host; `createArchBoxHost(context, installerConfig)` factory wiring settings + `filesDir/archroot` detection + installer `stateListener`. |
| `README-INTEGRATION.md` | This file. |

## 2. Exact diff vs current `MainActivity`

Current `app/src/main/java/com/archbox/app/MainActivity.kt` (23 lines) is
the M0 skeleton: `ArchBoxTheme { ArchBoxApp() }` with all defaults. Replace
the whole file with:

```diff
 package com.archbox.app
 
 import android.os.Bundle
 import androidx.activity.ComponentActivity
 import androidx.activity.compose.setContent
 import androidx.activity.enableEdgeToEdge
-import com.archbox.shell.ArchBoxApp
+import com.archbox.host.ArchBoxHost
+import com.archbox.host.MainActivityHost
+import com.archbox.host.createArchBoxHost
 import com.archbox.shell.theme.ArchBoxTheme
 
-// ArchBox shell host. Installer/terminal/desktop engines (modules/*) are
-// wired into ArchBoxApp callbacks and slots during M1-M4 integration;
-// placeholder slots keep the shell fully navigable at M0.
 class MainActivity : ComponentActivity() {
+
+    // One host per activity instance; survives recomposition, recreated on
+    // process death (flows re-seed from SharedPreferences + disk detection).
+    private val host: ArchBoxHost by lazy { createArchBoxHost(applicationContext) }
+
     override fun onCreate(savedInstanceState: Bundle?) {
         super.onCreate(savedInstanceState)
         enableEdgeToEdge()
         setContent {
             ArchBoxTheme {
-                ArchBoxApp()
+                MainActivityHost(host = host)
             }
         }
     }
+
+    override fun onDestroy() {
+        // The host scope runs installs; don't cancel it for a mere config
+        // change (rotation) — a fresh activity instance makes a fresh host,
+        // and the old one's scope is left to finish/cancel cooperatively.
+        if (!isChangingConfigurations) host.close()
+        super.onDestroy()
+    }
 }
```

That is the entire change to get a working install flow (subject to §6,
pinned config). To plug the terminal/desktop modules when they land, pass
the slots/callbacks — they are plain parameters of `MainActivityHost`, so
this file is the only place that changes:

```kotlin
MainActivityHost(
    host = host,
    terminalContent = { TerminalView(/* terminal module */) },
    desktopSurfaceContent = { DesktopSurface(/* desktop module */) },
    onClearTerminal = { /* clear visible terminal buffer */ },
    onDesktopKeyboardClick = { /* toggle soft keyboard */ },
    onDesktopClipboardClick = { /* push clipboard into session */ },
    onDesktopFullscreenClick = { /* desktop module fullscreen */ },
    onDesktopKillClick = {
        lifecycleScope.launch { guestSessionManager.stop() } // suspend, IO inside
    },
    onLicensesClick = { openLicenses() },
    onThirdPartyNoticesClick = { openNotices() },
)
```

Non-null `onInstallOrOpenClick` / `onCancelInstall` / `onRetryInstall` /
`onSettingsChange` parameters similarly replace the host defaults
(`host.onInstallOrOpenClick()`, `host.cancelInstall()`, `host.retryInstall()`,
`host.onSettingsChange(...)`); omit them to keep host behaviour.

Manual construction (custom pinned config, custom engine, tests):

```kotlin
val host = ArchBoxHost(
    settingsStore = SharedPrefsArchBoxSettingsStore.create(applicationContext),
    archrootDir = File(filesDir, RootfsInstaller.ROOTFS_DIR_NAME),
    installerFactory = {
        RootfsInstaller(
            filesDir = filesDir,
            config = InstallerConfig(
                url = PINNED_URL,
                pinnedSha256Hex = PINNED_SHA256,
                expectedSizeBytes = PINNED_SIZE,
            ),
            stateListener = host::onEngineInstallerState, // <-- required, see §6
        )
    },
)
```

(For a self-referencing factory like the above, prefer the
`createArchBoxHost(context, installerConfig)` factory function — it solves
the chicken-and-egg with an `AtomicReference` indirection. The factory is
only invoked on IO by the first `startInstall()`.)

## 3. State mapping: engine `InstallerState` → shell `InstallerUiState`

Pure logic in `InstallerUiStateMapper.map(engine, previous, speed, provisioningSeen)`;
`ArchBoxHost.onEngineInstallerState` additionally computes the smoothed
download speed and tracks whether provisioning has been seen. Shell steps
are the default Download/Verify/Extract list (`defaultInstallerStepsFor`)
unless noted.

| Engine event | Shell `phase` | `progress` | Bytes / speed | Steps |
|---|---|---|---|---|
| `Idle` | `Idle` | 0 | reset | default (all Pending) |
| `Downloading(downloaded, total)` | `Downloading` | `fraction` (0 if total unknown) | `downloadedBytes`, `totalBytes` (`null` if engine total ≤ 0), EMA-smoothed `downloadSpeedBytesPerSecond` (α=0.3, first sample `null`) | step 0 Active |
| `Verifying(verified, total)` | `Verifying` | `verified/total` | downloaded kept from previous Downloading (verified count only as fallback), total carried over | step 0 Done, step 1 Active |
| `Extracting(entries, currentEntry)` | `Extracting` | 0 (engine has no total — see §6) | downloaded/total carried over, speed `null` | steps 0–1 Done, step 2 Active (`currentEntry` is not surfaced: the shell contract has no field for it) |
| `Provisioning(step)` | `Extracting` (shell has no Provisioning phase) | 0 | carried over | steps 0–2 Done, **4th step Active**: `Provision rootfs: …` with friendly labels for `pacman-conf`/`mirrorlist`/`mask-hwdb-hook`/`sudoers`/`guest-commands`, raw name otherwise |
| `Ready(result)` | `Done` | 1 | `result.downloadedBytes/totalBytes`, speed `null` | all Done (+ 4th Done if provisioning seen); host also flips `StartUiState.rootfsInstalled = true` and re-detects size/version async |
| `Failed(error)` | `Error` | previous progress | carried over, speed `null` | per `failedStepIndex`: Downloading→0, Verifying→1, Extracting→2, after provisioning→3 (4th step Failed). `errorMessage`: `CancellationException` → `"Installation cancelled."`, else `error.message` or the exception class name |

Notes:

- Linux-tab routing stays the shell's `LinuxDestination.Auto` job:
  installer shows while not installed / active / error; terminal otherwise.
- `installerState` flow is `null` until the first `startInstall()` or
  engine emission — the shell treats `null` + not installed as installer.
- Speed resets on any byte regression (resume/restart), on terminal
  states, and on each `startInstall()`.

## 4. Rootfs detection (`RootfsDetector`)

`ArchBoxHost.refreshRootfs()` (suspend, IO internally) runs
`RootfsDetector.detect(candidate)` where candidate is `archrootDir`
preferred, else `rootfsDir`, else no-op:

1. **Installer layout:** `<archroot>/current` marker (the installer's
   atomic generation pointer) must parse to `gen-<n>` that exists and
   contains `etc`, `usr/bin`, `etc/pacman.conf` — checked lexically with
   `NOFOLLOW_LINKS`, so guest symlinks count without host resolution.
   A stale/corrupt marker or missing generation means *not installed*,
   even if orphan generations remain.
2. **Direct layout fallback:** the candidate itself rootfs-shaped (same
   required paths); generation parsed from a `gen-<n>` name if present.
3. **Size:** iterative walk, never follows symlinks (no descend, no target
   bytes), capped at **20,000 entries** (`maxRootfsWalkEntries`). Cap
   exceeded or an unreadable directory → `sizeBytes = null`
   ("installed, size unknown"), never a partial sum.
4. **Version:** `VERSION_ID` from `<rootfs>/etc/os-release`, else `gen-<n>`.

`RootfsDetector.isInstalled(candidate)` is the cheap marker-only check
(same blocking-I/O rules). `StartUiState` device fields are untouched —
they default from `Build` in the shell type.

## 5. Settings persistence

`SharedPrefsArchBoxSettingsStore` — file `archbox_settings`, written with
`apply()` on every `onSettingsChange`:

| Key | Stored value | Fallback on missing/corrupt |
|---|---|---|
| `edition` | `Edition.name` (`Full`/`Lite`) | `Edition.Full` |
| `gpu_driver` | `GpuDriver.name` (`Auto`/`Turnip`/`Software`) | `GpuDriver.Auto` |
| `screen_scale` | float, clamped to the shell slider range (0.75–1.5); NaN/infinite → 1.0 | 1.0 |

Enum **names**, never ordinals. `languageLabel` is display-only per the
shell contract and is not persisted (blank input falls back to the shell
default label in the flow).

## 6. Threading rules

| API | Thread rule |
|---|---|
| Collect `host.startState / installerState / settingsState` | Main (Compose). `MainActivityHost` uses `collectAsStateWithLifecycle()` — no new dep: lifecycle 2.8.4 is declared and `androidx.compose.ui:ui` carries lifecycle-runtime-compose at compile scope. Fallback if that transitive ever vanishes: `collectAsState()`. |
| `host.onEngineInstallerState(engine)` | **Any thread.** This is the installer's `stateListener`: it fires on the install background thread. Mapping + speed update are lock-guarded; only `StateFlow` writes happen there. On `Ready` it flips `rootfsInstalled` immediately and launches the size/version re-detection on the host IO scope. |
| `host.startInstall() / retryInstall() / cancelInstall() / onInstallOrOpenClick()` | Any thread (button handlers on main are fine) — they only launch/cancel a coroutine/token and return immediately. Single-install guard: a second `startInstall()` while running returns `false`. |
| `RootfsInstaller.install(token)` | **Blocking — never main.** The host runs it via `withContext(ioDispatcher)`. Cancellation is cooperative (`SimpleCancellationToken`, checked between chunks/entries/steps); cancelling the coroutine alone does not stop the blocking call, which is why `close()` cancels the token first. |
| `host.refreshRootfs()` / `RootfsDetector.*` | Blocking file I/O. `refreshRootfs()` dispatches to IO itself (call from `LaunchedEffect`/`lifecycleScope`); call `RootfsDetector` directly only off main. |
| `host.onSettingsChange(state)` / store `load()`/`save()` | Any thread. `save()` is `apply()` (async disk); `load()` is the in-memory map read done once in the host constructor. |
| `host.close()` | Once, when the host is discarded for good (not on config change — see the §2 diff). Cancels token + scope. |
| Terminal/desktop slots | The slot composables are disposed when the user leaves the tab (shell `AnimatedContent`). Keep terminal/desktop session state outside the composable and rebind on return — same contract as the shell README. Drive `GuestSessionManager` from a coroutine scope (`startShell()`/`stop()` are suspend and hop to IO internally); never block main on a `GuestLauncher`. |

Known limitations / main-session TODOs:

- **Pin the rootfs asset.** `createArchBoxHost`'s default `InstallerConfig()`
  is the installer's unpinned placeholder; `startInstall()` then surfaces
  `Failed(UnpinnedChecksumException)` (fail-closed, by design). Pass a
  pinned `InstallerConfig` (versioned URL + SHA-256 + exact size) before
  release — see the installer module README.
- **The engine must report back.** `startInstall()` only produces UI
  updates if the factory's `RootfsInstaller` was built with
  `stateListener = host::onEngineInstallerState` (as `createArchBoxHost`
  does). A factory that forgets it leaves the UI at the optimistic
  `Downloading` state the host publishes on start.
- **Extracting progress is indeterminate in disguise.** The engine emits
  entry counts without a total, and the shell renders `Extracting`
  determinate from `progress`; the host therefore publishes 0. Fix belongs
  upstream (engine total or a shell indeterminate-progress flag) — the
  step spinner still signals activity meanwhile.
- **Brief size/version gap after install:** on `Ready`, `rootfsInstalled`
  flips true with size/version `null` until the async IO refresh lands.
- **Config-change edge:** the §2 diff keeps the old host alive across
  rotation (`isChangingConfigurations`), but the *new* activity instance
  builds a new host and collects from it; an install started pre-rotation
  keeps running under the old (still-tracked) engine/host pair and its
  emissions go to the old flows. If rotation-mid-install matters, hoist
  the host into a ViewModel (out of scope for this drop) — do not change
  the `close()` rule above without it.
