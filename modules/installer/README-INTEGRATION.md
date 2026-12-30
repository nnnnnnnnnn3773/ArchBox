# ArchBox installer module — integration notes

Pure Kotlin (+ Apache Commons Compress) first-run installer for an
Arch Linux ARM aarch64 rootfs inside the ArchBox Android app. It knows
nothing about Android UI or proot sessions: the app passes its private
`filesDir` as a plain `java.io.File`, runs installs on a background thread,
renders progress, and later executes the provisioner's guest-command
descriptors inside a proot session.

## Files

| File | Contents |
| --- | --- |
| `src/main/kotlin/com/archbox/installer/InstallerState.kt` | `InstallerState` sealed class (`Idle`, `Downloading`, `Verifying`, `Extracting`, `Provisioning`, `Ready`, `Failed`), `CancellationToken`/`SimpleCancellationToken`, installer exception types, shared filesystem helpers. |
| `src/main/kotlin/com/archbox/installer/RootfsInstaller.kt` | `InstallerConfig`, `RootfsInstaller` (download/resume → SHA-256 verify → tar.xz extraction → atomic generation switch), `ProgressCallback`, HTTP seam (`HttpConnectionFactory`). |
| `src/main/kotlin/com/archbox/installer/Provisioner.kt` | `Provisioner`/`ProvisionerConfig`: pure file provisioning (pacman.conf, mirrorlist, hwdb-hook mask, sudoers) plus `GuestCommand` descriptors (keyring init/populate, `useradd`). |

## ⚠ Before first release: pin the rootfs asset

The defaults in `RootfsInstaller.kt` are deliberately unusable placeholders:

- `DEFAULT_ROOTFS_URL` — `https://TODO-PIN.invalid/...`
- `PINNED_ROOTFS_SHA256_HEX` — empty
- `PINNED_ROOTFS_SIZE_BYTES` — `-1`

Replace all three with values taken from **one versioned** proot-distro
Arch Linux ARM aarch64 bootstrap release asset (never a floating "latest"
URL). Until then, `install()` fails closed with
`UnpinnedChecksumException` before any network traffic. Only set
`InstallerConfig.allowUnpinnedSha256 = true` for local development;
`install()` still records the actual SHA-256 in `InstallResult.sha256Hex`.

Release checklist: fetch the asset, record its size + SHA-256, commit them
in the same change as the URL, then smoke-test on a real aarch64 device
(exec bits, masked hook, first `pacman -Sy`).

## Dependencies (Gradle)

```kotlin
// app/build.gradle.kts (or the module hosting this package)
dependencies {
    implementation("org.apache.commons:commons-compress:1.26.1")
    // commons-compress XZ support needs XZ for Java at runtime; it declares
    // that dependency optionally, so depend on it explicitly:
    implementation("org.tukaani:xz:1.9")
}
```

- No coroutines/AndroidX dependency: the module is blocking and synchronous.
- `java.nio.file.Files` requires **minSdk 26+**.
- POSIX permissions are applied via NIO where the filesystem supports them
  (normal for app-private storage); otherwise exec/read/write fall back to
  `java.io.File` flags. setuid/setgid/sticky bits, ownership and real device
  nodes cannot be preserved by an unprivileged app process — see
  "Extraction caveats" below.

## Permissions (AndroidManifest)

```xml
<uses-permission android:name="android.permission.INTERNET" />
<!-- optional, only if the UI gates on connectivity -->
<uses-permission android:name="android.permission.ACCESS_NETWORK_STATE" />
```

No storage permission is needed: everything lives under app-private
`filesDir/archroot/`.

## Filesystem layout

```
<filesDir>/archroot/
  current                 marker: current generation number (atomic rename)
  gen-<n>.meta            generation metadata (sha256, url, timestamp)
  gen-<n>/                extracted + provisioned rootfs
  downloads/
    rootfs.tar.xz         verified archive (kept; reused on reinstall)
    rootfs.tar.xz.part    in-progress download (Range-resume point)
```

`current` is replaced only after download + size/SHA-256 verification +
extraction sanity checks + provisioning all succeed. The previous
generation stays live and untouched until then; call
`pruneOldGenerations()` once the session layer has validated the new
generation.

## Wiring to the app

Construction (app layer, e.g. a singleton or ViewModel factory):

```kotlin
val installer = RootfsInstaller(
    filesDir = context.filesDir,               // applicationContext.filesDir
    config = InstallerConfig(),                // defaults until pinned (above)
    provisioner = Provisioner(),               // or Provisioner(ProvisionerConfig(...))
    stateListener = { state -> /* post to UI state */ }
)
```

First-run gate — install only when nothing is current:

```kotlin
if (installer.currentRootfsDir() == null) {
    // run installer.install(...) on Dispatchers.IO / a worker thread
}
val rootfsDir: File = installer.currentRootfsDir()!! // hand to session manager
```

`install()` is blocking. Cancellation: keep a `SimpleCancellationToken` in
the ViewModel, call `cancel()` from the UI, and treat
`kotlin.coroutines.cancellation.CancellationException` / `InstallerState.Failed`
as "cancelled" (the `.part` download is kept for resume; a partial
generation is deleted). Reboot/process death mid-install is also safe:
`current` still points at the previous generation, and the next `install()`
resumes the `.part` download and/or re-verifies and reuses the cached
archive.

### Progress → UI

Two channels, both emitted on the install thread:

1. `InstallerState` (via `stateListener` or polling `installer.state`):
   - `Downloading(downloadedBytes, totalBytes)` — `totalBytes == -1L` means
     unknown; use `state.fraction` (null when unknown) for a determinate
     bar only when non-null, otherwise show an indeterminate spinner with
     a byte count (`Formatter.formatShortFileSize`).
   - `Verifying(verifiedBytes, totalBytes)`, `Extracting(entriesExtracted,
     currentEntry)`, `Provisioning(step)` — step names match
     `Provisioner.plannedSteps()`; show as a checklist.
   - `Ready(result)` / `Failed(error)` — terminal states. `Failed` with a
     `CancellationException` means the user cancelled.
2. `ProgressCallback` passed to `install(token, progressCallback)`:
   `(downloadedBytes, totalBytes)` per chunk, throttled by
   `InstallerConfig.downloadProgressMinIntervalMs` (default 100 ms, plus a
   final call). Use this if you want byte updates without state churn.

All UI updates must be posted to the main thread by the app layer (the
module never touches Android main-thread APIs).

Example with coroutines (app-side only):

```kotlin
viewModelScope.launch {
    val token = SimpleCancellationToken()
    cancelJob = token::cancel                    // wire cancel button here
    runCatching {
        withContext(Dispatchers.IO) {
            installer.install(token,
                progressCallback = ProgressCallback { downloaded, total -> /* _uiState */ })
        }
    }.onFailure { /* surface InstallerState.Failed */ }
}
```

### Configuration worth exposing in settings

- `InstallerConfig.url` / `pinnedSha256Hex` / `expectedSizeBytes` — the
  pinned release asset (above).
- `ProvisionerConfig.mirrors` — regional `Mirror(country, serverUrl)`
  entries (`$arch` = aarch64, `$repo` expanded by pacman). Defaults are
  US/EU/origin Arch Linux ARM mirrors; localise and verify them.
- `ProvisionerConfig.username` (default `"archbox"`), `userGroups`
  (default `wheel`), `keyringName` (default `archlinuxarm`).

## What the provisioner does

Pure file ops (host-side, atomic temp-file+rename writes, idempotent):

1. **pacman.conf** — ensures `DisableSandboxFilesystem` under `[options]`
   in `/etc/pacman.conf`, with an explanatory comment. Pacman's
   mount/user-namespace sandbox cannot work under proot; this option only
   skips that sandbox setup — signature checking (`SigLevel`) is untouched.
2. **mirrorlist** — writes `/etc/pacman.d/mirrorlist`: configured country
   mirrors first, then the bootstrap's own `Server =` lines as fallback.
3. **hwdb hook mask** — replaces
   `usr/share/libalpm/hooks/systemd-hwdb-update.hook` (and
   `usr/lib/systemd/systemd-hwdb-update.hook` when present) with a symlink
   to `/dev/null`, so pacman never runs systemd-hwdb helpers in the guest.
4. **sudoers** — writes `/etc/sudoers.d/<username>` (`<user> ALL=(ALL)
   NOPASSWD: ALL`, mode 0440) for passwordless sudo inside the guest.

Guest commands (descriptors only — the session manager executes them
inside proot as fake root, in order, before the first package operation):

```
pacman-key --init
pacman-key --populate archlinuxarm
useradd --create-home --shell /bin/bash --groups wheel archbox
usermod --lock archbox
```

Assumptions: the bootstrap contains the `archlinuxarm` keyring package and
the `sudo` package; the account password stays locked (sign-in is via the
ArchBox session, sudo is passwordless). If the bootstrap flavour lacks
`sudo`, install it from the session layer after the keyring steps.

## Session-manager responsibilities (not in this module)

- Bind-mount host `/dev`, `/proc`, `/sys` over the guest paths (the
  extracted `/dev` contains only placeholder files for device nodes).
- Execute `ProvisionReport.guestCommands` in order at first boot.
- Resolve the rootfs via `RootfsInstaller.currentRootfsDir()` on every
  session start rather than caching a generation path.
- Decide when to call `pruneOldGenerations()` (after a successful first
  session on the new generation).

## Extraction caveats

- **Tar-slip safe:** entries whose canonical path escapes the generation
  directory are rejected; symlinks are created verbatim (guest-absolute
  targets stay guest paths) and are never followed on the host during
  extraction or cleanup.
- **Preserved:** symlinks, hard links (byte-copy fallback where `link()`
  fails), Unix rwx bits, file mtimes.
- **Not preserved (impossible unprivileged):** ownership (files are owned
  by the app uid; proot fakes guest uids), setuid/setgid/sticky bits, and
  device nodes/FIFOs — the latter become empty placeholder files and are
  reported in `InstallResult.skippedSpecialEntries`; proot provides the
  real `/dev`.

## Download/verification behaviour

- Resume: the `.part` file's length drives a `Range: bytes=N-` request.
  `206` appends only when `Content-Range` starts exactly at `N`; `200`
  truncates and restarts (server ignored Range); `416` with a pinned size
  match means the `.part` is already complete, otherwise it is discarded.
- After transfer, pinned size is enforced, then SHA-256 is computed over
  the whole archive. Any mismatch deletes the bad file and aborts —
  extraction never runs on an unverified archive.
- Free space: `install()` refuses to start below
  `InstallerConfig.minFreeSpaceBytes` (default ~2.5 GiB,
  `MIN_FREE_SPACE_BYTES`) — check it in the UI beforehand with
  `installer.checkFreeSpace()` for a friendlier error.
- TLS: the default `HttpURLConnection` factory follows redirects over
  HTTPS; pin an `https://` URL.

## Testing seams

- `HttpConnectionFactory` — fake in-memory connections (status codes,
  `Content-Range` headers, chunked streams, mid-stream failures).
- `usableSpaceProvider` / `clockMs` constructor seams.
- `Provisioner` helpers `addPacmanOptions` / `buildMirrorlist` /
  `sudoersContent` are pure functions (`internal`, same-module tests).
- Everything operates on plain `File`s: point `filesDir` at a JUnit
  `@Rule TemporaryFolder` root and build tiny `.tar.xz` fixtures with
  commons-compress itself.
