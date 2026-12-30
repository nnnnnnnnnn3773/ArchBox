#!/usr/bin/env bash
# build-rootfs.sh -- build the Arch Linux ARM aarch64 rootfs for archbox.
#
# Runs on a Linux host in one of two ways:
#   * natively (Arch/ALARM host, as root): pacstrap + chroot provision.
#   * via Docker (any Linux host with a Docker daemon): re-runs this
#     script inside an archlinuxarm/aarch64 container, privileged,
#     with the output directory bind-mounted. Used automatically when
#     not root, or forced with --docker.
#
# Output: a rootfs directory (default: <script-dir>/out/rootfs) plus,
# unless --no-tar, <rootfs>.tar.xz containing that directory with
# fixed numeric ownership (0:0). The tarball is the artefact the
# Android app installs; the live directory is for inspection/testing.
#
# Guard rails:
#   * Refuses to run as a non-root user without Docker.
#   * Refuses to overwrite a non-empty rootfs directory or an existing
#     tarball unless --force is given.
#   * Refuses unsafe --out paths (/, system dirs, the script dir, $HOME).
set -euo pipefail

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd -P)"
PACKAGES_FILE="$SCRIPT_DIR/packages.txt"
PROVISION_FILE="$SCRIPT_DIR/provision.sh"
DOCKER_IMAGE="${ARCHBOX_DOCKER_IMAGE:-archlinuxarm/aarch64:latest}"
DOCKER_PLATFORM="${ARCHBOX_DOCKER_PLATFORM:-linux/arm64}"

EDITION="lite"
FORCE=0
NO_TAR=0
FORCE_DOCKER=0
IN_DOCKER=0
MIRROR=""
OUT_DIR=""
ROOTFS=""
ARCHIVE=""
MODE=""
MIRROR_WORK=""
PACSTRAP_ARGS=(-G -M)
PACKAGES=()

log() { printf '[build] %s\n' "$*"; }
warn() { printf '[build] WARN: %s\n' "$*" >&2; }
die() { printf '[build] ERROR: %s\n' "$*" >&2; exit 1; }

usage() {
    cat <<'EOF'
Usage: build-rootfs.sh [--lite|--full] [--out DIR] [--force] [--no-tar]
                       [--docker] [--mirror URL]

Builds an Arch Linux ARM aarch64 rootfs from packages.txt with pacstrap,
provisions it with provision.sh, and archives it as <rootfs>.tar.xz
(fixed ownership 0:0).

Editions (see packages.txt):
  --lite   [base] + [wayland-desktop]                  (default)
  --full   [base] + [wayland-desktop] + [x11-compat] + [full]

Options:
  --edition lite|full   Same as --lite/--full.
  --out DIR             Rootfs directory to create inside.
                        Default: <script-dir>/out/rootfs
                        Archive: <DIR>.tar.xz next to it.
  --force               Allow replacing a non-empty rootfs dir and/or
                        an existing tarball. Without it the script
                        refuses to overwrite either.
  --no-tar              Keep only the rootfs directory, skip the tar.xz.
  --docker              Force the Docker build (auto-used when non-root).
  --mirror URL          ALARM mirror base URL to install from, e.g.
                        https://geo.mirror.archlinuxarm.org
                        Default: the host/container mirrorlist.
  -h, --help            Show this help.

Host requirements: native build needs root + pacstrap (arch-install-scripts)
on Arch/ALARM. Docker build needs a Docker daemon; on an x86_64 host the
aarch64 image also needs qemu/binfmt (see README.md). The build runs as
root either way, so the script refuses to run as non-root without Docker.

Examples:
  ./build-rootfs.sh --lite
  ./build-rootfs.sh --docker --full --force
  sudo ./build-rootfs.sh --lite --out out/lite/rootfs
EOF
}

die_missing_file() {
    die "$1 not found (expected next to build-rootfs.sh in $SCRIPT_DIR)"
}

parse_args() {
    while [ "$#" -gt 0 ]; do
        case "$1" in
            --lite) EDITION="lite" ;;
            --full) EDITION="full" ;;
            --edition)
                shift
                [ "$#" -ge 1 ] || die "--edition needs a value (lite or full)"
                case "$1" in
                    lite | full) EDITION="$1" ;;
                    *) die "--edition must be lite or full (got: $1)" ;;
                esac
                ;;
            --edition=*)
                case "${1#--edition=}" in
                    lite | full) EDITION="${1#--edition=}" ;;
                    *) die "--edition must be lite or full (got: ${1#--edition=})" ;;
                esac
                ;;
            --force) FORCE=1 ;;
            --no-tar) NO_TAR=1 ;;
            --docker) FORCE_DOCKER=1 ;;
            --in-docker) IN_DOCKER=1 ;;
            --out)
                shift
                [ "$#" -ge 1 ] || die "--out needs a directory argument"
                OUT_DIR="$1"
                ;;
            --out=*) OUT_DIR="${1#--out=}" ;;
            --mirror)
                shift
                [ "$#" -ge 1 ] || die "--mirror needs a URL argument"
                MIRROR="$1"
                ;;
            --mirror=*) MIRROR="${1#--mirror=}" ;;
            -h | --help)
                usage
                exit 0
                ;;
            *)
                die "unknown argument: $1 (see --help)"
                ;;
        esac
        shift
    done
    [ -n "$OUT_DIR" ] || OUT_DIR="$SCRIPT_DIR/out/rootfs"
    case "$OUT_DIR" in
        /*) ROOTFS="$OUT_DIR" ;;
        *) ROOTFS="$PWD/$OUT_DIR" ;;
    esac
    # Normalise one trailing slash (but never turn "/" into "").
    if [ "$ROOTFS" != "/" ]; then
        ROOTFS="${ROOTFS%/}"
    fi
    ARCHIVE="${ROOTFS}.tar.xz"
}

assert_safe_rootfs_path() {
    local p="$ROOTFS"
    if [ -z "$p" ] || [ "$p" = "/" ]; then
        die "refusing unsafe --out path: '${p:-<empty>}'"
    fi
    case "$(basename -- "$p")" in
        . | .. | "") die "refusing unsafe --out path: $p" ;;
    esac
    case "$p" in
        /etc | /usr | /bin | /sbin | /boot | /var | /home | /root)
            die "refusing unsafe --out path (system directory): $p"
            ;;
    esac
    if [ "$p" = "$SCRIPT_DIR" ]; then
        die "refusing --out equal to the script directory: $p"
    fi
    case "${SCRIPT_DIR}/" in
        "$p"/*) die "refusing --out that contains the script directory: $p" ;;
    esac
    if [ -n "${HOME:-}" ] && [ "$p" = "$HOME" ]; then
        die "refusing --out equal to \$HOME: $p"
    fi
}

dir_nonempty() {
    [ -n "$(find "$1" -mindepth 1 -print -quit 2>/dev/null)" ]
}

guard_overwrite() {
    if [ -e "$ROOTFS" ] && [ ! -d "$ROOTFS" ]; then
        die "$ROOTFS exists and is not a directory; remove it or choose another --out"
    fi
    if [ -d "$ROOTFS" ] && dir_nonempty "$ROOTFS" && [ "$FORCE" -ne 1 ]; then
        die "refusing to overwrite non-empty rootfs: $ROOTFS (pass --force to replace it)"
    fi
    if [ "$NO_TAR" -ne 1 ] && [ -e "$ARCHIVE" ] && [ "$FORCE" -ne 1 ]; then
        die "refusing to overwrite existing archive: $ARCHIVE (pass --force, or --no-tar)"
    fi
}

# Remove a previous build. Only ever called after assert_safe_rootfs_path.
remove_previous_build() {
    if [ -d "$ROOTFS" ] && dir_nonempty "$ROOTFS" && [ "$FORCE" -eq 1 ]; then
        log "--force: removing previous rootfs $ROOTFS"
        rm -rf -- "$ROOTFS"
    fi
    if [ -f "$ARCHIVE" ] && [ "$FORCE" -eq 1 ]; then
        log "--force: removing previous archive $ARCHIVE"
        rm -f -- "$ARCHIVE"
    fi
}

parse_packages() {
    local edition="$1"
    awk -v edition="$edition" '
        /^[[:space:]]*\[/ {
            section = $0
            gsub(/^[[:space:]]*\[|\][[:space:]]*$/, "", section)
            next
        }
        /^[[:space:]]*(#|$)/ { next }
        {
            if (section == "base" || section == "wayland-desktop") print $1
            else if (edition == "full" && (section == "x11-compat" || section == "full")) print $1
        }
    ' "$PACKAGES_FILE" | awk '!seen[$0]++'
}

load_packages() {
    local tmp required
    tmp="$(mktemp)"
    if ! parse_packages "$EDITION" > "$tmp"; then
        rm -f "$tmp"
        die "failed to parse $PACKAGES_FILE"
    fi
    mapfile -t PACKAGES < "$tmp"
    rm -f "$tmp"
    [ "${#PACKAGES[@]}" -gt 0 ] || die "no packages parsed for edition '$EDITION' from $PACKAGES_FILE"
    for required in base pacman mesa wayland xwayland foot labwc; do
        if ! printf '%s\n' "${PACKAGES[@]}" | grep -qx -- "$required"; then
            die "edition '$EDITION' is missing required package '$required' in $PACKAGES_FILE"
        fi
    done
    if [ "$EDITION" = "full" ]; then
        for required in xterm git; do
            if ! printf '%s\n' "${PACKAGES[@]}" | grep -qx -- "$required"; then
                die "edition 'full' is missing required package '$required' in $PACKAGES_FILE"
            fi
        done
    fi
    log "edition $EDITION: ${#PACKAGES[@]} packages: ${PACKAGES[*]}"
}

docker_available() {
    command -v docker >/dev/null 2>&1 && docker info >/dev/null 2>&1
}

resolve_mode() {
    if [ "$IN_DOCKER" -eq 1 ]; then
        MODE="host"
        return 0
    fi
    if [ "$FORCE_DOCKER" -eq 1 ]; then
        docker_available || die "--docker given but Docker is not usable (daemon down, or user not allowed to talk to it)"
        MODE="docker"
        return 0
    fi
    if [ "$(id -u)" -eq 0 ]; then
        MODE="host"
        return 0
    fi
    if docker_available; then
        MODE="docker"
        return 0
    fi
    die "refusing to run as non-root without Docker: pacstrap/chroot need root. Re-run with sudo on an Arch/ALARM host, or install/start Docker (or pass --docker with a working daemon)."
}

run_in_docker() {
    local out_parent inner_out
    local -a inner_args=()
    out_parent="$(dirname -- "$ROOTFS")"
    inner_out="/out/$(basename -- "$ROOTFS")"
    mkdir -p -- "$out_parent"

    inner_args=(--in-docker --edition "$EDITION" --out "$inner_out")
    if [ "$FORCE" -eq 1 ]; then inner_args+=(--force); fi
    if [ "$NO_TAR" -eq 1 ]; then inner_args+=(--no-tar); fi
    if [ -n "$MIRROR" ]; then inner_args+=(--mirror "$MIRROR"); fi

    log "building with Docker image $DOCKER_IMAGE (platform $DOCKER_PLATFORM, privileged)"
    case "$(uname -m)" in
        aarch64 | arm64) ;;
        *)
            warn "host arch is $(uname -m), not arm64: the aarch64 image needs qemu/binfmt on the host,"
            warn "e.g.: docker run --privileged --rm tonistiigi/binfmt --install arm64"
            ;;
    esac
    log "rootfs will be written on the host at $ROOTFS"
    docker run --rm --privileged --platform "$DOCKER_PLATFORM" \
        -v "$SCRIPT_DIR:/work:ro" \
        -v "$out_parent:/out" \
        "$DOCKER_IMAGE" /bin/bash /work/build-rootfs.sh "${inner_args[@]}"
}

cleanup_mirror_work() {
    if [ -n "${MIRROR_WORK:-}" ] && [ -d "$MIRROR_WORK" ]; then
        rm -rf -- "$MIRROR_WORK"
    fi
}
trap cleanup_mirror_work EXIT

prepare_mirror_conf() {
    [ -n "$MIRROR" ] || return 0
    [ -f /etc/pacman.conf ] || die "--mirror needs a host /etc/pacman.conf to derive a config from"
    MIRROR_WORK="$(mktemp -d)"
    printf 'Server = %s/$arch/$repo\n' "${MIRROR%/}" > "$MIRROR_WORK/mirrorlist"
    cp -- /etc/pacman.conf "$MIRROR_WORK/pacman.conf"
    sed -i "s|^[[:space:]]*Include[[:space:]]*=.*pacman\.d/mirrorlist.*|Include = $MIRROR_WORK/mirrorlist|" "$MIRROR_WORK/pacman.conf"
    if ! grep -qF "Include = $MIRROR_WORK/mirrorlist" "$MIRROR_WORK/pacman.conf"; then
        die "--mirror given but host /etc/pacman.conf has no mirrorlist Include line to rewrite"
    fi
    PACSTRAP_ARGS=(-G -M -C "$MIRROR_WORK/pacman.conf")
    log "mirror override: $MIRROR (target mirrorlist is also rewritten after pacstrap)"
}

require_host_tools() {
    local cmd
    if [ "$(id -u)" -ne 0 ]; then
        die "refusing to run as non-root without Docker (uid $(id -u)); use sudo on an Arch/ALARM host or --docker"
    fi
    for cmd in pacstrap tar xz awk sed grep find install chroot; do
        command -v "$cmd" >/dev/null 2>&1 || die "required host command not found: $cmd (native build needs arch-install-scripts on Arch/ALARM; otherwise use --docker)"
    done
    [ -f "$PACKAGES_FILE" ] || die_missing_file "$PACKAGES_FILE"
    [ -f "$PROVISION_FILE" ] || die_missing_file "$PROVISION_FILE"
}

run_provision_in_rootfs() {
    # Kept inside the image on purpose: the app/launcher can re-run it
    # on first boot (it is idempotent).
    mkdir -p -- "$ROOTFS/usr/local/share/archbox"
    install -m 0755 "$PROVISION_FILE" "$ROOTFS/usr/local/share/archbox/provision.sh"
    log "provisioning guest via chroot (output lines are [provision]-prefixed)"
    if command -v arch-chroot >/dev/null 2>&1; then
        arch-chroot "$ROOTFS" /bin/bash /usr/local/share/archbox/provision.sh
    else
        chroot "$ROOTFS" /bin/bash /usr/local/share/archbox/provision.sh
    fi
}

build_on_host() {
    require_host_tools
    prepare_mirror_conf
    remove_previous_build
    mkdir -p -- "$ROOTFS"

    log "pacstrap (${EDITION}) into $ROOTFS -- this downloads every package and can take a while"
    pacstrap "${PACSTRAP_ARGS[@]}" "$ROOTFS" "${PACKAGES[@]}"

    if [ -n "$MIRROR" ]; then
        mkdir -p -- "$ROOTFS/etc/pacman.d"
        printf 'Server = %s/$arch/$repo\n' "${MIRROR%/}" > "$ROOTFS/etc/pacman.d/mirrorlist"
        log "wrote target mirrorlist for $MIRROR (provision.sh keeps it enabled)"
    fi

    # Image hygiene before provisioning:
    #   resolv.conf: drop any host copy pacstrap/arch-chroot left behind;
    #     provision.sh writes the placeholder.
    #   machine-id: never ship one shared ID; first boot regenerates it.
    rm -f -- "$ROOTFS/etc/resolv.conf"
    if [ -e "$ROOTFS/etc/machine-id" ]; then
        rm -f -- "$ROOTFS/etc/machine-id"
        log "removed shipped /etc/machine-id (regenerated on first boot)"
    fi
    if [ -e "$ROOTFS/var/lib/dbus/machine-id" ]; then
        rm -f -- "$ROOTFS/var/lib/dbus/machine-id"
    fi

    run_provision_in_rootfs

    # arch-chroot copies the host resolv.conf into the guest before
    # running provision.sh, and provision.sh preserves an existing
    # resolv.conf. Reset to the placeholder so the shipped image does
    # not bake in build-host DNS; the launcher bind-mounts the real
    # host resolv.conf over this file at runtime anyway.
    cat > "$ROOTFS/etc/resolv.conf" <<'EOF'
# archbox placeholder DNS. The launcher bind-mounts the host
# resolv.conf over this file at runtime; that version takes
# precedence. Edit only if you run the guest without the launcher.
nameserver 1.1.1.1
nameserver 8.8.8.8
EOF
    chmod 0644 "$ROOTFS/etc/resolv.conf"

    # pacstrap leaves downloaded packages in the target cache; that is
    # hundreds of MB the app would only unpack and then throw away.
    rm -rf -- "$ROOTFS/var/cache/pacman/pkg"
    log "cleaned guest package cache ($ROOTFS/var/cache/pacman/pkg)"
}

build_archive() {
    local parent base
    parent="$(dirname -- "$ROOTFS")"
    base="$(basename -- "$ROOTFS")"
    # Fixed numeric ownership: no host uid/gid (or Docker root) may leak
    # into the artefact. The app installer extracts as its own user
    # regardless, but a stable 0:0 archive keeps listings predictable.
    # Note: mtimes still vary per build, so archives are not byte-for-byte
    # reproducible.
    log "creating $ARCHIVE (owner 0:0, --numeric-owner, xz with all cores)"
    tar -C "$parent" -I 'xz -T0' --owner=0 --group=0 --numeric-owner -cf "$ARCHIVE" "$base"
}

log_summary() {
    local rootfs_size
    rootfs_size="$(du -sh -- "$ROOTFS" | awk '{print $1}')"
    log "build complete: edition=$EDITION rootfs=$ROOTFS (installed size $rootfs_size)"
    if [ "$NO_TAR" -eq 1 ]; then
        log "archive skipped (--no-tar)"
    else
        log "archive: $ARCHIVE ($(du -h -- "$ARCHIVE" | awk '{print $1}'))"
    fi
    log "guest user 'archbox' is ready; first boot needs network for: pacman -Syu"
}

main() {
    parse_args "$@"
    assert_safe_rootfs_path
    guard_overwrite
    load_packages
    resolve_mode

    if [ "$MODE" = "docker" ]; then
        run_in_docker
        log_summary
        return 0
    fi

    build_on_host
    if [ "$NO_TAR" -ne 1 ]; then
        build_archive
    fi
    log_summary
}

main "$@"
