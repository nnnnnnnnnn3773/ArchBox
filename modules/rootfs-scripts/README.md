# rootfs-scripts — Arch Linux ARM aarch64 rootfs for archbox

Scripts to build and provision our own Arch Linux ARM (aarch64) rootfs for
the Android app. The current spike installs a `proot-distro` tarball; these
scripts produce the final own-image tarball later, with the same guest
layout (user `archbox`, provisioned by `provision.sh`, top-level `rootfs/`
directory inside the `.tar.xz`).

| File | Runs where | Purpose |
|---|---|---|
| `packages.txt` | read by the builder | curated package list, one reason per package, grouped by section |
| `build-rootfs.sh` | Linux host (root, or Docker) | `pacstrap` the rootfs, provision it, archive it as `rootfs.tar.xz` |
| `provision.sh` | inside the guest, as root | keyring, mirrors, pacman sandbox fix, hwdb mask, `archbox` user, locale, `/tmp`+home, Wayland runtime fallback |

After a Windows checkout the two `.sh` files may lack the execute bit —
run `chmod +x build-rootfs.sh provision.sh` once on Linux.

## Usage

Docker (any Linux host with a daemon; on x86_64 also install qemu/binfmt
first, e.g. `docker run --privileged --rm tonistiigi/binfmt --install arm64`):

```sh
./build-rootfs.sh --docker --lite            # or simply ./build-rootfs.sh --lite as a normal user
./build-rootfs.sh --docker --full --force    # replace a previous build
```

Native Arch/ALARM host (aarch64 host, or ALARM container on the phone-class
device itself), as root:

```sh
sudo ./build-rootfs.sh --lite --out out/lite/rootfs
```

Common options (see `--help` for all):

- `--lite` (default) / `--full` — edition, see below.
- `--out DIR` — rootfs directory to create (default `<script-dir>/out/rootfs`);
  the archive is written next to it as `<DIR>.tar.xz`.
- `--force` — allow replacing a non-empty rootfs directory and/or an existing
  tarball. Without it the builder refuses to overwrite either, and it refuses
  unsafe `--out` paths (`/`, system dirs, the script dir, `$HOME`).
- `--no-tar` — skip the archive.
- `--mirror URL` — install from a specific ALARM mirror base, e.g.
  `https://geo.mirror.archlinuxarm.org`.
- `ARCHBOX_DOCKER_IMAGE` / `ARCHBOX_DOCKER_PLATFORM` — override the Docker
  image (`archlinuxarm/aarch64:latest`) and platform (`linux/arm64`).

Requirements: native builds need root, `pacstrap` (`arch-install-scripts`),
`tar`, `xz`. Docker builds need a privileged container (pacstrap mounts and
chroots); they re-run `build-rootfs.sh` inside the image with the output
directory bind-mounted, so files left in `out/` may be root-owned — clean up
with `sudo rm -rf out/` if needed. **As a non-root user without Docker the
script refuses to run**, rather than failing halfway through pacstrap.

The builder strips the guest package cache before archiving, deletes the
shipped `/etc/machine-id`, and resets `/etc/resolv.conf` to the placeholder
(arch-chroot would otherwise bake the build host's DNS into the image).

## Editions and sizes

`packages.txt` sections map to editions like this:

| Section | `--lite` | `--full` |
|---|---|---|
| `[base]` | ✓ | ✓ |
| `[wayland-desktop]` | ✓ | ✓ |
| `[x11-compat]` (Xwayland is already in lite; this adds X clients/diagnostics) | — | ✓ |
| `[full]` (git, vim, python, man pages, GTK helpers, …) | — | ✓ |

Rough installed/archive sizes (order-of-magnitude estimates — the builder
prints the real `du` numbers at the end; Mesa, which ships every driver
including llvmpipe, dominates):

| Edition | installed rootfs | `rootfs.tar.xz` |
|---|---|---|
| `--lite` | ~0.9–1.2 GB | ~250–350 MB |
| `--full` | ~1.5–1.9 GB | ~400–550 MB |

Add a package by appending `name  # why` to a section; the name must exist
in the ALARM aarch64 repos or pacstrap fails the whole build (check with
`pacman -Si <name>` first). Kernel packages (`linux-*`) are deliberately
never included — Android provides the kernel.

## What `provision.sh` does

Idempotent, `set -euo pipefail`, every log line prefixed `[provision]`.
Run order and reasons:

1. **Keyring** — `pacman-key --init archlinuxarm` + `--populate archlinuxarm`.
2. **Mirrors** — keeps the geo redirector (`geo.mirror.archlinuxarm.org`)
   enabled in `/etc/pacman.d/mirrorlist` and uncomments up to three country
   mirrors after it as fallbacks. Original saved once as `mirrorlist.bak`;
   if the file is missing entirely, a geo-first fallback list is written.
3. **Pacman sandbox off** — writes `/etc/pacman.d/pacman.conf.d/99-archbox-no-sandbox.conf`
   with `DisableSandboxFilesystem = yes` under `[options]`, ensures the
   `Include` for `pacman.conf.d/*.conf`, and puts the same key in the main
   `pacman.conf` for older pacman. **Why:** phone kernels have no Landlock
   (and proot restricts namespaces), so pacman's sandbox filesystem would
   fail every transaction.
4. **hwdb hook masked** — `/etc/pacman.d/hooks/25-systemd-hwdb.hook` →
   `/dev/null`: building hwdb is meaningless without udev/host `/dev` under
   proot. A systemd upgrade may restore the hook — just re-run
   `provision.sh` (the builder also leaves a copy at
   `/usr/local/share/archbox/provision.sh` in the image for first boot).
5. **User `archbox`** — created with home + `/bin/bash`, password locked
   (`!`): you get in as the app user via the launcher, and use its
   visudo-checked, mode-`0440` passwordless sudo rule
   (`/etc/sudoers.d/archbox`) for admin. Convenient for a single-user
   appliance image; set a password (`passwd archbox`) and drop the rule
   before any multi-user use. Also added to `audio,video,input`.
6. **Locale/hosts/DNS** — `LANG=C.UTF-8` in `/etc/locale.conf` (+
   `locale-gen` when available), `/etc/hostname` = `archbox`, localhost
   entries in `/etc/hosts`, and a placeholder `/etc/resolv.conf`
   (1.1.1.1/8.8.8.8) written only if none exists.
7. **Dirs** — `/tmp` at `1777`, XDG home dirs, and the Wayland runtime
   fallback `/run/user/<uid>` (`0700`, owned by `archbox`) plus a
   login-shell-only fallback snippet in `/etc/profile.d/`.

## systemd note

The image **contains systemd** (it is part of `base`), but **systemd is not
PID 1 in the proot spike** — Android init owns the device, and the launcher
starts guest processes itself. So `systemctl start …` does not work in the
guest yet: dbus and PipeWire are started manually by the
launcher/compositor, and `pacman` hooks that expect a running
systemd/udev are masked or tolerated. Running our own init as PID 1 is a
later milestone for the final native image.

## Launcher contract (what the app must supply per launch)

`provision.sh` prepares the image; these runtime pieces are the app's job:

| Env / mount | Value |
|---|---|
| `HOME`, `USER`, `LOGNAME`, `SHELL` | `/home/archbox`, `archbox`, `archbox`, `/bin/bash` |
| `XDG_RUNTIME_DIR` | a `0700` dir owned by `archbox`'s uid (host-backed bind-mount preferred; in-image fallback is `/run/user/<uid>`) |
| `WAYLAND_DISPLAY` | socket name/path of the host/app compositor |
| `DISPLAY` | set by the compositor for Xwayland apps (it starts Xwayland) |
| `DBUS_SESSION_BUS_ADDRESS` | from the session bus the launcher/compositor starts (`dbus-daemon --session`) |
| `/etc/resolv.conf` bind-mount | host DNS over the placeholder file — the bind-mount wins |

Expectations to design around: no vendor GPU drivers under proot (Mesa
llvmpipe CPU rendering), no seatd/logind/polkit (compositor runs
nested/headless against the host socket), audio reaches the phone through
the PipeWire/Pulse-compat endpoint the app provides. Guest networking
comes from Android; the guest never configures interfaces itself.

## Troubleshooting

- *pacman sandbox/Landlock errors* — the drop-in in step 3 is missing or
  `pacman.conf` was overwritten; re-run `provision.sh`.
- *hwdb hook failures on upgrade* — re-run `provision.sh` to re-mask the hook.
- *`exec format error` in Docker on x86_64* — install qemu/binfmt (see Usage).
- *package not found during pacstrap* — the name is not in ALARM aarch64
  repos, or the host mirrorlist is stale; fix `packages.txt`/mirror and rebuild.
- *builder refuses to overwrite* — pass `--force`, or remove `out/` first.
