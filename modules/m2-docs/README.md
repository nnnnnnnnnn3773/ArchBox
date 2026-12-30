# ArchBox

Arch Linux ARM (`aarch64`) inside a regular Android app — no root, no VM,
no CPU emulation. Guest programs are native `arm64-v8a` processes of the
same app, started by ArchBox's own loader with a seccomp trap (path
translation into the rootfs view). Graphics: vendored host Wayland
compositor `wnwayland` (copy from CronyX, original untouched).

> Staging copy, 2026-12-30, in `modules/m2-docs/`; after review it becomes
> the root `README.md`. Russian version: [README.ru.md](README.ru.md).

**Pinned rootfs:** proot-distro `archlinux-aarch64-pd-v4.34.2.tar.xz`,
163,892,644 bytes, SHA-256
`dabc2382ddcb725969cf7b9e2f3b102ec862ea6e0294198a30c71e9a4b837f81`
(`docs/pinned-rootfs.md`; `app/src/main/java/com/archbox/installer/RootfsInstaller.kt:30-38`).

## Status (2026-12-30)

**M0 done, M1 integrated builds.** `versionName` is still `0.1.0-m0`
(`app/build.gradle.kts:16` — version bump not done yet), `minSdk 26`,
`targetSdk/compileSdk 34`, `arm64-v8a` only, NDK pinned `27.0.12077973`
(`app/build.gradle.kts:13-21,70`). Not a release.

Verified artefacts of the integrated tree:

- [x] `assembleDebug` builds; `app/build/outputs/apk/debug/app-debug.apk`
  is 17,024,364 bytes ≈ **16.2 MiB** (2026-12-30) with
  `lib/arm64-v8a/libarchbox.so`, `libarchpty.so`, `libarchloader.so`,
  `libarchshim.so`, `libarchaudio.so`, `libwnwayland.so`,
  `libwayland-server.so`, `libffi.so`.
- [x] Unit tests: **76 runs, 0 failures** — `GuestEnvTest` 11 +
  `PathRewriteTest` 65 (`app/build/test-results/testDebugUnitTest/TEST-*.xml`).
  Caveat: the tests pin *semantics* via reference mirrors in the test
  source set (`ReferencePathRewrite.kt`), not the production classes directly.
- [x] **Device-verified launch:** the app launches on a V2352A running
  Android 16; UI screenshots in `screenshots/archbox-start.png` and
  `screenshots/archbox-home.png`. This verifies install/launch/UI only —
  the guest end-to-end run below is still open.

## What is wired, what is not (honest list)

Plugged in at the entry point (`app/.../app/MainActivity.kt:16,23` →
`createArchBoxHost` + `MainActivityHost`):

- [x] Host ↔ installer: rootfs detection on entry
  (`MainActivityHost.kt:92-94`, `refreshRootfs` in
  `app/.../host/ArchBoxHost.kt`), install/retry/cancel callbacks mapped to
  `RootfsInstaller` (`MainActivityHost.kt:102-107`, factory at `:149-155`),
  engine states mapped to shell UI incl. a Provisioning step
  (`ArchBoxHost.kt` `InstallerUiStateMapper`).
- [x] Installer engine: download with resume, SHA-256/size gate against
  the pin above, tar-slip-safe `tar.xz` extraction with strip-1
  (`stripFirstComponent=true`, `RootfsInstaller.kt:90`),
  generations `gen-N` + atomic `current`.
- [x] Provisioner **file steps** run inside install
  (`RootfsInstaller.kt:367-371` calls `provisioner.apply`): `pacman.conf`
  sandbox keys (`DisableSandboxFilesystem` + `DisableSandboxSyscalls`,
  `Provisioner.kt:37`), mirrorlist, hwdb hook mask at the real shipped
  path `usr/share/libalpm/hooks/25-...hook` (`Provisioner.kt:38-44`),
  sudoers.
- [x] Engine modules exist in the tree: `GuestEnv`, `GuestSessionManager`
  + `NativeGuestLauncher` (`session/adapter/NativeGuestLauncher.kt`),
  `ProvisionRunner`/`ProvisionExecutor` (`provision/`), PTY
  (`TermSession`, `terminal/host/TerminalHost.kt`, `GuestPtyLauncher.kt`),
  Wayland host (`WaylandSession.java`, used by `desktop/DesktopHost.kt`),
  audio seam (`AudioBridge`, `pulseDaemonStarted=false` until M7).

**Not plugged into `MainActivity` yet** (the remaining M1 work,
[docs/M1-TODO.md](docs/M1-TODO.md)):

- [ ] Terminal slot: `MainActivity` passes no `terminalContent` override,
  so the default `TerminalPlaceholderContent` shows
  (`host/MainActivityHost.kt:85`; `shell/ArchBoxApp.kt:91`).
- [ ] Desktop slot: same — default `DesktopPlaceholderContent`
  (`MainActivityHost.kt:86`), desktop toolbar callbacks default to no-ops
  (`:79-82`). `WaylandSession`/`DesktopHost` are therefore not reachable
  from the running UI yet.
- [ ] Provisioning **guest commands** are not executed in the flow:
  `pacman-key --init/--populate`, `useradd`, `usermod --lock` exist as
  descriptors/plans (`Provisioner.guestCommands()`, `provision/ProvisionPlan.kt`,
  `ProvisionRunner.kt`), but nothing in the host/install path invokes them
  after `Ready`.
- [ ] Glass UI is translucent-fill only (alpha + border + specular,
  `shell/theme/Glass.kt:83-121`); real backdrop `RenderEffect` blur is
  deferred to the m1-glass fix (staging `modules/m1-glass-upgrade/`).
- [ ] No device end-to-end install run yet: clean install → guest
  provisioning commands → PTY bash → `pacman` transaction → labwc first
  frame has not been run on a device (`modules/tests/on-device/` scripts
  in `docs/M1-TODO.md` item 7).
- [ ] Seccomp trap Tier0 **code** is implemented in the integrated tree
  (`app/src/main/cpp/loader/trap.c`: fake ids, `-EPERM` privileged ops,
  `clone3` `-ENOSYS` fallback; see `docs/m1-trap.md`) but **not
  device-tested**.

## What this is / is not

- **Is:** Arch ARM rootfs in `files/archroot/gen-N`, native guest
  processes under the app uid, Wayland host on an Android `Surface`, PTY
  terminal.
- **Is not:** an emulator or VM, not PRoot (own loader + seccomp trap),
  not a sandbox (see Security in [docs/architecture.md](docs/architecture.md)).

## Build (this PC)

Scripts live in the project root and find the root themselves. Toolchain
is pinned to the local SDK (CronyX pattern; original untouched).

```powershell
# 1) Toolchain check (read-only)
powershell -ExecutionPolicy Bypass -File .\doctor.ps1
# 2) Debug build
.\assembleDebug.bat
# Output: app\build\outputs\apk\debug\app-debug.apk
```

Release: `.\assembleRelease.bat` (unsigned — no signing configured).
Unit tests (JVM, no device):

```powershell
.\gradlew.bat :app:testDebugUnitTest
```

| Component | Value / path |
| --- | --- |
| JDK 17 (Temurin 17.0.2) | local SDK `jdk-17.0.2` |
| Android SDK | local SDK `android-sdk` (`compileSdk 34`) |
| NDK | `27.0.12077973` (pinned in `app/build.gradle.kts`) |
| CMake | `<sdk>\cmake\3.22.1` |
| Gradle / AGP / Kotlin | 8.10.2 / 8.1.1 / 2.2.21 (wrapper + `gradle/libs.versions.toml`) |

## Architecture (short)

```
MainActivity -> MainActivityHost/ArchBoxHost --[PLUGGED]--> RootfsInstaller
  -> Provisioner (file steps) --[guest commands: NOT in flow yet]-->
  GuestSessionManager+NativeGuestLauncher -> loader/pty -> guest bash/labwc
guest Wayland client -> $XDG_RUNTIME_DIR/wayland-0 -> wnwayland -> SurfaceView
  (desktop slot still placeholder in MainActivity — see above)
```

Details, env/socket/storage tables:
[docs/architecture.md](docs/architecture.md).

## Roadmap

| Stage | Content | Status |
| --- | --- | --- |
| M0 | Gradle/Compose scaffold, arm64 APK, build scripts | **done** (76 tests, APK builds) |
| M1 | End-to-end integration: installer→provision→PTY bash→trap Tier0→labwc | **in progress** ([docs/M1-TODO.md](docs/M1-TODO.md)) |
| M2 | Rootfs installer/lifecycle as a product | engine wired, polish open |
| M3 | Terminal product | PTY/`TerminalHost` exist, slot not plugged |
| M4 | Wayland desktop MVP (labwc first frame) | host exists, slot not plugged |
| M5 | GPU Turnip/dmabuf | not started |
| M6 | systemd in guest | not started |
| M7 | Audio PulseAudio→AAudio | sink seam exists, daemon TODO |

## Documentation and licenses

- [docs/architecture.md](docs/architecture.md) — architecture and contracts.
- [docs/M1-TODO.md](docs/M1-TODO.md) — remaining M1 checklist by dependency order.
- [docs/pinned-rootfs.md](docs/pinned-rootfs.md) — pinned rootfs asset and update procedure.
- [docs/licenses-audit.md](docs/licenses-audit.md) — third-party licence audit.
  **Public release is prohibited until this audit is closed.**
- App code licence: **TBD by owner** (no `LICENSE` file yet).

ArchBox is not affiliated with Arch Linux or Arch Linux ARM.
