# M1-TODO — remaining M1 integration, by dependency order

Updated 2026-12-30 (staging copy in `modules/m2-docs/`). Facts are from the
integrated tree `E:\linux arm\app\src\main\` as read on 2026-12-30. Items go
top-down: do not start the next one until the previous is green. Acceptance
commands are kept with each item; on-device criteria use
`modules/tests/on-device/` scripts.

## Status summary

| # | Item | State |
| --- | --- | --- |
| 1 | Pin rootfs SHA/size/URL | ✅ done (code + live download verified) |
| 1b | Strip-1 tarball handling | ✅ done (code) |
| 1c | hwdb mask path + pacman sandbox keys | ✅ done (code; device acceptance in #7) |
| 2 | Wire installer completion in host | ✅ done (host↔installer plugged) |
| 3 | Provision guest commands execution in flow | ⬜ remaining (plans/runner exist, not invoked) |
| 4 | PTY bash via guest loader + terminal slot | ⬜ remaining (modules exist, slot placeholder) |
| 5 | Trap Tier0 answers | ✅ code done — **not device-tested** |
| 6 | Desktop labwc first frame + desktop slot | ⬜ remaining (host exists, slot placeholder) |
| 6b | Glass real blur | ⬜ deferred to m1-glass fix |
| 7 | Device end-to-end install run | ⬜ remaining |

## 1. Pin rootfs — ✅ DONE — owner: `installer`

- [x] Pinned in `app/.../installer/RootfsInstaller.kt:30-38`:
  `DEFAULT_ROOTFS_URL` = versioned proot-distro v4.34.2 asset
  `archlinux-aarch64-pd-v4.34.2.tar.xz` (never a `latest` redirect),
  `PINNED_ROOTFS_SHA256_HEX` =
  `dabc2382ddcb725969cf7b9e2f3b102ec862ea6e0294198a30c71e9a4b837f81`,
  `PINNED_ROOTFS_SIZE_BYTES` = `163_892_644`.
  Source: `docs/pinned-rootfs.md` (GitHub release-asset digest + `HEAD`
  Content-Length; live re-verification 2026-12-30: downloaded, hash
  matched, `PASS`, copy deleted; script `verify-pin.ps1`).
- [x] Installer fails closed on unpinned config by design
  (`InstallerConfig`, `RootfsInstaller.kt:66-76`); defaults now pass the pin.

### 1b. Strip-1 — ✅ DONE (code)

- [x] `InstallerConfig.stripFirstComponent = true`
  (`RootfsInstaller.kt:90`; comment `:86-89`: proot-distro tarballs wrap
  everything under `archlinux-aarch64/`), applied in extraction
  (`stripFirstComponentIfNeeded` `:828-829`, `stripFirstComponent` `:1113`).
  This supersedes `docs/m1-research-report.md` §2.4, which described the
  older no-strip state.

### 1c. hwdb + sandbox fixes — ✅ DONE (code; device proof in #7)

- [x] Sandbox: `ProvisionerConfig.pacmanOptions` =
  `DisableSandboxFilesystem`, `DisableSandboxSyscalls`
  (`app/.../installer/Provisioner.kt:33-37`). Note: bare keys, as written
  by the provisioner; research (`m1-research-report.md` §1.3) verified the
  keys exist in pacman 7.1 and suggested `= yes` — bare-vs-`= yes`
  acceptance is still to be proven by a `pacman -Syu` on device (#7).
- [x] hwdb mask: first entry is the real shipped path
  `usr/share/libalpm/hooks/25-systemd-hwdb.hook` (systemd 263-1),
  legacy names kept harmless (`Provisioner.kt:38-44`). Supersedes the
  wrong paths flagged in `m1-research-report.md` §1.5.
- [x] File steps run inside install: `RootfsInstaller.kt:367-371` calls
  `provisioner.apply(...)` under `config.runProvisioning` (default true).

## 2. Wire installer completion — ✅ DONE — owner: `shell` (host) + `installer`

- [x] Live host in the entry point: `MainActivity` creates the host via
  `createArchBoxHost(applicationContext)` and shows `MainActivityHost`
  (`app/.../app/MainActivity.kt:16,23`); `host.close()` on destroy unless
  changing configuration (`:28-31`).
- [x] `RootfsInstaller(filesDir)` factory with `stateListener` →
  `host.onEngineInstallerState`
  (`app/.../host/MainActivityHost.kt:149-155`).
- [x] Engine `InstallerState` → shell `InstallerUiState` mapping incl. a
  4th "Provision rootfs" step (`app/.../host/ArchBoxHost.kt`,
  `InstallerUiStateMapper`, `buildSteps`/`provisioningLabel`).
- [x] `startState.rootfsInstalled` driven by real detection:
  `LaunchedEffect(host) { host.refreshRootfs() }`
  (`MainActivityHost.kt:92-94`) over `<filesDir>/archroot`
  (`ArchBoxHost.kt` `RootfsDetector`); install/retry/cancel wired
  (`MainActivityHost.kt:105-107` → `ArchBoxHost.startInstall/retryInstall/cancelInstall`,
  IO dispatcher + `SimpleCancellationToken`).
- [x] On `Ready`: start state flipped to installed and re-detected for
  size/version (`ArchBoxHost.onEngineInstallerState`).
- Acceptance (host wiring): app builds and launches on device (see README,
  V2352A / Android 16, screenshots). Full install-to-`Ready` on a clean
  device rootfs remains part of #7.

## 3. Provision guest commands execution in flow — ⬜ REMAINING — owner: `session` (+ `native-loader`)

- [ ] Execute the guest provisioning commands **in the install/host flow**,
  after `Ready` (or as an explicit post-install step): order from
  `Provisioner.guestCommands()` / `provision/ProvisionPlan.kt` —
  `pacman-key --init` → `pacman-key --populate archlinuxarm` →
  `useradd --create-home --shell /bin/bash --groups wheel archbox` →
  `usermod --lock archbox`. (For the proot-distro tarball the keyring is
  pre-populated at build, `docs/m1-research-report.md` §2.4 — re-running
  is harmless.) File steps already run in install (#1c).
- [x] Building blocks exist (not yet invoked from the flow):
  `NativeGuestLauncher` implements `GuestLauncher` over
  `NativeLoader.execGuest` (`session/adapter/NativeGuestLauncher.kt:63,177`),
  `GuestSessionManager.runProvisioningCommands`
  (`session/GuestSessionManager.kt:200`), and a fail-fast
  `ProvisionRunner`/`ProvisionExecutor` (`provision/ProvisionRunner.kt`,
  `provision/ProvisionExecutor.kt:154`). Grep of `host/` and `app/` shows
  no construction/call site — that call site is this item.
- [ ] `GuestEnv` from `Ready.rootfsDir` with
  `waylandRuntimeDir = File(filesDir, ".wayland-rt")` (contract with
  `WaylandSession`, see architecture.md), `shimPath` decided (#4),
  `ARCHBOX_EXEMPT_PREFIX=<filesDir>/.wayland-rt` in `extra` if needed.
- Acceptance (in guest, via launcher once wired):
  ```bash
  pacman-key --list-keys   # archlinuxarm keyring visible
  id archbox               # wheel group, home /home/archbox
  sudo -n true             # passwordless sudo from sudoers.d/archbox
  ```
  Host: every provisioning exit code 0 in order; non-zero stops the flow
  and is diagnosable via `NativeLoader.lastError()`.

## 4. PTY bash + terminal slot — ⬜ REMAINING — owner: `terminal` (+ `native-loader`, `session`, `shell`)

- [x] Module-level pieces exist: `TermSession` + `NativePty`
  (`terminal/`), `GuestPtyLauncher` (`terminal/GuestPtyLauncher.kt`),
  `TerminalHost` binding a session into the shell slot
  (`terminal/host/TerminalHost.kt:99`), `TerminalSessionFactory`
  (`terminal/host/TerminalSessionFactory.kt`).
- [ ] **Slot not plugged:** `MainActivity` passes no `terminalContent`
  override to `MainActivityHost`, so the default
  `TerminalPlaceholderContent()` shows (`host/MainActivityHost.kt:85`);
  `ArchBoxApp` defaults the same way (`shell/ArchBoxApp.kt:91`).
  `MainActivity.kt:12-14` still says terminal/desktop slots are
  "plugged in during M1/M4 integration (placeholders until then)".
- [ ] Verify the PTY path goes through the guest loader
  (`ld-linux` + `GuestEnv`), not the host-`execvp` path in
  `app/src/main/cpp/pty.c` `forkExecOnPty` (flagged in the old
  architecture doc); session must live outside the composable so it
  survives tab switches.
- [ ] Shim delivery: decide `LD_PRELOAD` path — CMake `libarchshim.so`
  from `nativeLibraryDir` vs copied
  `<rootfs>/usr/local/lib/libarchbox-shim.so` (test name in
  `ReferencePathRewrite.kt`); set `ARCHBOX_EXEMPT_PREFIX`.
- Acceptance:
  ```powershell
  .\gradlew.bat :app:testDebugUnitTest   # 76 executions green, no regression
  ```
  ```bash
  # inside the guest terminal:
  echo hello; uname -a; id; bash --version | head -1
  # canonical: modules/tests/on-device/check-bash.sh -> RESULT: PASS (check-bash)
  ```

## 5. Trap Tier0 answers — ✅ CODE DONE, ⬜ NOT DEVICE-TESTED — owner: `m1-trap` (native-loader)

- [x] Tier0 implemented in the integrated tree
  (`app/src/main/cpp/loader/trap.c`, `arch_trap_default_answer`):
  identity getters/setters with cached fake ids (`ARCHBOX_IDS`),
  `capget/capset` fakes, `uname` pass-through+patch, privileged ops
  (`mount`, `umount2`, `pivot_root`, module/kexec family) `-EPERM`,
  `unshare`/`setns` `-EPERM` (deliberately not fake-success),
  `clone3` `-ENOSYS` (glibc/musl fall back to `clone()` — correct),
  `seccomp` `-EINVAL`, `chroot` fake-root no-op, `prctl` subset,
  SIGSYS sequester in `rt_sigaction`/`rt_sigprocmask`. Design record:
  `docs/m1-trap.md` (implemented-vs-TODO table).
- [ ] Remaining TODOs from `docs/m1-trap.md` (not Tier0-blocking):
  `mknod/mknodat` still `-ENOSYS` (device `-EPERM` + FIFO placeholder
  TODO), fake-success `mount` for guest-local tmpfs under `$ARCHBOX_ROOT`
  TODO, `clone3` emulation TODO.
- [ ] **Device smoke test still owed** (`docs/m1-trap.md` "Untested on
  device"): guest `id`, `uname -a`, `capsh --print`, setuid drops,
  `pacman -Syu` start; check `arch_trap_is_installed()` / `archbox-trap nr=`
  log lines — a silent no-op when seccomp is unavailable is an
  environment defect, not success. Trap install points: loader (pre-exec)
  and shim constructor (post-exec); filter survives exec, handler does not.
- Acceptance: as above on device + #4 regression (`check-bash.sh` PASS).

## 6. Desktop labwc first frame + desktop slot — ⬜ REMAINING — owner: `wayland` (+ `shell`)

- [x] Host pieces exist: `WaylandSession` (`wayland/WaylandSession.java`)
  used by `desktop/DesktopHost.kt:112`, `GuestDesktopStarter`
  (`desktop/GuestDesktopStarter.kt`).
- [ ] **Slot not plugged:** `MainActivity` passes no
  `desktopSurfaceContent` override → default `DesktopPlaceholderContent()`
  (`host/MainActivityHost.kt:86`); toolbar callbacks
  (keyboard/clipboard/fullscreen/kill) default to no-ops (`:79-82`).
- [ ] Attach `WaylandSession` in the desktop slot (`cfg.logDir` set) and
  launch the guest compositor (`/usr/bin/labwc` direct exec — no
  `labwc.service` exists, `docs/m1-research-report.md` §1.6) as a Wayland
  client with `WAYLAND_DISPLAY=wayland-0`,
  `XDG_RUNTIME_DIR=<filesDir>/.wayland-rt` (exactly the dir `wnwayland`
  listens in; fixed socket `wayland-0`).
- [ ] Wire toolbar: keyboard → `WaylandSession.sendKey`, clipboard
  round-trip, fullscreen, kill → `GuestSessionManager.stop()`;
  `onFirstFrame` as readiness signal (`FIRST_FRAME_TIMEOUT_MS=60_000`).
- Acceptance:
  ```bash
  WAYLAND_DISPLAY=wayland-0 weston-info 2>&1 | head -20   # or wl-info
  ```
  ```powershell
  adb logcat -s WaylandSession:V | Select-String 'session started|first frame'
  ```
  Manual: Desktop tab shows labwc's first frame, window moves,
  touch/keyboard arrive; `modules/tests/on-device/check-wayland.sh` →
  `RESULT: PASS`.

### 6b. Glass real blur — ⬜ DEFERRED to m1-glass fix

- [ ] Integrated glass (`shell/theme/Glass.kt:83-121`, `liquidGlass`) is
  translucent fill + hairline border + specular highlight only — no
  `RenderEffect` blur. Real backdrop blur exists only in staging
  `modules/m1-glass-upgrade/` (`ArchGlass.kt` `createBlurEffect`) and is
  **not integrated**; do not claim blur in UI docs until the m1-glass fix
  lands and is device-checked (API 31+ `RenderEffect` guard included there).

## 7. Device end-to-end install run — ⬜ REMAINING — owner: `tests` (+ all above)

- [ ] Full run on a clean rootfs on at least one target device
  (Android 13+; separately verify exec/mmap from `filesDir` and the
  vendor seccomp policy): `adb install -r` → install to `Ready` →
  provision guest commands (#3) → PTY bash (#4) → trap smoke (#5) →
  `pacman -Q` / transaction → labwc first frame (#6) → clipboard round-trip.
  Launch-only verification is done (V2352A / Android 16, screenshots in
  `screenshots/`); this item is the guest e2e run, which has not happened.
- [ ] Record every finding (trap log, exit codes, `NativeLoader.lastError`)
  in the checklist sign-off; breaking syscalls/paths feed the next #5
  iteration instead of being silently omitted. On-device scripts:
  `modules/tests/on-device/check-bash.sh`, `check-pacman.sh`,
  `check-wayland.sh`, `check-net.sh`.
- Acceptance:
  ```bash
  adb logcat -c
  adb shell am start -n com.archbox.app/.app.MainActivity
  sh check-bash.sh; sh check-pacman.sh; sh check-wayland.sh; sh check-net.sh
  ```
  M1 closes when all four print `RESULT: PASS`, guest `pacman -Syu` runs
  natively (no proot), and unit tests stay 76/76 green.
