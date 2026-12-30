# M1 service staging — GuestForegroundService controller + session bridge

Staging only (`modules/m1-service/`). Nothing here is wired into `app/` yet and
no new dependencies are introduced: framework APIs plus
`kotlinx.coroutines`, which the app already depends on
(`app/build.gradle.kts`: `implementation(libs.kotlinx.coroutines.android)`).

| File | Package | Role |
| --- | --- | --- |
| `GuestServiceController.kt` | `com.archbox.session.service` | Idempotent start/stop/status facade over the existing `GuestForegroundService` |
| `SessionServiceBridge.kt` | `com.archbox.session.service` | Refcounted glue: `GuestSessionManager.state` (+ provisioning leases) → service on/off + notification text |
| `manifest-snippet.xml` | — | Verified service/permission declaration for targetSdk 34 (delta: none, see below) |

## Real FGS API used (verified in `app/.../session/GuestForegroundService.kt`)

- Companion: `start(context)`, `stop(context)`, `isRunning: AtomicBoolean`,
  `onStoppedCallback: (() -> Unit)?`, `ACTION_START/STOP`, `EXTRA_FGS_TYPE`,
  `CHANNEL_ID`, `NOTIFICATION_ID = 4711`.
- **No notification-text setter.** Text is hardcoded in the private
  `buildNotification()` and rebuilt on every `onStartCommand`.
  `GuestServiceController.updateStatus()` works around this by re-posting via
  `NotificationManager.notify(NOTIFICATION_ID, …)` with an identical builder.
  After a *fresh* start the FGS posts its default text asynchronously, so the
  bridge re-applies the status once `isRunning` flips (generation-guarded).
  Clean fix later (in `app/`, out of scope here): teach the FGS an
  `EXTRA_STATUS_TEXT`.
- **FGS-type trap:** the FGS defaults to `specialUse` on API 34+, but the
  integrated manifest declares `dataSync` (platform rejects a mismatch).
  `GuestForegroundService.start()` cannot pass a type, so the controller sends
  the same intent plus the existing hook `EXTRA_FGS_TYPE = DATA_SYNC`
  (API 29+). Do not call `GuestForegroundService.start()` directly on API 34+.
- `onTaskRemoved` deliberately does **not** stop the service;
  `onDestroy` fires `onStoppedCallback` (must stay non-blocking).

## Manager lifecycle used (verified in `GuestSessionManager.kt`)

`state: StateFlow<SessionState>` — `Idle`, `Running(pid, argv)`,
`Stopping(pid)`, `Stopped`, `Failed(message)`; `pid` snapshot is non-null in
`Failed` only when the process survived SIGKILL+grace. `stop()` escalates
SIGTERM (3 s grace) → SIGKILL (2 s grace) → reap. One interactive session at a
time. `runProvisioningCommands()` does **not** touch `state`, hence the
bridge's explicit provisioning leases.

## Integration (app owner, ~15 lines)

1. Copy the two `.kt` files to `app/src/main/java/com/archbox/session/service/`.
   Manifest: **no change** (see snippet header — already declares
   `FOREGROUND_SERVICE_DATA_SYNC` + `foregroundServiceType="dataSync"`,
   targetSdk 34).
2. In `Application.onCreate`, with a process-lifetime scope:

```kotlin
val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
SessionServiceBridge.attach(applicationContext, guestSessionManager, appScope)
// optional: SessionServiceBridge.detach(stopService = true) on teardown
```

   `attach` installs `onStoppedCallback` (→ launches `manager.stop()`) only if
   the host has not already set one.
3. Wrap provisioning/install: `SessionServiceBridge.withProvisioning(ctx) { manager.runProvisioningCommands(...) }`
   (shows `Linux: установка rootfs…`).
4. Start the shell from a **foreground activity** (Android 12+ rule below).
   The bridge reacts to `Running` automatically: service on,
   `Linux: bash running · pid N`. `manager.stop()` → `Stopped` → last lease
   released → service stops, notification removed.

## Sequence: start shell → service → kill → stop

```mermaid
sequenceDiagram
    participant UI as Activity (foreground)
    participant B as SessionServiceBridge
    participant C as GuestServiceController
    participant FGS as GuestForegroundService
    participant M as GuestSessionManager
    UI->>B: withProvisioning { runProvisioningCommands(...) }
    B->>C: startIfGuestRunning("Linux: установка rootfs…")
    C->>FGS: startForegroundService (EXTRA_FGS_TYPE=dataSync)
    FGS->>FGS: startForeground(id=4711, dataSync) within ~5 s
    B->>C: updateStatus("Linux: установка rootfs…") (deferred re-apply)
    M-->>B: (provisioning emits no state)
    B->>C: provisioningFinished → stop (if no shell lease)
    UI->>M: startShell()
    M-->>B: state = Running(pid, [/bin/bash, -l, -i])
    B->>C: startIfGuestRunning / updateStatus("Linux: bash running · pid N")
    UI->>M: stop()
    M-->>B: Stopping(pid) → Stopped
    B->>C: last lease released → stop()
    C->>FGS: stopService → onDestroy → onStoppedCallback → manager.stop() (no-op)
```

Kill paths: (a) normal — UI `stop()` above; (b) user swipes the task —
`onTaskRemoved` is a no-op, guest + service keep running until explicit stop;
(c) system/user stops the FGS — `onDestroy` callback launches `manager.stop()`,
whose `Stopped` emission makes the bridge release the lease (already stopped,
idempotent).

## Phantom process killer (why the FGS exists)

Since Android 12 (API 31) the platform kills *phantom* processes: children of
cached/bound-cached apps that exceed resource limits are SIGKILLed **without
warning** (signal 9; visible afterwards as `SIGNALED` in `dumpsys activity
exit-info`). A proot/chroot shell is exactly such a child — when the user
homes away, the host app drops to cached importance and the kernel targets its
children first. A running foreground service pins the host process at
foreground-service importance, out of the cached tier the killer hunts, which
is why the FGS — not a wakelock — is the mechanism. It is a strong signal, not
a guarantee: force-stop, OEM battery killers, and (for targetSdk 35 builds)
Android 15's aggregate daily `dataSync` FGS quota can still end the process
— see the FGS class KDoc for the `specialUse` switch trade-off.

## Android 12+ background-start restriction

API 31+ (targetSdk ≥ 31): `startForegroundService` from the background throws
`ForegroundServiceStartNotAllowedException` (an `IllegalStateException`).
The controller catches it and returns `StartResult.Blocked` — start **only**
from a foreground activity / during foreground session start (the bridge's
normal path: `startShell()` is invoked from the visible UI). A background
start attempt leaves the guest unpinned and exposed to the phantom killer;
the bridge logs it (`GuestBridge`) instead of crashing. API 34+ additionally
requires the manifest type + `FOREGROUND_SERVICE_DATA_SYNC` match (handled
above) and `startForeground()` promptly (~5 s, the FGS does this in
`onStartCommand`).

## Test procedure (device/emulator)

```bash
adb shell dumpsys activity services com.archbox.app      # before: nothing
# install rootfs / start shell from the UI, then:
adb shell dumpsys activity services com.archbox.app | grep -A8 GuestForegroundService
#   expect: foreground=true, foregroundServiceType=dataSync
adb shell dumpsys notification --noredact | grep -A6 archbox_guest_session
#   expect: "Linux: b
...[truncated 2119 chars]