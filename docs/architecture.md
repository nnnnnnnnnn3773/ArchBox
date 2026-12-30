# ArchBox — architecture (M1, integrated tree)

Updated 2026-12-30 (staging copy in `modules/m2-docs/`). Source of truth:
the integrated tree `E:\linux arm\app\src\main\` — host shell in
`shell/app/host`, engines in `installer/session/terminal/wayland/audio/
provision/desktop/resolver`, native in `app/src/main/cpp/{loader,
waylandcomp,audio}` + `pty.c`. Env/socket values were cross-checked
against `session/GuestEnv.kt`, `wayland/WaylandSession.java`,
`waylandcomp/src/compositor.c`, `installer/RootfsInstaller.kt`,
`installer/Provisioner.kt`, `audio/AudioBridge.kt`.

Legend for the wiring diagram and the plugged/placeholder table:
**PLUGGED** = reached from the real entry point (`MainActivity` →
`MainActivityHost` defaults); **EXISTS, NOT PLUGGED** = code is in the
tree but `MainActivity`/`MainActivityHost` pass no override, so the
running UI shows the placeholder; **SEAM** = interface/stub only.

## M1 wiring (host → installer → provision → session → loader/pty → guest)

```
Android app (app uid, no root)
+------------------------------------------------------------------------+
| PLUGGED: MainActivity -> createArchBoxHost -> MainActivityHost         |
|   Start | Linux(Installer|Terminal slot) | Desktop slot | Settings     |
+-------+------------------+-------------------+--------------------------+
        |                  |                   |
        | PLUGGED          | EXISTS, NOT       | EXISTS, NOT PLUGGED
        v                  | PLUGGED           v
+----------------+  +------------------+  +-------------------------------+
| installer      |  | session          |  | wayland host                  |
| RootfsInstaller|  | GuestEnv.build() |  | WaylandSession (SurfaceView)  |
| + Provisioner  |  | GuestSessionMgr  |  | via desktop/DesktopHost.kt    |
| (file steps)   |  | NativeGuest-     |  +---------------+---------------+
+-------+--------+  | Launcher         |                  |
        | gen-N/    +--------+---------+        wayland-0 socket (unix)
        | current            | exec/wait/kill             ^
        v                    v                            |
+------------------+  +------------------+     guest Wayland client -------+
| provision: guest |  | archloader / PTY |     WAYLAND_DISPLAY=wayland-0   |
| commands         |  | loader.c / pty.c |     XDG_RUNTIME_DIR=            |
| NOT IN FLOW yet  |  +--------+---------+     <filesDir>/.wayland-rt      |
+------------------+           |                                       |
                               v                                       |
                        +------------------+                           |
                        | guest: ld-linux  |  bash / labwc / pacman ---+
                        | + libarchshim    |
                        | + seccomp trap   |
                        +------------------+

audio SEAM (not plugged): AudioBridge -> libarchaudio AAudio sink;
guest sees only PULSE_SERVER=unix:<...>/pulse/native (daemon = M7 TODO)
```

Desktop Wayland flow (intended, once the slot is plugged — see table):

1. `WaylandSession.attach()` creates `<filesDir>/.wayland-rt` and on
   `surfaceCreated` calls
   `WaylandCompositor.nativeStartWithSurface(surface, runtimeDir, ...)`
   (`wayland/WaylandSession.java`).
2. Native `wnwayland` (`waylandcomp/src/compositor.c`) unlinks stale
   `wayland-0{,.lock}` and listens on the fixed socket name `wayland-0`
   in that directory; the guest compositor (`/usr/bin/labwc`, direct
   exec — there is no `labwc.service`, `docs/m1-research-report.md` §1.6)
   connects as a Wayland client with `WAYLAND_DISPLAY=wayland-0` and
   `XDG_RUNTIME_DIR=<filesDir>/.wayland-rt`; frames are presented to the
   host `Surface`, input returns via `WaylandSession.sendTouch/sendKey/
   sendPointer*`.
3. **Join contract:** whoever builds `GuestEnv` must pass exactly
   `File(filesDir, ".wayland-rt")` as `waylandRuntimeDir`, or env and
   the listening compositor diverge. Today nobody in the entry-point
   path builds `GuestEnv` (M1-TODO #3/#6).

## Plugged vs placeholder — per current entry point (read 2026-12-30)

Evidence: `app/.../app/MainActivity.kt` (calls
`MainActivityHost(host = host)` with **no** slot overrides, `:23`;
comment `:12-14` says slots are plugged in during M1/M4) and
`app/.../host/MainActivityHost.kt` defaults (`:85-86` placeholders,
`:79-82` no-op toolbar callbacks).

| Link | State | Evidence |
| --- | --- | --- |
| MainActivity → host (`createArchBoxHost`, `host.close()`) | **PLUGGED** | `app/MainActivity.kt:16,23,28-31` |
| Host → installer (detect, install/retry/cancel, state mapping) | **PLUGGED** | `host/MainActivityHost.kt:92-94,105-107,149-155`; `host/ArchBoxHost.kt` (`RootfsDetector`, `InstallerUiStateMapper`, `startInstall`) |
| Installer → Provisioner **file steps** | **PLUGGED** | `installer/RootfsInstaller.kt:367-371` (`provisioner.apply` when `runProvisioning`) |
| Provision guest commands in flow | **EXISTS, NOT PLUGGED** | Descriptors `Provisioner.guestCommands()`; `provision/ProvisionPlan.kt`, `ProvisionRunner.kt`, `ProvisionExecutor.kt:154`; no call site in `host/` or `app/` |
| Session (`GuestSessionManager` + `NativeGuestLauncher` → `NativeLoader.execGuest`) | **EXISTS, NOT PLUGGED** | `session/GuestSessionManager.kt`, `session/adapter/NativeGuestLauncher.kt:177`; not constructed from entry point |
| PTY terminal in UI | **EXISTS, NOT PLUGGED** | `terminal/TermSession.kt`, `terminal/host/TerminalHost.kt`; slot default `TerminalPlaceholderContent` (`host/MainActivityHost.kt:85`, `shell/ArchBoxApp.kt:91`) |
| Wayland desktop in UI | **EXISTS, NOT PLUGGED** | `wayland/WaylandSession.java`, used at `desktop/DesktopHost.kt:112`; slot default `DesktopPlaceholderContent` (`host/MainActivityHost.kt:86`), toolbar callbacks no-op (`:79-82`) |
| Native loader + shim + trap (guest exec path) | code integrated, reached only via session above | `cpp/loader/{loader.c,pathshim.c,trap.c}`; LD_PRELOAD delivery decision open (M1-TODO #4) |
| Audio | **SEAM** | `audio/AudioBridge.kt` `pulseDaemonStarted=false` until M7; `cpp/audio/` AAudio sink |
| Glass UI | translucent fill only, **no real blur** | `shell/theme/Glass.kt:83-121`; real `RenderEffect` blur only in staging `modules/m1-glass-upgrade/` (deferred, M1-TODO #6b) |

## Components

| Component | What it does | Where (integrated) |
| --- | --- | --- |
| Installer | Download (resume/Range), SHA-256+size gate vs the pin (`docs/pinned-rootfs.md`), tar-slip-safe `tar.xz` extract with strip-1 (`stripFirstComponent`, default true), generations, atomic `current`. Fails closed unpinned | `installer/RootfsInstaller.kt` |
| Provisioner | Host file steps (pacman.conf `DisableSandboxFilesystem`+`DisableSandboxSyscalls`, mirrorlist, hwdb-hook mask → `/dev/null` at `usr/share/libalpm/hooks/25-systemd-hwdb.hook`, sudoers 0440) + *descriptors* for guest commands (`pacman-key --init/--populate archlinuxarm`, `useradd archbox`, `usermod --lock`). Does not execute guest commands itself | `installer/Provisioner.kt` |
| Guest session | `GuestEnv.build()`; `GuestSessionManager` (one interactive pid, SIGTERM→SIGKILL, `runProvisioningCommands`) over `GuestLauncher`; `NativeGuestLauncher` implements it over `NativeLoader.execGuest` with pipe capture (cwd unsupported — see its KDoc) | `session/GuestSessionManager.kt`, `session/GuestEnv.kt`, `session/adapter/NativeGuestLauncher.kt` |
| Provision runner | Fail-fast ordered execution of plan descriptors with per-command timeouts/tolerated failures | `provision/ProvisionPlan.kt`, `ProvisionRunner.kt`, `ProvisionExecutor.kt` |
| Native loader | `arch_exec_guest`: `<root>/lib/ld-linux-aarch64.so.1 --library-path <root>/usr/lib:<root>/lib <root><program> args...`, env whitelist, trap installed pre-exec. JNI `NativeLoader.execGuest/killGuest/waitGuest/lastError` | `cpp/loader/loader.c`, `NativeLoader.kt` |
| PTY | `forkExecOnPty`: setsid+TIOCSCTTY+dup2 slave; historically host `execvp` **bypassing ld-linux** — the guest-loader PTY path is M1-TODO #4. `TermSession`: reader/waiter threads, UTF-8, transcript cap 262144; `GuestPtyLauncher`/`TerminalHost` bind it to the shell | `cpp/pty.c`, `terminal/{NativePty,TermSession,GuestPtyLauncher}.kt`, `terminal/host/TerminalHost.kt` |
| Path shim | `libarchshim` (LD_PRELOAD): rewrite `/etc,/usr,/var,/home,/tmp` → `$ARCHBOX_ROOT/...` in `open/openat/stat/access`; exemptions: root itself + `ARCHBOX_EXEMPT_PREFIX`. Gaps: `statx/fstatat/openat2/execve/dlopen` | `cpp/loader/pathshim.c` |
| Seccomp trap | `SECCOMP_RET_TRAP` + SIGSYS handler, Tier0 answers (below); installed by loader pre-exec and reinstalled by shim post-exec (filter survives exec, handler doesn't) | `cpp/loader/trap.{c,h}` |
| Wayland host | Vendored `wnwayland` (read-only CronyX copy): xdg-shell, linux-dmabuf-v1, viewporter, presentation-time, pointer-constraints, relative-pointer, wlr-data-control, text-input-v3, color-management, desktop-v1, ahb-v1 | `cpp/waylandcomp/`, `wayland/WaylandSession.java` |
| Audio bridge | `libarchaudio` AAudio sink (48 kHz stereo s16le) + FIFO seam; `pulseaudio` daemon TODO(M7-3) | `audio/AudioBridge.kt`, `cpp/audio/` |
| UI shell | Compose navigation; terminal/desktop slots default to placeholders (see table); installer screen presentational, host maps engine state | `shell/*`, `app/MainActivity.kt`, `host/*` |

## Environment variables (guest) — per `GuestEnv.build()`

| Variable | Value | Note |
| --- | --- | --- |
| `PATH` | `/usr/local/bin:/usr/bin:/bin` | guest-absolute |
| `HOME` | `<rootfs>/home/archbox` | host-absolute (via `homeOnHost()`) |
| `TMPDIR` | `<rootfs>/tmp` | |
| `LANG` | `C.UTF-8` | |
| `WAYLAND_DISPLAY` | `wayland-0` | socket **name**, not a path |
| `XDG_RUNTIME_DIR` | caller's `waylandRuntimeDir` | verbatim exception, **no rootfs prefix**; must be `<filesDir>/.wayland-rt` under `WaylandSession` |
| `LD_PRELOAD` | `shimPath` if non-empty | caller must supply `libarchshim.so` path; delivery undecided (M1-TODO #4) |
| `ARCHBOX_ROOT` | `rootfs.absolutePath` | loader overwrites with its authoritative `root_norm` |
| `DISPLAY` | `:0` (nullable) | X11 later |
| `PULSE_SERVER` | param, or `AudioBridge.guestEnv()` → `unix:<guestSocketPath>` | unset without audio |
| `extra` | caller map, applied last | wins over built-ins |

Loader side (`loader.c build_env`): forwards only whitelist
`LANG, LC_ALL, TZ, TERM, ARCHBOX_TRAP_LOG_FD`, then caller pairs;
defaults `PATH=<root>/usr/bin:<root>/bin:/usr/bin:/bin`,
`LD_LIBRARY_PATH`, `HOME=<root>/root` apply only if the caller did not
set them (via `GuestEnv` all are set except, when null,
`LD_PRELOAD`/`PULSE_SERVER`).

Known shim/test divergence (from the previous architecture audit):
the test reference (`ReferencePathRewrite.kt`) exempts any path with a
`.wayland-rt` segment and explicit `/dev/null|zero|urandom`; the native
shim exempts only `ARCHBOX_EXEMPT_PREFIX` + root. Practical rule for
wiring: set `ARCHBOX_EXEMPT_PREFIX=<filesDir>/.wayland-rt`; the real
socket path sits outside the rewrite prefixes, but a future
`/tmp/...wayland-rt` path would be rewritten. Shim name in tests is
`.../rootfs/usr/local/lib/libarchbox-shim.so`; CMake builds
`libarchshim.so` into `nativeLibraryDir` — delivery is M1-TODO #4.

## Sockets

| Socket | Path | Owner / source |
| --- | --- | --- |
| Wayland | `<filesDir>/.wayland-rt/wayland-0` = `$XDG_RUNTIME_DIR/$WAYLAND_DISPLAY` | `wnwayland` (fixed name, unlinks stale); dir created by `WaylandSession` |
| PulseAudio | host `<filesDir>/pulse/native`; guest `unix:<guestRuntimeDir>/pulse/native` or host absolute | `AudioBridge.socketPath`; daemon TODO(M7-3) |
| Pulse FIFO/log | `<filesDir>/pulse-out.fifo`, `<filesDir>/pulse.log` | `AudioBridge.fifoPath/pulseLogPath` |
| D-Bus | `$XDG_RUNTIME_DIR/bus` | not raised (M6) |

All sockets are app-private. The shim does not rewrite socket paths
(`.wayland-rt` prefix is outside the rewrite list; see caveat above).

## Storage layout — per `RootfsInstaller`

```
<filesDir>/
  archroot/                      ROOTFS_DIR_NAME="archroot"
    current                      generation number, atomic rename
    gen-N/                       extracted rootfs (etc/, usr/, tmp/, home/archbox/)
    gen-N.meta                   generation/sha256/url/completedAtEpochMs
    downloads/rootfs.tar.xz      verified archive (reused on reinstall)
    downloads/rootfs.tar.xz.part Range-resume partial
  .wayland-rt/wayland-0          Wayland socket (WaylandSession)
  pulse/native, pulse-out.fifo, pulse.log   (audio seam; daemon TODO M7-3)
```

Rules: `current` flips only after download→verify→extract (strip-1)→
validate (`etc`, `usr/bin`, `etc/pacman.conf`)→provision (file steps);
failure deletes the new generation and leaves the previous one intact;
`pruneOldGenerations(keepNewest=1)` is explicit cleanup after session
validation. `~/Android` → `/storage/emulated/0` via
`AndroidStorageLinks.prepareAndroidLink` (`session/AndroidStorageLinks.kt`).

## Trap Tier0: status

- **Code done, not device-tested** (2026-12-30). Design record and
  implemented-vs-TODO table: `docs/m1-trap.md`. Integrated copy:
  `app/src/main/cpp/loader/trap.{c,h}`.
- Implemented: identity getters/setters with cached fake ids
  (default fake-root, persisted across exec via `ARCHBOX_IDS`),
  `getgroups/setgroups`, `capget/capset` fakes, `uname`
  pass-through+patch, `chroot` fake-root no-op, `prctl` subset,
  `rt_sigprocmask`/`rt_sigaction` SIGSYS protection (guest SIGSYS
  action sequestered, never installed).
- Refusals: `mount/umount2/pivot_root/delete_module/init_module/
  finit_module/kexec_load/kexec_file_load` and `unshare/setns` →
  `-EPERM` (never fake-success: a fake 0 would lie about isolation).
  `clone3` stays `-ENOSYS` (glibc/musl fall back to `clone()` —
  kernel-correct). `seccomp` → `-EINVAL`.
- Remaining TODOs (non-blocking): `mknod/mknodat` `-ENOSYS` kept
  (device `-EPERM` + FIFO placeholder TODO); fake-success `mount` for
  guest-local tmpfs under `$ARCHBOX_ROOT` TODO; `clone3` emulation TODO.
- If seccomp is unavailable, `arch_trap_install` returns 1 and the guest
  continues **without** a filter (graceful no-op) — this must be visible
  in logs (`archbox-trap nr=`), not read as "trap installed". Device
  smoke test owed (M1-TODO #5): guest `id`, `uname -a`, `capsh --print`,
  setuid drops, `pacman -Syu` start.

## Security notes

- **Guest == app uid.** A malicious package in the rootfs ≡ a malicious app.
- The trap is a compatibility mechanism, not a sandbox: no user-namespace
  isolation, and fake-root ids do not change real kernel credentials.
- Chromium/Chrome/Electron in the guest: `--no-sandbox` expected;
  conflicts with the trap are possible; unsupported by default.
- Sockets sit in app-private dirs under the same uid: reaching a socket
  == app privileges; Pulse `auth-anonymous` is acceptable only for that
  reason.
- Installer: pinned tarball only, fail-closed on empty pin
  (`UnpinnedChecksumException`; `allowUnpinnedSha256` is a dev-only
  hatch); tar-slip/symlink escapes rejected by the extractor; guest
  symlinks are never resolved on the host.
- Public release is blocked until `docs/licenses-audit.md` is closed.
