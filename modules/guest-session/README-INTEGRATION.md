# guest-session — integration

Manages Arch guest processes for the app. Package `com.archbox.session`, sources in
`src/main/java/com/archbox/session/`:

| File | Role |
|---|---|
| `GuestEnv.kt` | Pure env-map builder (no Android, no I/O). Unit-testable on any JVM. |
| `GuestSessionManager.kt` | Interactive session + provisioning, via injected `GuestLauncher`. |
| `GuestForegroundService.kt` | Foreground service pinning the process (framework APIs only). |
| `AndroidStorageLinks.kt` | `~/Android` symlink in the guest home + storage permission helpers. |

## Dependencies

No AndroidX is needed by this module's code (framework `Service`/`Notification`, and
`context.checkSelfPermission`). The app may use only:

```kotlin
dependencies {
    implementation("androidx.core:core-ktx:1.13.1")          // allowed, not required here
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4") // lifecycleScope in host UI
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1") // required by GuestSessionManager
}
```

Assumes `minSdk 26` (NotificationChannel, `java.nio.file`, FGS types, `checkSelfPermission`).
Adjust versions to the app's catalog as usual.

## Wiring

```kotlin
// App / session owner (any lifecycleScope / application scope):
val rootfs = File(filesDir, "rootfs")                       // Arch rootfs on internal storage
val waylandRuntimeDir = File(cacheDir, "wayland-runtime")   // app-private, shared with compositor

val guestEnv = GuestEnv(
    rootfs = rootfs,
    waylandRuntimeDir = waylandRuntimeDir,
    shimPath = File(rootfs, "usr/local/lib/libarchbox-shim.so").absolutePath, // -> LD_PRELOAD, optional
    pulseServer = audioConfig.pulseServer,                  // optional, from audio config
)

val manager = GuestSessionManager(launcher = nativeGuestLauncher, guestEnv = guestEnv)

// Keep the process alive first, then start/own the session:
GuestForegroundService.onStoppedCallback = {
    appScope.launch { manager.stop() }                      // must be non-blocking
}

lifecycleScope.launch {
    AndroidStorageLinks.prepareAndroidLink(rootfs)          // ~/Android -> /storage/emulated/0
    GuestForegroundService.start(this@MainActivity)
    val shellPid = manager.startShell()                     // /bin/bash -l -i
    val results = manager.runProvisioningCommands(
        listOf(
            listOf("pacman", "-Syu", "--noconfirm"),
            listOf("systemctl", "enable", "example.service"),
        )
    )
    // manager.state / manager.currentPid are StateFlows — collect from UI with repeatOnLifecycle
}

// Shutdown (user action or service stop):
lifecycleScope.launch { manager.stop() }                    // SIGTERM, grace, SIGKILL, reap
GuestForegroundService.stop(context)
```

For a dynamic env (e.g. the Pulse server changes at runtime), use the primary
constructor with a lambda instead of a fixed `GuestEnv`:

```kotlin
val manager = GuestSessionManager(nativeGuestLauncher) {
    guestEnv.copy(pulseServer = audioConfig.pulseServer).build()
}
```

## Environment built by `GuestEnv.build()`

Pure function of its input; `extra` is applied last and wins over every built-in key.

| Key | Value | Notes |
|---|---|---|
| `PATH` | `/usr/local/bin:/usr/bin:/bin` | Guest paths, translated by the native layer. |
| `HOME` | `<rootfs>/home/archbox` | `<rootfs>` + `homeInsideGuest` (default `/home/archbox`). |
| `TMPDIR` | `<rootfs>/tmp` | |
| `LANG` | `C.UTF-8` | |
| `WAYLAND_DISPLAY` | `wayland-0` | Socket *name*, not a path. |
| `XDG_RUNTIME_DIR` | `<waylandRuntimeDir>` (absolute Android path) | **Exemption: passed through verbatim, never path-rewritten** (no rootfs prefix); the socket lives in that Android dir shared with the host compositor. |
| `LD_PRELOAD` | `<shimPath>` | Omitted when `shimPath` is null/blank. |
| `ARCHBOX_ROOT` | `<rootfs>` (absolute) | |
| `DISPLAY` | `:0` | Optional; omit by passing `display = null`. |
| `PULSE_SERVER` | from audio config | Omitted when null/blank. |

## Native launcher contract (`GuestLauncher`)

Implemented by the native module and injected; this module execs nothing itself.

- `exec(argv, env, cwd): Int` — start `argv` (guest paths resolved inside the rootfs),
  apply `env` verbatim (incl. the `XDG_RUNTIME_DIR` exemption), return pid > 0 without
  blocking until termination.
- `kill(pid, signal): Boolean` — SIGTERM=15 / SIGKILL=9 escalation is driven by the manager.
- `isAlive(pid): Boolean` — polled during stop escalation.
- `waitFor(pid): Int` — blocks until reaped; 0..255 normal exit, `128+signal` when killed.

All four may block: the manager calls them only on `Dispatchers.IO`.

## Threading

- `startShell()`, `startProgram()`, `stop()`, `runProvisioningCommands()` are `suspend`
  and safe to call from any dispatcher; every native call inside runs on
  `Dispatchers.IO` (injectable for tests). **Never call a `GuestLauncher` on the main thread.**
- `stop()` polls `isAlive` every 100 ms across SIGTERM grace (3 s) → SIGKILL grace (2 s);
  returns the exit code, or `-1` (`EXIT_NOT_REAPED`) if the pid survives SIGKILL+grace
  (pid stays tracked; retry `stop(pid)`).
- Provisioning runs strictly sequentially; a failing command does not abort the rest
  unless `stopOnFailure = true`. Results carry pid + exit code (`-1`/`-1` + error when a
  command never started).
- `state` / `currentPid` are `StateFlow`s: mutate nothing, just collect (UI via
  `repeatOnLifecycle`). Starting a second interactive session while one is alive throws
  `IllegalStateException`.

## Storage links & permissions

```kotlin
when (val r = AndroidStorageLinks.prepareAndroidLink(rootfs)) {
    AndroidLinkResult.Created, AndroidLinkResult.AlreadyCorrect,
    AndroidLinkResult.RecreatedStaleLink -> Unit // ~/Android -> /storage/emulated/0 ready
    is AndroidLinkResult.Conflict -> /* real file/dir at ~/Android; nothing deleted, resolve manually */
    is AndroidLinkResult.Failed -> /* e.g. no symlink support: use a native bind-mount instead */
}

if (!AndroidStorageLinks.hasAllFilesAccess(context)) {
    AndroidStorageLinks.openAllFilesAccessSettings(context) // or start allFilesAccessIntent() from an Activity
}
```

`hasReadMediaPermission()` / `readMediaPermissionsToRequest()` cover the API 33+
`READ_EXTERNAL_MEDIA` vs legacy `READ_EXTERNAL_STORAGE` split, but scoped storage means
All Files Access is what actually exposes arbitrary `/storage/emulated/0` paths to the guest.

## Foreground service & manifest

`GuestForegroundService` is `START_STICKY`, posts an ongoing low-importance notification,
calls `startForeground` immediately on start, and does **not** stop itself in
`onTaskRemoved` — the session survives task swipe-away until `stop()` is called.
Its FGS importance tier is what keeps the process out of the cached-app freezer /
phantom-process killer. It does not own the session manager; bridge shutdown through
`GuestForegroundService.onStoppedCallback` (non-blocking, e.g. launch `manager.stop()`).

```xml
<uses-permission android:name="android.permission.FOREGROUND_SERVICE" />
<!-- SWITCHING (targetSdk 35): default is specialUse. To use dataSync instead, replace
     the permission/type below with FOREGROUND_SERVICE_DATA_SYNC / "dataSync",
     remove the <property> element, and set EXTRA_FGS_TYPE (or the SWITCHING branch
     in GuestForegroundService.resolveForegroundServiceType) accordingly. -->
<uses-permission android:name="android.permission.FOREGROUND_SERVICE_SPECIAL_USE" />
<uses-permission android:name="android.permission.POST_NOTIFICATIONS" />
<!-- <uses-permission android:name="android.permission.READ_EXTERNAL_MEDIA" /> if not using All Files Access -->

<application>
    <service
        android:name="com.archbox.session.GuestForegroundService"
        android:exported="false"
        android:foregroundServiceType="specialUse">
        <property
            android:name="android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE"
            android:value="Arch guest session must keep running while the user interacts with guest apps" />
    </service>
</application>
```

`specialUse` vs `dataSync`: `specialUse` requires a Play Console declaration justifying
the subtype (`PROPERTY_SPECIAL_USE_FGS_SUBTYPE`) but has no runtime cap; `dataSync` is
time-capped on Android 15 (aggregate daily limits), after which the process can be
killed — hence `specialUse` is the default here. `POST_NOTIFICATIONS` is a runtime
permission on API 33+; request it from the hosting UI.

## Lifecycle

1. Prepare storage link + permissions (foreground UI, user-granted).
2. `GuestForegroundService.start(...)` — start while the app is foreground or otherwise
   FGS-eligible (Android 12+ restricts background FGS starts; if start is rejected, surface
   that to the user rather than retrying in a loop). The service calls `startForeground`
   immediately in `onStartCommand`.
3. `manager.startShell()` / `startProgram(...)` from a coroutine scope. Only one
   interactive session at a time.
4. Provisioning is independent of the interactive session and may run beforehand.
5. Shutdown: `manager.stop()` (SIGTERM → SIGKILL escalation, exit code returned), then
   `GuestForegroundService.stop(...)`. If the system kills/restarts the sticky service,
   `onStoppedCallback` fires from `onDestroy`; the app layer decides whether to restart
   the session — the service itself never starts guest processes.
