#!/usr/bin/env bash
# provision.sh -- provision the Arch Linux ARM guest rootfs.
#
# Runs INSIDE the guest as root (via proot/chroot) during install, and is
# idempotent: safe to re-run on every install and after later upgrades.
#
# What it does:
#   1. Initialise/populate the pacman keyring (archlinuxarm).
#   2. Enable country mirrors in /etc/pacman.d/mirrorlist, keeping the geo
#      redirector enabled and adding up to 3 commented country servers after it.
#   3. Disable pacman's Landlock sandbox filesystem (phone kernels have no
#      Landlock): drop-in under /etc/pacman.d/pacman.conf.d/ plus the same
#      key in the main pacman.conf [options] for older pacman versions.
#   4. Mask the systemd-hwdb pacman hook (-> /dev/null): hwdb builds are
#      pointless and error-prone without udev/the host /dev in proot.
#   5. Create user "archbox" (locked password) with a passwordless sudo rule.
#   6. Locale C.UTF-8, /etc/hostname + /etc/hosts, resolv.conf placeholder.
#   7. /tmp (1777), XDG home dirs, and the Wayland runtime-dir fallback
#      (/run/user/<uid>, 0700). The launcher must still export a real
#      XDG_RUNTIME_DIR and WAYLAND_DISPLAY; see README.md.
#
# Every log line is prefixed with [provision].
set -euo pipefail

PROG_USER="${ARCHBOX_USER:-archbox}"
MIRRORLIST="/etc/pacman.d/mirrorlist"
PACMAN_CONF="/etc/pacman.conf"
PACMAN_CONF_D="/etc/pacman.d/pacman.conf.d"
PACMAN_HOOK="/etc/pacman.d/hooks/25-systemd-hwdb.hook"
PROFILE_SNIPPET="/etc/profile.d/10-archbox-xdg.sh"

log() { printf '[provision] %s\n' "$*"; }
warn() { printf '[provision] WARN: %s\n' "$*" >&2; }
die() { printf '[provision] ERROR: %s\n' "$*" >&2; exit 1; }

require_root() {
    [ "$(id -u)" -eq 0 ] || die "must run as root inside the guest (got uid $(id -u))"
}

require_cmd() {
    command -v "$1" >/dev/null 2>&1 || die "required command not found in guest: $1"
}

# write_file_if_changed <dest> <mode> -- reads file content from stdin.
write_file_if_changed() {
    local dest="$1" mode="$2"
    local tmp
    tmp="$(mktemp)"
    cat > "$tmp"
    if [ -f "$dest" ] && cmp -s "$tmp" "$dest"; then
        log "unchanged: $dest"
    else
        install -m "$mode" "$tmp" "$dest"
        log "wrote: $dest (mode $mode)"
    fi
    rm -f "$tmp"
}

validate_user_name() {
    case "$PROG_USER" in
        '' | *[!a-z0-9_-]*)
            die "unsafe ARCHBOX_USER='$PROG_USER' (use lowercase letters, digits, '-' and '_')"
            ;;
    esac
}

provision_keyring() {
    log "initialising pacman keyring (archlinuxarm); first run can be slow"
    pacman-key --init archlinuxarm
    pacman-key --populate archlinuxarm
    log "keyring initialised and populated"
}

provision_mirrorlist() {
    local tmp
    if [ ! -f "$MIRRORLIST" ]; then
        log "no mirrorlist found; writing a fallback one (geo redirector first)"
        mkdir -p -- "$(dirname -- "$MIRRORLIST")"
        write_file_if_changed "$MIRRORLIST" 0644 <<'EOF'
# archbox fallback mirrorlist: written by provision.sh because the
# image shipped without /etc/pacman.d/mirrorlist. Edit freely.
Server = https://geo.mirror.archlinuxarm.org/$arch/$repo
Server = https://de.mirror.archlinuxarm.org/$arch/$repo
Server = https://us.mirror.archlinuxarm.org/$arch/$repo
Server = https://fr.mirror.archlinuxarm.org/$arch/$repo
EOF
        return 0
    fi

    # One-time backup, never overwritten on re-runs.
    if [ ! -e "${MIRRORLIST}.bak" ]; then
        cp -a -- "$MIRRORLIST" "${MIRRORLIST}.bak"
        log "mirrorlist backup: ${MIRRORLIST}.bak"
    fi

    # Keep every existing Server line, and uncomment up to 3 commented
    # country Server lines (the shipped ALARM mirrorlist puts them right
    # after the enabled geo redirector). Already-enabled lines count
    # towards the total, so re-runs change nothing.
    tmp="$(mktemp)"
    awk '
        BEGIN { enabled = 0 }
        /^Server[[:space:]]*=/ { enabled++; print; next }
        /^#[[:space:]]*Server[[:space:]]*=/ && enabled < 4 {
            sub(/^#[[:space:]]*/, ""); print; enabled++; next
        }
        { print }
    ' "$MIRRORLIST" > "$tmp"
    if cmp -s "$tmp" "$MIRRORLIST"; then
        log "unchanged: $MIRRORLIST (geo/country mirrors already enabled)"
    else
        install -m 0644 "$tmp" "$MIRRORLIST"
        log "enabled geo redirector plus country mirror fallbacks in $MIRRORLIST"
    fi
    rm -f "$tmp"
    if ! grep -q '^Server[[:space:]]*=' "$MIRRORLIST"; then
        warn "no enabled Server line in $MIRRORLIST; uncomment a mirror manually"
    fi
}

provision_pacman_conf() {
    mkdir -p -- "$PACMAN_CONF_D"
    # Canonical drop-in. The phone/Android kernel has no Landlock (and
    # proot cannot create the namespaces pacman wants), so pacman's
    # sandbox filesystem would fail every transaction without this.
    write_file_if_changed "${PACMAN_CONF_D}/99-archbox-no-sandbox.conf" 0644 <<'EOF'
# archbox: phone kernels have no Landlock, so pacman's sandbox
# filesystem cannot work under proot. Disable it explicitly.
[options]
DisableSandboxFilesystem = yes
EOF

    [ -f "$PACMAN_CONF" ] || die "$PACMAN_CONF not found; refusing to continue"
    grep -q '^\[options\]' "$PACMAN_CONF" || die "$PACMAN_CONF has no [options] section"

    # Guarantee the drop-in is actually read, and carry the same key in
    # the main file so older pacman versions without pacman.conf.d
    # support still honour it. Both edits are idempotent greps first.
    if ! grep -qF 'Include = /etc/pacman.d/pacman.conf.d/*.conf' "$PACMAN_CONF"; then
        sed -i '/^\[options\][[:space:]]*$/a Include = /etc/pacman.d/pacman.conf.d/*.conf' "$PACMAN_CONF"
        log "added pacman.conf.d Include to $PACMAN_CONF"
    fi
    if ! grep -Eq '^[[:space:]]*DisableSandboxFilesystem[[:space:]]*=' "$PACMAN_CONF"; then
        sed -i '/^\[options\][[:space:]]*$/a DisableSandboxFilesystem = yes' "$PACMAN_CONF"
        log "added DisableSandboxFilesystem = yes to $PACMAN_CONF [options] (no Landlock on phone kernels)"
    fi
}

provision_hwdb_hook() {
    if [ -L "$PACMAN_HOOK" ] && [ "$(readlink "$PACMAN_HOOK")" = "/dev/null" ]; then
        log "unchanged: $PACMAN_HOOK already masked -> /dev/null"
        return 0
    fi
    if [ -e "$PACMAN_HOOK" ] || [ -L "$PACMAN_HOOK" ]; then
        if [ -d "$PACMAN_HOOK" ] && [ ! -L "$PACMAN_HOOK" ]; then
            warn "$PACMAN_HOOK is a directory; leaving it alone"
            return 0
        fi
        ln -sf /dev/null "$PACMAN_HOOK"
        log "masked: $PACMAN_HOOK -> /dev/null (no hwdb builds without udev in proot)"
    else
        log "no hwdb hook present yet; will mask it on re-run if a systemd upgrade restores it"
    fi
}

provision_user() {
    local tmp cur_shell
    if id "$PROG_USER" >/dev/null 2>&1; then
        log "user $PROG_USER already exists"
    else
        # Password stays locked ('!'): access is via the app launcher
        # running as this user, plus the sudo rule below. Set a real
        # password later with: passwd $PROG_USER
        useradd --create-home --shell /bin/bash "$PROG_USER"
        log "created user $PROG_USER (locked password, home /home/$PROG_USER)"
    fi

    cur_shell="$(getent passwd "$PROG_USER" | cut -d: -f7)"
    if [ "$cur_shell" != "/bin/bash" ]; then
        usermod --shell /bin/bash "$PROG_USER"
        log "set shell of $PROG_USER to /bin/bash (was: ${cur_shell:-unknown})"
    fi
    mkdir -p -- "/home/$PROG_USER"
    # Harmless in proot, useful if real device nodes ever appear.
    usermod -aG audio,video,input "$PROG_USER" || warn "could not add $PROG_USER to audio/video/input groups (non-fatal)"

    # Passwordless sudo for this single-purpose guest user. Validated
    # with visudo before installing; installed 0440 in sudoers.d.
    mkdir -p -- /etc/sudoers.d
    tmp="$(mktemp)"
    printf '%s ALL=(ALL) NOPASSWD: ALL\n' "$PROG_USER" > "$tmp"
    if command -v visudo >/dev/null 2>&1; then
        if ! visudo -cf "$tmp" >/dev/null; then
            rm -f "$tmp"
            die "generated sudoers rule for $PROG_USER failed the visudo check"
        fi
    else
        warn "visudo not found; installing sudoers rule without validation"
    fi
    install -m 0440 "$tmp" "/etc/sudoers.d/$PROG_USER"
    rm -f "$tmp"
    log "passwordless sudo rule: /etc/sudoers.d/$PROG_USER (mode 0440)"
}

provision_locale() {
    write_file_if_changed /etc/locale.conf 0644 <<'EOF'
LANG=C.UTF-8
EOF
    if [ -f /etc/locale.gen ]; then
        if grep -qE '^#?[[:space:]]*C\.UTF-8[[:space:]]+UTF-8' /etc/locale.gen; then
            sed -i -E 's/^#?[[:space:]]*(C\.UTF-8[[:space:]]+UTF-8)/\1/' /etc/locale.gen
            log "locale.gen: C.UTF-8 enabled"
        else
            printf 'C.UTF-8 UTF-8\n' >> /etc/locale.gen
            log "locale.gen: appended C.UTF-8 UTF-8"
        fi
    else
        log "no /etc/locale.gen; relying on glibc built-in C.UTF-8 plus /etc/locale.conf"
    fi
    if command -v locale-gen >/dev/null 2>&1; then
        # Non-fatal: C.UTF-8 is built into modern glibc even if
        # locale-gen cannot build it inside proot.
        locale-gen C.UTF-8 >/dev/null 2>&1 || warn "locale-gen C.UTF-8 failed; /etc/locale.conf still selects C.UTF-8"
    fi
}

provision_network_files() {
    write_file_if_changed /etc/hostname 0644 <<EOF
$PROG_USER
EOF

    touch /etc/hosts
    if grep -Eq "(^|[[:space:]])${PROG_USER}([[:space:]]|$)" /etc/hosts; then
        log "unchanged: /etc/hosts already maps $PROG_USER"
    elif grep -Eq '^127\.0\.0\.1[[:space:]]+localhost([[:space:]]|$)' /etc/hosts; then
        sed -i -E "s/^127\.0\.0\.1([[:space:]]+localhost.*)$/127.0.0.1\\1 ${PROG_USER}/" /etc/hosts
        log "appended $PROG_USER to the 127.0.0.1 localhost line in /etc/hosts"
    else
        printf '127.0.0.1 localhost %s\n' "$PROG_USER" >> /etc/hosts
        log "added 127.0.0.1 localhost $PROG_USER to /etc/hosts"
    fi
    if ! grep -Eq '^127\.0\.0\.1[[:space:]]' /etc/hosts; then
        printf '127.0.0.1 localhost\n' >> /etc/hosts
    fi
    if ! grep -Eq '^::1[[:space:]]' /etc/hosts; then
        printf '::1 localhost ip6-localhost ip6-loopback\n' >> /etc/hosts
        log "added ::1 localhost line to /etc/hosts"
    fi

    # Placeholder only: at runtime the Android launcher bind-mounts the
    # host's real resolv.conf over this file (that copy wins). This
    # version exists so first-boot/manual runs have working DNS at all.
    if [ -s /etc/resolv.conf ]; then
        log "kept existing /etc/resolv.conf (launcher bind-mount or copied file)"
    else
        write_file_if_changed /etc/resolv.conf 0644 <<'EOF'
# archbox placeholder DNS. The launcher bind-mounts the host
# resolv.conf over this file at runtime; that version takes
# precedence. Edit only if you run the guest without the launcher.
nameserver 1.1.1.1
nameserver 8.8.8.8
EOF
    fi
}

provision_dirs() {
    local uid grp d
    uid="$(id -u "$PROG_USER")"
    grp="$(id -gn "$PROG_USER")"

    mkdir -p -- /tmp
    chmod 1777 /tmp || warn "could not chmod 1777 /tmp (continuing)"
    log "ensured /tmp (mode 1777)"

    for d in Desktop Documents Downloads Music Pictures Videos; do
        install -d -o "$PROG_USER" -g "$grp" -m 0755 "/home/$PROG_USER/$d"
    done
    log "ensured XDG home dirs under /home/$PROG_USER"

    # Wayland runtime dir fallback inside the image. Wayland requires
    # XDG_RUNTIME_DIR to be a 0700 directory owned by the running user.
    # The launcher should provide a host-backed one and export it; this
    # in-image copy (/run/user/<uid>) is only the fallback. Note: /run
    # is a plain directory in a proot rootfs (no tmpfs/systemd-tmpfiles
    # cleanup), so this persists in the image.
    mkdir -p -- "/run/user/$uid"
    chown "$PROG_USER:$grp" "/run/user/$uid"
    chmod 0700 "/run/user/$uid"

    # Fallback for interactive/login shells only (SSH, foot from a
    # login shell). App-spawned processes must get XDG_RUNTIME_DIR
    # from the launcher environment instead; profile.d is not sourced
    # by non-login shells.
    write_file_if_changed "$PROFILE_SNIPPET" 0644 <<'EOF'
# archbox fallback (written by provision.sh): only used when the
# launcher did not already export XDG_RUNTIME_DIR.
if [ -z "${XDG_RUNTIME_DIR:-}" ]; then
    _archbox_uid=$(id -u 2>/dev/null || printf '%s' 1000)
    if [ -d "/run/user/$_archbox_uid" ]; then
        XDG_RUNTIME_DIR="/run/user/$_archbox_uid"
        export XDG_RUNTIME_DIR
    fi
    unset _archbox_uid
fi
EOF

    log "Wayland runtime fallback ready: /run/user/$uid (0700, owned by $PROG_USER)"
    log "NOTE: the launcher MUST export XDG_RUNTIME_DIR (0700, uid $uid) plus WAYLAND_DISPLAY (host/app socket) before starting dbus/labwc/weston/foot"
    log "NOTE: without systemd-logind/seatd the compositor runs nested/headless against the host socket; that wiring is the launcher milestone, not done here"
}

main() {
    validate_user_name
    require_root
    require_cmd pacman
    require_cmd pacman-key
    require_cmd useradd
    require_cmd install
    # visudo is optional here: provision_user warns and continues without it.

    log "starting (user=$PROG_USER, guest arch=$(uname -m))"
    provision_keyring
    provision_mirrorlist
    provision_pacman_conf
    provision_hwdb_hook
    provision_user
    provision_locale
    provision_network_files
    provision_dirs
    log "done. Next step inside the guest (needs network): pacman -Syu"
    log "re-run this script after systemd upgrades that restore 25-systemd-hwdb.hook"
}

main "$@"
