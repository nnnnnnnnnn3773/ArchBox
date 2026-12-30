# M1 wiring research — Arch Linux ARM aarch64 layout, proot-distro tarball, NixBox trap Tier-1

Date of fetch: 2026-12-30. Method: webfetch on official upstream pages/raw files + read-only reading of integrated local code. No gradle run, no code modified except this report. Unfetched claims are marked **UNVERIFIED**; x86_64/`any`-verified claims applied to aarch64 are **VERIFIED (same-version) / INFERRED-aarch64**.

Versions seen: ALARM `glibc 2.43+r22+g8362e8ce10b2-2`, `pacman 7.1.0.r9.g54d9411-4`, `systemd 263-1`, `labwc 0.20.3-2`, `weston 16.0.93-1` (aarch64 pages). archlinux.org `filesystem 2025.10.12-1 (any)`, `systemd 263-1`, `labwc 0.20.3-2`, `weston 16.0.93-1`, `glibc 2.44+ (x86_64, slightly newer)`. proot-distro current `master` is a Python/OCI rewrite; task-named shell files 404 on master, verified at tag `v4.36.0` (§2.0). NixBox: `main`, `core/trap.c` + `core/sysv.c`.

Local Tier-0 code read:

- `E:\linux arm\app\src\main\cpp\loader\loader.c` — host `<root>/lib/ld-linux-aarch64.so.1`, argv `ld.so --library-path <root>/usr/lib:<root>/lib <root><program>`, defaults `LD_LIBRARY_PATH=<root>/usr/lib:<root>/lib`, `PATH=<root>/usr/bin:<root>/bin:/usr/bin:/bin`, `HOME=<root>/root`, `ARCHBOX_ROOT=<root>`.
- `E:\linux arm\app\src\main\cpp\loader\pathshim.c` — rewrites only `/etc /usr /var /home /tmp` for `open/openat/stat/access`; header gaps: `statx, fstatat, openat2, execve, dlopen`.
- `E:\linux arm\app\src\main\cpp\loader\trap.c/.h` — seccomp TRAP+SIGSYS skeleton; set `mount, umount2, unshare, pivot_root, delete_module, init_module, finit_module, kexec_load, kexec_file_load, clone3, mknod, mknodat`, **all `-ENOSYS`** currently.
- No summary under `modules\native-launch-research\` exists in this tree (glob: none). Nearest: `modules\native-loader\README-INTEGRATION.md`, `modules\rootfs-scripts\provision.sh`, `modules\installer\…\Provisioner.kt`/`RootfsInstaller.kt`. Discrepancies flagged in §1.5/§2.4/§4.

---

## 1. Arch Linux ARM aarch64 rootfs layout

Official rootfs: ALARM downloads lists ARMv8 AArch64 Multi-platform `http://os.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz`, rolling release via `pacman -Syu`. Source: https://archlinuxarm.org/about/downloads

ALARM package **pages** fetch fine; ALARM **file lists** (`/packages/aarch64/glibc/files` etc.) returned HTTP 500 on fetch day — **UNVERIFIED direct ALARM file lists**. Below uses same-version archlinux.org lists where noted.

### 1.1 Dynamic linker path

- Guest interpreter `/lib/ld-linux-aarch64.so.1` resolves to `/usr/lib/ld-linux-aarch64.so.1`. Evidence on official ALARM domain (forum `ldd` user post, weaker than package list): `/lib/ld-linux-aarch64.so.1 => /usr/lib/ld-linux-aarch64.so.1`. Source: https://archlinuxarm.org/forum/viewtopic.php?f=15&t=17257
- Arch x86_64 `glibc` list contains `usr/lib/ld-linux-x86-64.so.2`, no `ld-<version>.so` sibling in `usr/lib/`. Source: https://archlinux.org/packages/core/x86_64/glibc/files/ ; ALARM glibc page: https://archlinuxarm.org/packages/aarch64/glibc
- **UNVERIFIED:** whether `/usr/lib/ld-linux-aarch64.so.1` is a regular file/hardlink/symlink to `ld-*.so` (lists give no targets). **Wire by soname path only, never a versioned `ld-2.xx.so` name.**
- Current loader uses `/lib/...` host spelling (`loader.c:278`); works only if extraction preserves `<root>/lib -> usr/lib`. Local `RootfsInstaller.kt` preserves guest symlinks verbatim. Safer M1: try `<root>/usr/lib/ld-linux-aarch64.so.1` first, fallback `<root>/lib/ld-linux-aarch64.so.1`.

### 1.2 Merged-/usr

ArchWiki FAQ exact short quote: "`/bin`, `/sbin`, and `/usr/sbin` are symbolic links to `/usr/bin`, and `/lib` and `/lib64` are symbolic links to `/usr/lib`." Source: https://wiki.archlinux.org/title/Frequently_asked_questions

Corroborated by `filesystem 2025.10.12-1 (any)` list: non-directory entries `bin`, `lib`, `lib64`, `sbin`, `usr/lib64`, `usr/sbin`, `var/lock`, `var/run` beside real `usr/bin/`, `usr/lib/`. Source: https://archlinux.org/packages/core/any/filesystem/files/ — **VERIFIED Arch (`any`) / INFERRED ALARM**.

Implications: canonical programs are `/usr/bin/<prog>`; local default `startShell("/bin/bash")` (`GuestSessionManager.kt:107`) depends on host `<root>/bin->usr/bin` resolution — prefer `/usr/bin/bash`. `pathshim.c` deliberately does not rewrite `/bin`/`/lib` (consistent only because loader resolves `<root><program>` host-side; nested guest `execve` still bypasses rootfs — known local gap). aarch64 libdir is `/usr/lib`; do not add `/lib64`/`usr/lib64` to library-path.

### 1.3 pacman.conf [options] — sandbox keys exist

`pacman.conf(5)` (Pacman 7.1.0, https://man.archlinux.org/man/pacman.conf.5.en.txt) short quotes:

- `DisableSandbox` — "Completely disables the sandbox applied to the process of downloading files on Linux systems. Equivalent to jointly specifying DisableSandboxFilesystem and DisableSandboxSyscalls."
- `DisableSandboxFilesystem` — filesystem (Landlock) part of download sandbox; man: useful on Landlock failures on kernels without the feature.
- `DisableSandboxSyscalls` — syscall-filtering (seccomp) part; useful on seccomp failures.

**VERIFIED: `DisableSandboxFilesystem` exists** (ALARM pacman same version family: https://archlinuxarm.org/packages/aarch64/pacman). Other keys in same man: `HookDir` default `/etc/pacman.d/hooks` in addition to system `/usr/share/libalpm/hooks/`, later dirs take precedence, absolute paths with RootDir **not** prepended; `GPGDir` default `/etc/pacman.d/gnupg/`; `DBPath` default `/var/lib/pacman/`; `SigLevel` default `Required TrustedOnly` (do not weaken); `Architecture` (auto = `uname -m`).

Shipped `etc/pacman.conf` exists in pacman file list (https://archlinux.org/packages/core/x86_64/pacman/files/); its exact text / commented sandbox line is **UNVERIFIED** directly (GitLab raw bot-blocked). Indirect proof: proot-distro build uncomments it via `s/#DisableSandbox/DisableSandbox/` (§2.1).

**M1 recommendation:** host-side, before first download transaction, under `[options]`:

```ini
DisableSandboxFilesystem = yes
DisableSandboxSyscalls = yes
```

(or joint `DisableSandbox = yes`). Local modules set only the filesystem key (§1.5) — syscalls key is an M1 addition to verify on device. Signature checking unaffected. Note HookDir/DBPath/GPGDir/LogFile/CacheDir are guest-absolute and only work in Tier-0 because shim rewrites `/etc,/var,/usr` — keep those prefixes; any `/bin,/lib` rewrite addition needs `/dev` exemptions (§3).

### 1.4 systemd hwdb hook — real shipped path

`systemd 263-1` list (https://archlinux.org/packages/core/x86_64/systemd/files/; ALARM aarch64 page identical version https://archlinuxarm.org/packages/aarch64/systemd) contains short exact paths:

- `usr/share/libalpm/hooks/25-systemd-hwdb.hook`
- `usr/lib/systemd/system/systemd-hwdb-update.service`
- `usr/bin/systemd-hwdb`

**VERIFIED (same-version)/INFERRED-aarch64.** No shipped `/etc/pacman.d/hooks/25-systemd-hwdb.hook`; no `…/hooks/systemd-hwdb-update.hook`; no `usr/lib/systemd/systemd-hwdb-update.hook`.

Masking: (1) host-side replace `<root>/usr/share/libalpm/hooks/25-systemd-hwdb.hook` with symlink to `/dev/null` before first pacman run (re-mask after systemd upgrades overwrite it); (2) belt-and-braces also create `<root>/etc/pacman.d/hooks/25-systemd-hwdb.hook -> /dev/null` (same-name shadowing by HookDir precedence — **INFERRED**; empty-`/dev/null` hook acceptance by libalpm **UNVERIFIED**, test `pacman -Syu` on device).

### 1.5 Local discrepancies (fix in M1 wiring)

- `modules\installer\…\Provisioner.kt:34-37` masks `usr/share/libalpm/hooks/systemd-hwdb-update.hook` + `usr/lib/systemd/systemd-hwdb-update.hook` — **both wrong** (§1.4); current code masks nothing on systemd 263. Correct: `usr/share/libalpm/hooks/25-systemd-hwdb.hook`.
- `modules\rootfs-scripts\provision.sh:29` masks `/etc/pacman.d/hooks/25-systemd-hwdb.hook` — name right, override-dir location (§1.4 strategy 2).
- Sandbox: `Provisioner.kt` inserts bare `DisableSandboxFilesystem`; `provision.sh` writes drop-in `/etc/pacman.d/pacman.conf.d/99-archbox-no-sandbox.conf` plus `DisableSandboxFilesystem = yes` in main file. Neither sets syscalls key. Bare vs `= yes` acceptance **UNVERIFIED** from man alone; use `= yes`.
- Keyring: `Provisioner.kt` = `pacman-key --init` + `--populate archlinuxarm`; `provision.sh:69-70` = `--init archlinuxarm`. Man (https://man.archlinux.org/man/pacman-key.8.en.txt): `--init` "Ensure the keyring is properly initialized", `--populate` reloads from `/usr/share/pacman/keyrings`. No `--init <name>` semantics described — **use no-arg form** (matches proot-distro build).

### 1.6 labwc/weston systemd units

Same-version lists: `labwc 0.20.3-2` ships `usr/bin/labwc`, `usr/share/wayland-sessions/labwc.desktop`, exactly one systemd file `usr/lib/systemd/user/labwc-session.target` — **no `labwc.service`**. `weston 16.0.93-1` ships `usr/bin/weston`, `usr/share/wayland-sessions/weston.desktop`, `etc/pam.d/weston-remote-access`, **no systemd units at all**. Sources: https://archlinux.org/packages/extra/x86_64/labwc/files/ , https://archlinux.org/packages/extra/x86_64/weston/files/ , ALARM same versions: https://archlinuxarm.org/packages/aarch64/labwc , https://archlinuxarm.org/packages/aarch64/weston

**M1:** launch binaries directly (`/usr/bin/labwc` default); do not use `systemctl`. `labwc-session.target` only usable under a systemd user instance (Tier-0 has none; local `packages.txt`: systemd shipped not PID1, no logind/seat). Target contents **UNVERIFIED**. Both are seatd-capable per ALARM deps; nested/headless against host Wayland socket is the M1 path.

---

## 2. proot-distro bootstrap tarball (aarch64)

### 2.0 Version warning: master dead, tag v4.36.0 verified

Fetch 2026-12-30: `https://raw.githubusercontent.com/termux/proot-distro/master/distro-plugins/archlinux.sh` and `…/master/distro-build/archlinux.sh` → **404**. Current master (https://github.com/termux/proot-distro) is a Python OCI tool with no shell plugin/build dirs. Verified at tag `v4.36.0`:

- https://raw.githubusercontent.com/termux/proot-distro/v4.36.0/distro-plugins/archlinux.sh
- https://raw.githubusercontent.com/termux/proot-distro/v4.36.0/distro-build/archlinux.sh
- https://raw.githubusercontent.com/termux/proot-distro/v4.36.0/proot-distro.sh

Pin `v4.36.0`/release URLs, not master. Plugin at v4.36.0 points aarch64 at release v4.34.2 asset `archlinux-aarch64-pd-v4.34.2.tar.xz`, SHA-256 `dabc2382ddcb725969cf7b9e2f3b102ec862ea6e0294198a30c71e9a4b837f81`. Build script `dist_version="2025.12.01"`.

### 2.1 Build-time vs official tarball (distro-build/archlinux.sh, aarch64)

Start: official `http://os.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz`, extract ACLs/xattrs into `archlinux-aarch64/`. Then `unshare -mpf` + self-bind + bind `/dev,/proc,/sys`, `chroot`, in order (short exact strings):

1. Replace resolv.conf: `nameserver 1.1.1.1` (single line). **No restore in aarch64 branch — built tarball ships this** (install-time overwrites again, §2.2).
2. `pacman-key --init` (no arg), `pacman-key --populate archlinuxarm`.
3. `pacman -Rnsc --noconfirm linux-aarch64 linux-firmware` (remove kernel/firmware).
4. `pacman -Syu --noconfirm`.
5. `sed -i 's/#DisableSandbox/DisableSandbox/' …/etc/pacman.conf` — **after** `-Syu` (build host ran with sandbox enabled; phone does not).
6. Clear `var/cache/pacman/pkg/*`; archive `archlinux-aarch64-pd-${CURRENT_VERSION}.tar.xz` wrapping single top dir `archlinux-aarch64/`.

No fake-`/proc` baked in (host `/proc` bind only during build). Structure: **one leading directory**; installer defaults `TARBALL_STRIP_OPT=1`. Official ALARM tarball extracts at root (no strip).

### 2.2 Install-time (proot-distro.sh command_install, normal type)

Extract: `proot --link2symlink tar … --strip=1 --exclude='dev'` (dev discarded; hardlinks via `.l2s` store, not shared inodes). Host-side edits:

- `/etc/environment`: appends Android env vars + `LANG=en_US.UTF-8`, `MOZ_FAKE_NO_SANDBOX=1`, default `PATH=`, `PULSE_SERVER=127.0.0.1`, `TERM=`, `TMPDIR=/tmp`.
- PATH rewrite in `/etc/bash.bashrc`, `/etc/profile`, `/etc/login.defs`.
- **`/etc/resolv.conf` replaced wholesale** with short exact lines `nameserver 8.8.8.8` / `nameserver 8.8.4.4` (`DEFAULT_PRIMARY_NAMESERVER="8.8.8.8"`, secondary `8.8.4.4`).
- `/etc/hosts` replaced with minimal localhost list.
- Appends `aid_<hostuser>` to `/etc/passwd`, `/etc/shadow`, `/etc/group`, `/etc/gshadow`.
- `setup_fake_sysdata`: ensures `proc/`, `sys/`, `sys/.empty` (0700) and writes snapshot files **in rootfs**: `proc/.loadavg`, `.stat`, `.uptime`, `.version`, `.vmstat` (+sysctl stand-ins). Comment: from Arch x86_64 VM 2023-03-28 snapshot. **Not in release tarball** — created at install, bind-mounted at login.

Plugin `distro_setup()`: appends `session  required  pam_env.so readenv=1` to `./etc/pam.d/su`, `su-l`, `system-local-login`, `system-remote-login`; uncomments `en_US.UTF-8 UTF-8` in `./etc/locale.gen` and runs `locale-gen` via proot.

### 2.3 Login-time (proot binds — Tier-0 cannot)

Login binds host `/proc,/dev,/sys`, then fake files over entries, short exact: `proc/.loadavg:/proc/loadavg`, `proc/.stat:/proc/stat`, `proc/.uptime:/proc/uptime`, `proc/.version:/proc/version`, `proc/.vmstat:/proc/vmstat`; `/proc/self/fd`→`/dev/fd` etc.; flags `--link2symlink --sysvipc --kill-on-exit`, fake kernel `6.17.0-PRoot-Distro`. Current Python master README describes same stand-in idea for OCI containers (blocked `/proc/stat|uptime|loadavg|vmstat`). Portable to Tier-0: only the *files* (§3); binds/kernel fake do not transfer.

### 2.4 First-run: is pacman-key --init needed?

- **proot-distro tarball: NO** — init+populate+`-Syu` done at build (§2.1), sandbox uncommented; install-time only does `locale-gen` + file edits. Re-running init/populate harmless but unnecessary.
- **Official ALARM tarball: YES** before any sync: `pacman-key --init`, `pacman-key --populate archlinuxarm`, then `pacman -Syu` — with preconditions host-side first: resolv.conf written, hwdb hook masked (§1.4), sandbox-off keys set (§1.3), mirrorlist sane.

Local gap: `RootfsInstaller.kt` has **no strip-1 handling** (only leading `./` strip) and requires `etc,usr/bin,etc/pacman.conf` at generation root — proot-distro tarball would nest under `archlinux-aarch64/` and fail validation; official tarball matches. **M1 must pick source + strip level explicitly.** Installer URL/SHA still TODO placeholders (`https://TODO-PIN.invalid/…`, empty SHA) — pin versioned asset+SHA (candidate in §2.0 if strip handled).

---

## 3. NixBox trap behaviours worth promoting (summary only, no code reproduced)

Sources: https://github.com/ecooxai/nixbox — `core/trap.c` (routing/path translation/stand-ins/statx/link-copy) and `core/sysv.c` (SysV shm, routed from trap.c). NixBox: Android app, Arch ARM64 on CPU directly, forbidden syscalls seccomp-trapped and answered in-process; they run real systemd PID1 (unlike Tier-0). Paraphrase only; local policy (`modules\docs-brand\docs\licenses-audit.md`) is clean-room for NixBox.

### 3.1 Four behaviours

1. **SysV shm backed by files.** Android kernels there lack SysV IPC. Each segment is a regular file under guest `/dev/shm` (random ids, key→id registry files, truncated to size); attach = shared mmap of that file, per-process attach tracking for detach. `IPC_RMID`-while-attached segments live until maker releases/dies (maker-death marker + liveness sweep). `IPC_STAT` returns stub (size from file, fixed mode/nattch), `IPC_SET` no-op success, other controls fail. Enables X11 MIT-SHM/Mesa X attach patterns (X clients delete-then-attach).
2. **linkat hardlink→copy.** Android refuses hardlinks there. Trap stats source (incl. empty-path/fd and follow cases): symlink→recreate same target; regular→exclusive create, copy contents, restore mode+timestamps, unlink dest on failure; other types→permission error. Rename passes through with rewritten paths; only link gets copy treatment.
3. **statx mount-root/mnt-id synthesis (+old-kernel fallback).** For kernels lacking mount-id/mount-root reporting — without which they note systemd cannot load a unit — synthesize from `/proc/self/fdinfo` mount id and parent-mount comparison; hardcoded guest mount points (`/proc,/sys,/dev,/dev/shm,/dev/pts,/run,/sys/fs/cgroup`) always reported as mount roots. If statx itself returns ENOSYS, rebuild result from fstatat. Uid/gid fields rewritten to fake-uid scheme.
4. **/proc+/sys stand-ins.** On permission failure for guest `/proc/…` (Android-hidden entries) or failure for `/sys/…`, retry same op against mirror `<guest-root>/usr/lib/nixbox<guest-path>` holding static snapshots from their rootfs image. Mirror inventory is in their `rootfs/` scripts, not trap.c — **UNVERIFIED** beyond trap fallback behaviour. chdir into hidden `/sys` also falls back to mirror.

### 3.2 Ranking for M1 (terminal+labwc, no systemd PID1)

| Behaviour | Gain for MVP | Effort in our stack | Verdict |
|---|---|---|---|
| 1. linkat copy | **High.** pacman/cp -al/git/build trees hardlink routinely; failure = hard mid-transaction error on Android storage. | Low–med **shim-level**: interpose `linkat` in pathshim.c (normal guest context), rewrite both paths, try real link, fallback copy (symlink recreate; regular copy+chmod+utimens; else EPERM). Local extractor already copy-fallbacks tar hardlinks — mirror it. | **Promote M1** |
| 2. /proc+/sys stand-ins | **High terminal** (ps/top/uptime/free/bash), medium labwc/wlroots. Android blocks a fixed set — same files proot-distro mirrors (§2.2). | **Low**: ship snapshots `<root>/usr/lib/archbox/proc/…`+`sys/…` at provision; shim retry open/stat/fstatat/access/statx on EACCES(proc)/EACCES|ENOENT(sys). Requires extending shim to fstatat/statx/openat2 (already-listed gaps) and keeping `/proc/self/fd/*` real. | **Promote M1** |
| 3. SysV shm via /dev/shm files | Medium/concentrated: Wayland wl_shm uses memfd, so pure-Wayland labwc/foot mostly unaffected; hard requirement once Xwayland/X clients (lite packages include xwayland) appear — MIT-SHM failure kills them. | Medium **shim-level** `shmget/shmat/shmdt/shmctl` interposition (memfd/shm_open under `<root>/dev/shm`, per-process attach table; get create-exclusive, key registry, RMID-while-attached, IPC_STAT stub right). Trap-level unnecessary for M1. | **Promote only if Xwayland clients in MVP acceptance; else first fast-follow** |
| statx synthesis | **Low Tier-0**: purpose is systemd unit loading on old kernels; Tier-0 runs no systemd PID1/user instance (§1.6), modern kernels answer basic statx. (Plain statx *path rewriting* still needed — separate.) | Med–high (fdinfo parsing/O_PATH/parent compare, trap or shim; direct syscalls bypass shim). | **Defer**; revisit if systemd user instance enters scope |

Route note: NixBox does this in SIGSYS handler with raw syscalls/switched stack. Our handler is logging/errno skeleton (libc unsafe there; pc-skip TODO-verify locally). Prefer **LD_PRELOAD shim interposition** for items 1–3; keep trap for pure-errno answers (clone3 -ENOSYS fallback, module/kexec/pivot refusals — long-term SECCOMP_RET_ERRNO per local README). Shim misses static binaries/direct syscalls — accept+document for MVP. Side note: NixBox answers mount-family with -EPERM vs our -ENOSYS; changing mount/umount/pivot to -EPERM is cheap, fake-success unshare only if a concrete MVP binary needs the probe (fake success ≠ isolation).

---

## 4. M1 wiring constants (final table)

| Constant | Value | Source/note |
|---|---|---|
| Guest ld.so path | `/lib/ld-linux-aarch64.so.1` → `/usr/lib/ld-linux-aarch64.so.1`. Host: try `<rootfs>/usr/lib/ld-linux-aarch64.so.1` first, fallback `<rootfs>/lib/ld-linux-aarch64.so.1`. Never `ld-<ver>.so` (UNVERIFIED target) | §1.1; current loader.c uses /lib spelling only |
| Library-path dirs | `<rootfs>/usr/lib:<rootfs>/lib` for both `--library-path` and `LD_LIBRARY_PATH` (/lib = merged alias, harmless duplicate). No /lib64 on aarch64 | §1.2; matches loader.c today |
| Guest program paths | `/usr/bin/...` canonical (bash/labwc/weston/foot); `/bin/...` only via launcher symlink resolution | §1.2, §1.6 |
| Compositor launch | Direct exec `/usr/bin/labwc` (default) or weston nested/headless. No labwc.service/weston.service exists | §1.6 |
| pacman.conf [options] (host-side, pre-first-download) | `DisableSandboxFilesystem = yes` + `DisableSandboxSyscalls = yes` (or joint `DisableSandbox = yes`); keep SigLevel default | §1.3; local code sets only first key today |
| hwdb mask (host-side, pre-first-pacman) | `<rootfs>/usr/share/libalpm/hooks/25-systemd-hwdb.hook` → symlink `/dev/null`; optionally also `/etc/pacman.d/hooks/25-systemd-hwdb.hook` → `/dev/null`; re-mask after systemd upgrades | §1.4 (Provisioner.kt paths wrong today, §1.5) |
| Rootfs source + strip | (a) Official `ArchLinuxARM-aarch64-latest.tar.gz` strip 0 + in-guest keyring, OR (b) proot-distro `archlinux-aarch64-pd-v4.34.2.tar.xz` strip 1 + keyring pre-done. Installer currently handles only (a); pin URL+SHA either way | §2.1, §2.4 |
| /etc/resolv.conf | Generate real file host-side at provision **and refresh each session before first network/pacman run** (Tier-0: no bind-mount; shim makes rootfs file authoritative). Content: active Android DNS if obtainable, else `nameserver 8.8.8.8` + `nameserver 8.8.4.4`. 0644 atomic write. Also ensure localhost `/etc/hosts` | §2.1 ships 1.1.1.1; §2.2 install overwrites 8.8.8.8/8.8.4.4; local app/ currently generates none and provision.sh bind-mount assumption cannot work in Tier-0 |
| /proc stand-ins (new) | Snapshots `<rootfs>/usr/lib/archbox/proc/...` (+sys mirror); shim retry EACCES(proc)/EACCES|ENOENT(sys); `/proc/self/fd/*` stays real | §3.2 item 2 |
| Hardlink fallback (new) | Shim `linkat`: real link first → copy fallback (symlink recreate / regular copy+mode+times / else EPERM) | §3.2 item 1 |
| First pacman commands (guest root, in order; preconditions: resolv.conf written, hwdb masked, sandbox keys set, mirrorlist sane) | 1. `pacman-key --init` — **official tarball only; skip for proot-distro tarball** 2. `pacman-key --populate archlinuxarm` 3. `pacman -Syu` (optional follow-up: en_US `locale-gen` for official tarball) | §2.4; pacman-key man: --init takes no keyring-name argument |

### Source index

- ALARM: https://archlinuxarm.org/about/downloads ; https://archlinuxarm.org/packages/aarch64/glibc ; …/aarch64/pacman ; …/aarch64/systemd ; …/aarch64/labwc ; …/aarch64/weston ; forum ldd: https://archlinuxarm.org/forum/viewtopic.php?f=15&t=17257
- Arch lists: https://archlinux.org/packages/core/any/filesystem/files/ ; …/core/x86_64/glibc/files/ ; …/core/x86_64/systemd/files/ ; …/core/x86_64/pacman/files/ ; https://archlinux.org/packages/extra/x86_64/labwc/files/ ; …/extra/x86_64/weston/files/
- Wiki/man: https://wiki.archlinux.org/title/Frequently_asked_questions ; https://man.archlinux.org/man/pacman.conf.5.en.txt ; https://man.archlinux.org/man/pacman-key.8.en.txt ; https://man.archlinux.org/man/file-hierarchy.7.en.txt (fetched, no symlink list in text)
- proot-distro v4.36.0 raw (plugin/build/main script URLs in §2.0); current master: https://github.com/termux/proot-distro
- NixBox summarised only: https://github.com/ecooxai/nixbox ; https://raw.githubusercontent.com/ecooxai/nixbox/main/core/trap.c ; https://raw.githubusercontent.com/ecooxai/nixbox/main/core/sysv.c
- UNVERIFIED/failed: ALARM /files lists (500); GitLab raw (bot-block); proot-distro master shell paths (404); shipped pacman.conf full text; ld-linux internal target; labwc-session.target contents; empty-hook libalpm acceptance; NixBox stand-in inventory.

Local files cited: E:\linux arm\app\src\main\cpp\loader\loader.c ; …\loader\pathshim.c ; …\loader\trap.c/.h ; E:\linux arm\app\src\main\java\com\archbox\session\GuestSessionManager.kt ; E:\linux arm\modules\installer\src\main\kotlin\com\archbox\installer\Provisioner.kt ; …\RootfsInstaller.kt ; E:\linux arm\modules\rootfs-scripts\provision.sh ; …\packages.txt ; E:\linux arm\modules\native-loader\README-INTEGRATION.md
