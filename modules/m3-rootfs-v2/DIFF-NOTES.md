# m3-rootfs-v2 — DIFF-NOTES

Staging copies only. Nothing in `app/`, the integrated
`E:\linux arm\rootfs-scripts\`, or `D:\` was touched; no Gradle run.
Integrated hashes before/after (SHA256, unchanged):
`build-rootfs.sh` `42E1A52B…AC965`, `provision.sh` `CC4E0CF4…51F56`,
`packages.txt` `E1F07AB1…91FF4F4929A6A`.

Source of truth read = integrated RU-canonical files in
`E:\linux arm\rootfs-scripts\` (`build-rootfs.sh` 437 lines,
`provision.sh` 343, `packages.txt` 75). Line refs below are
`integrated → staging` (`modules/m3-rootfs-v2/`, 549 / 442 / 88 lines).
Diff size (`diff -u` lines starting `+`/`-`, incl. the 2 file-header
lines each): build-rootfs.sh 116, provision.sh 101, packages.txt 17.

## Verification performed

- **Bash syntax**: `E:\Git\bin\bash.exe` (GNU bash 5.3.15(1)-release,
  x86_64-pc-cygwin) `bash -n` — exit 0 for both staging scripts (and
  for the integrated originals, as a control).
- **Packages unchanged**: first-token extraction (section headers
  included) of integrated vs staging `packages.txt` — 44 tokens each,
  `Compare-Object` empty (identical). `mesa` stays.
- **Not performed**: an actual pacstrap/meson build or device run —
  needs Linux root or the `--docker` aarch64 path. The KGAL Mesa build
  below is therefore *untested end-to-end*; treat as EXPERIMENTAL.

## build-rootfs.sh — optional `--with-kgal-mesa` (default off)

| # | Change | Integrated → staging |
|---|---|---|
| B1 | Header note (3 lines): EXPERIMENTAL KGAL rebuild, off by default | after L15 → L17–20 |
| B2 | `MESA_KGAL_PATCH_DIR="$SCRIPT_DIR/patches/mesa-kgsl"` next to `PACKAGES_FILE`/`PROVISION_FILE` | after L26 → L31 |
| B3 | `WITH_KGAL_MESA=0` default, next to `NO_TAR` | after L32 → L38 |
| B4 | `usage()`: synopsis gains `[--with-kgal-mesa]`; param block (4 lines) documents flag + patch dir | L50–51 → L56–57; after L69 → L76–79 |
| B5 | `parse_args()`: `--with-kgal-mesa) WITH_KGAL_MESA=1 ;;` | after L114 → L125 |
| B6 | `run_in_docker()`: forward `--with-kgal-mesa` to inner invocation **only if set** | after L278 → L290 |
| B7 | New `build_kgal_mesa_in_rootfs()` (~92 lines incl. header comment), inserted between `run_provision_in_rootfs()` and `build_on_host()` | after L340 → L354–445 |
| B8 | Call site in `build_on_host()`, right after pacstrap (+ target mirrorlist write), before image hygiene/provision | after L355 → L462–464 |
| B9 | `log_summary()`: one extra log line **only if** flag set | before L414 → L523–525 |

`build_kgal_mesa_in_rootfs()` (B7), pragmatic flow, all inside the
guest chroot via `arch-chroot`/`chroot` + `/bin/bash -s` heredoc
(`MESA_EOF`, guest log prefix `[mesa-kgal]`):

1. Guard: `[ "$WITH_KGAL_MESA" -eq 1 ] || return 0` (staging L378).
2. Copy `$MESA_KGAL_PATCH_DIR` (if present) to
   `$ROOTFS/tmp/archbox-mesa-patches/`; warn-and-continue if absent.
3. **Pin before any sync**: `pacman -Q mesa` in the guest → strip
   pkgrel (`%%-*`) and epoch (`#*:`), e.g. `1:25.1.2-1` → `25.1.2`
   (guest lines ≈ L399–409).
4. `pacman -Sy --noconfirm --needed base-devel meson ninja python
   python-mako patch curl xz tar` (≈ L412) — build toolchain only;
   deliberately not in `packages.txt` (see K1).
5. Download `https://mesa.freedesktop.org/archive/mesa-${mesa_ver}.tar.xz`
   into `/tmp/mesa-build`, extract (≈ L414–420).
6. Apply `/tmp/archbox-mesa-patches/*.patch` (`patch -p1`, nullglob;
   empty dir = none) (≈ L421–429).
7. `meson setup build --prefix=/usr --buildtype=plain
   -Dfreedreno-kmds=msm,kgsl`, `meson compile`, `meson install`
   (≈ L430–437) — install overwrites guest `/usr` in place.
8. Clean `/tmp/mesa-build` + patch copy in-guest; host side removes
   the patch copy again and `die`s on guest failure (L438–445).

Deliberately **not** makepkg/asp/abs: `makepkg` refuses to run as root
(guest chroot is root), and reproducing ALARM aarch64 PKGBUILD meson
flags is out of scope — Meson defaults + the single KGAL delta only.
This / the checkout in step 5 is the pragmatic explicit path.

### Default-path (no flag) behaviour

Byte-identical *build* behaviour: `WITH_KGAL_MESA` defaults to 0
(B3); the only new execution on the default path is the B8 call,
which returns at L378 before any log/command; B6/B9 are conditional
on the flag. The sole default-visible delta is `--help` text
(B4) — intended, so the flag is documented. Package set, pacstrap
args, mirror handling, hygiene, provisioning, archiving: unchanged.

## provision.sh — ArchBox stand-in skeleton (always on, idempotent)

| # | Change | Integrated → staging |
|---|---|---|
| P1 | Header list gains item 8 describing the skeleton | after L20–22 → L23–26 |
| P2 | `STANDIN_DIR="/usr/lib/archbox-standin"` constant | after L34 → L39–40 |
| P3 | New `provision_archbox_skeleton()` (~92 lines), between `provision_dirs()` and `main()` | after L319 → L327–418 |
| P4 | Call in `main()` after `provision_dirs()` | after L338 → L437 |

`provision_archbox_skeleton()` contents (guest paths; all files via
the existing `write_file_if_changed`, mode 0644, so re-runs are
no-ops when unchanged):

- `mkdir -p $STANDIN_DIR/proc $STANDIN_DIR/sys/kernel
  $STANDIN_DIR/sys/devices/system/cpu`.
- `proc/version` — `# archbox-standin:` comment line + `Linux version
  6.6.0-archbox-standin (…)`. `proc/stat` — comment line + zeroed
  `cpu …`, `btime 0`, `processes 0`, `procs_running/blocked 0`.
  `proc/uptime` — comment + `0.00 0.00`. `proc/loadavg` — comment +
  `0.00 0.00 0.00 1/1 1`. `proc/swaps` — comment + header-only
  (spaces, no swap areas).
- `sys/kernel/hostname` — bare `$PROG_USER` (matches `/etc/hostname`
  from `provision_network_files`); `sys/devices/system/cpu/online` —
  bare `0`. **No comment line in these two**: a `#` line would become
  the value for any parser reading them (deviation documented in-code
  and in the generated README; the flag is the next risk item).
- `README.archbox-standin` at the stand-in root explaining purpose,
  shadowing, and that the tree is safe to delete/recreate.
- `/android/storage -> /storage/emulated/0`: `mkdir -p /android`;
  create symlink, update it if it points elsewhere, warn-and-leave
  if a non-symlink exists (staging L389–409). Absolute target stored
  verbatim — see risk R7.
- `mkdir -p /run/archbox/cgroup` (staging L413) and
  `mkdir -p /usr/local/lib` for the shim (L415).

Semantics unchanged from m2-trap-tier1: the Tier-1 pathshim retries
under `$STANDIN_DIR` + guest path only on host `ENOENT`/`EACCES` for
absolute `/proc/...`/`/sys/...` paths, so readable host entries
shadow these files by design.

## packages.txt — comments only

| # | Change | Integrated → staging |
|---|---|---|
| K1 | Comment block: mesa stays in both paths; KGAL build deps intentionally not listed; patch-dir TODO; stand-in skeleton is provision-created, not a package | after L23 → L24–36 |
| K2 | `mesa` line: trailing comment extended with the KGAL note (package token unchanged) | L37 → L50 |

No package added/removed (verified, see above). `pacstrap` will never
install `base-devel`/meson from this file; they enter the image only
via the B7 guest step when the flag is on.

## New file: patches/mesa-kgsl/README.md

Placeholder only (13 lines): where `*.patch` files go, `patch -p1`
order/semantics, "currently no patches — flag-only rebuild is the
fallback", TODO to port patches from `m3-mesa-kgsl` once portable.
An absent patch dir is also handled (B7 step 2 warn).

## Risk flags

- **R1 (KGAL, medium)** `pacman -Sy` inside the guest is a partial
  sync and may upgrade unrelated packages mid-build; no `-Syu` is
  run, so the tree can be left mixed. Accepted for EXPERIMENTAL;
  consider `--noconfirm` already set, but pinning is by `mesa`
  version only, not by repo snapshot.
- **R2 (KGAL, medium)** Build deps (`base-devel meson ninja python
  …`) stay installed in the shipped image (bloat; cache is cleaned
  later by the existing hygiene step, packages are not removed).
  Orphan-removal was deliberately not automated (breakage risk).
- **R3 (KGAL, medium)** `meson install` overwrites guest `/usr`
  without updating pacman's db: a later guest `pacman -Syu mesa`
  silently replaces the KGAL build with stock Mesa, and stale
  untracked files may linger. Re-run the flagged build after any
  mesa upgrade.
- **R4 (KGAL, medium)** No Meson-flag parity with ALARM's PKGBUILD
  (gallium/vulkan/platform defaults = Meson `auto`): the build may
  fail on missing dependencies (e.g. Vulkan headers) or produce a
  driver set differing from stock beyond the KGAL delta. Untested
  end-to-end (needs aarch64 Linux root/Docker).
- **R5 (KGAL, low)** Tarball `.tar.xz.sig` is not verified (no keys
  provisioned); version derivation assumes `pacman -Q mesa` pkgver
  has no `-` (epoch/pkgrel stripping only).
- **R6 (stand-in, low)** Leading `# archbox-standin:` comment lines
  in `proc/{stat,uptime,loadavg,swaps}` are not valid kernel format;
  a strict parser reading the *stand-in* (only reachable after host
  `ENOENT`/`EACCES`) could choke. `proc/version` tolerates it.
  Mitigation if observed: drop comment lines, keep `README`.
  Conversely `sys/kernel/hostname` and `cpu/online` are bare by
  design (see P3) — provenance lives in the README/code comments.
  `cpu/online = "0"` is wrong for multi-core devices (static).
- **R7 (storage link, low)** `/android/storage` is an absolute
  symlink stored verbatim; plain guest resolution lands on
  guest-local `/storage/emulated/0`, which only exists if the
  launcher binds Android storage there. The real mechanism is the
  trap's `/android/storage` prefix translation; the in-image link
  is documentation fallback only (as briefed).
- **R8 (skeleton dirs, low)** `/run/archbox/cgroup` persists in the
  tarball because `/run` is a plain dir under proot (no tmpfs);
  it is a skeleton, not a live cgroup. Same caveat as the existing
  `/run/user/<uid>` fallback in `provision_dirs()`.
- **R9 (general, low)** Stand-in tree is writable by guest processes
  that `open(..., O_CREAT)` after a host miss (pre-existing m2
  caveat) — a stray `touch /proc/x` can create regular files under
  `$STANDIN_DIR/proc/`. Acceptable for the single-user appliance
  image; revisit if multi-user use is ever intended.

## Integration checklist (for whoever promotes staging → integrated)

1. Copy the three scripts + `patches/mesa-kgsl/` as a set (B2 assumes
   the patch dir sits next to `build-rootfs.sh`).
2. Re-run both `bash -n` checks on Linux, then a default (no-flag)
   build and diff its package list against stock before trying
   `--with-kgal-mesa`.
3. First KGAL run: capture `[mesa-kgal]` output — R4 dependency
   failures are the expected first blocker; fix by adding meson
   `-D` options there, not by editing `packages.txt`.
