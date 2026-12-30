#!/usr/bin/env bash
# guest-smoke.sh -- post-first-install smoke checks for ArchBox.
#
# Two modes, one file:
#
# HOST MODE (default) -- run on the Windows host in Git Bash / WSL bash,
# from the repo root ("E:\linux arm"):
#     bash modules/m1-device-test/guest-smoke.sh
#     ADB_SERIAL=<serial> bash modules/m1-device-test/guest-smoke.sh
#     ADB='D:\procect vscode\sdkkkk\android-sdk\platform-tools\adb.exe' \
#         bash modules/m1-device-test/guest-smoke.sh
# Drives adb + `run-as com.archbox.app` to verify, WITHOUT touching the
# guest binaries directly:
#   0. adb present, a usable device is attached         (else SKIP, exit 2)
#   1. run-as can enter the app-private dir              (debuggable builds
#                                                         only; see LIMITS)
#   2. first install completed (the "getting started" state): the
#      archroot/current marker names a generation whose rootfs holds
#      usr/bin/{bash,true} and lib/ld-linux-aarch64.so.1  (CHECKLIST M0)
#   3. <files>/.wayland-rt/wayland-0 socket exists IF the desktop
#      session has been started (CHECKLIST M3); not started = SKIP
#   4. recent logcat markers, incl. ARCHBOX_PROBE if the LoaderProbe
#      activity has been run                           (evidence, not gated)
#
# GUEST MODE -- run INSIDE the ArchBox guest terminal (via the app UI):
#     bash guest-smoke.sh --guest
# (push this file to shared storage first, e.g.
#  adb push modules/m1-device-test/guest-smoke.sh /sdcard/Download/)
# Checks guest uname/id, that /bin/true runs, and the Wayland env +
# socket from inside, where the guest env actually exists.
#
# LIMITATION (why host mode never execs a guest binary):
#   Guest binaries are glibc programs. Their ELF PT_INTERP points at the
#   guest's ld-linux (/lib/ld-linux-aarch64.so.1 inside the rootfs).
#   `adb shell` / `run-as` execve() runs on the HOST (bionic) kernel
#   path resolution, which looks for that interpreter on the host fs,
#   not inside archroot/gen-N -- so direct exec of
#   "<files>/archroot/gen-N/usr/bin/true" from adb shell fails with
#   ENOENT ("required file not found") even on a perfectly healthy
#   rootfs. That is expected, not a bug. The supported exec path is
#   NativeLoader.execGuest() inside the app (it execs
#   <rootfs>/lib/ld-linux-aarch64.so.1 --library-path ... <program>),
#   exercised on-device by LoaderProbeActivity.kt and interactively by
#   the in-app terminal. Host mode therefore verifies on-disk state +
#   the desktop socket + log markers, and prints an honest SKIP for
#   everything that needs the app/guest runtime. Section 2b still
#   *attempts* the direct exec once, purely to record the failure mode
#   in the transcript -- its result never affects the verdict.
#
# ROOTFS LAYOUT NOTE (corrects a common misreading):
#   <files>/archroot/current is a MARKER FILE containing a generation
#   number (RootfsInstaller.kt: CURRENT_MARKER_NAME="current"), not a
#   directory. The rootfs is <files>/archroot/gen-<N>/ next to it.
#   (If a future build ships `current` as a symlink/dir instead, this
#   script detects and uses that layout too.)
#
# Output contract (same style as modules/tests/on-device/*.sh):
#   PASS:/FAIL:/SKIP:/INFO: lines, final RESULT line, exit code:
#     0 = PASS (no FAIL; SKIPs for not-yet-started desktop/probe noted)
#     1 = FAIL (rootfs present but incomplete, socket dir broken, ...)
#     2 = SKIP (no adb / no device / non-debuggable / rootfs not
#               installed yet -- run step 3 of README.md first)
# Safe/idempotent: read-only except section 2b's failed exec attempt.

set -u

PKG=com.archbox.app
FILES=/data/data/$PKG/files
MODE=host
[ "${1:-}" = "--guest" ] && MODE=guest

pass_n=0; fail_n=0; skip_n=0
pass() { printf 'PASS: %s\n' "$1"; pass_n=$((pass_n + 1)); }
fail() { printf 'FAIL: %s\n' "$1"; fail_n=$((fail_n + 1)); }
skip() { printf 'SKIP: %s\n' "$1"; skip_n=$((skip_n + 1)); }
info() { printf 'INFO: %s\n' "$1"; }

finish() {
    printf '\nSUMMARY: %d passed, %d failed, %d skipped (guest-smoke, %s mode)\n' \
        "$pass_n" "$fail_n" "$skip_n" "$MODE"
    if [ "$fail_n" -gt 0 ]; then
        printf 'RESULT: FAIL (guest-smoke)\n'; exit 1
    fi
    if [ "$pass_n" -eq 0 ]; then
        printf 'RESULT: SKIP (guest-smoke -- core checks could not run)\n'; exit 2
    fi
    printf 'RESULT: PASS (guest-smoke)\n'; exit 0
}

# ---------------------------------------------------------------- guest mode
if [ "$MODE" = guest ]; then
    printf '=== guest-smoke (inside guest) ===\n'
    info "uname: $(uname -a 2>/dev/null)"
    info "id: $(id 2>/dev/null)"

    if /bin/true 2>/dev/null; then
        pass "/bin/true executes inside the guest"
    else
        fail "/bin/true failed inside the guest (rc=$?)"
    fi

    disp=${WAYLAND_DISPLAY:-}
    xdg=${XDG_RUNTIME_DIR:-}
    if [ -z "$disp" ] || [ -z "$xdg" ]; then
        skip "WAYLAND_DISPLAY/XDG_RUNTIME_DIR not set in this shell -- desktop session not started, or this terminal was not launched by ArchBox (CHECKLIST M3)"
    else
        pass "WAYLAND_DISPLAY=$disp XDG_RUNTIME_DIR=$xdg"
        case "$disp" in
            */*) sock=$disp ;;
            *)   sock=$xdg/$disp ;;
        esac
        if [ -S "$sock" ]; then
            pass "Wayland socket present: $sock"
        else
            fail "Wayland socket missing: $sock (compositor up? see WaylandSession log)"
        fi
    fi
    info "for the full M1-M4 in-guest suite run modules/tests/on-device/run-all.sh (CHECKLIST.md)"
    finish
fi

# ------------------------------------------------------------------ host mode
printf '=== guest-smoke (host, via adb + run-as) ===\n'

ADB=${ADB:-adb}
if ! command -v "$ADB" >/dev/null 2>&1 && [ ! -x "$ADB" ]; then
    skip "adb not runnable ('$ADB' not on PATH and not an executable path) -- set ADB=<path-to-adb.exe> or use install-and-launch.ps1's pinned SDK"
    finish
fi
info "adb: $ADB"

SERIAL_opt=()
if [ -n "${ADB_SERIAL:-}" ]; then
    SERIAL_opt=(-s "$ADB_SERIAL")
    info "serial filter: $ADB_SERIAL"
fi

# 0. Usable device?
dev_list=$("$ADB" "${SERIAL_opt[@]}" devices 2>/dev/null | tr -d '\r')
usable=0
printf '%s\n' "$dev_list" | while IFS='	' read -r _serial _state _rest; do
    [ "$_state" = "device" ] && printf 'FOUND\n'
done | grep -q FOUND && usable=1
if [ "$usable" -eq 0 ]; then
    info "adb devices output: $dev_list"
    skip "no usable device attached (none / offline / unauthorized) -- connect a phone with USB debugging, then rerun"
    finish
fi
pass "a usable device is attached"

ras() { "$ADB" "${SERIAL_opt[@]}" shell run-as "$PKG" "$@" 2>/dev/null | tr -d '\r'; }
# rc-preserving variant (no pipe): >/dev/null keeps $? == remote exit code.
ras_rc() { "$ADB" "${SERIAL_opt[@]}" shell run-as "$PKG" "$@" >/dev/null 2>&1; }

# 1. run-as (app-private access; works only for debuggable builds, which
#    includes app/build/outputs/apk/debug/app-debug.apk).
if printf '%s' "$(ras id)" | grep -q 'uid='; then
    pass "run-as $PKG works (debuggable build: $(ras id))"
else
    skip "run-as $PKG denied -- release/non-debuggable build cannot be inspected from adb shell; use the in-app terminal or LoaderProbe log markers instead (README.md step 4/5)"
    finish
fi

# 2. Rootfs installed? (<files>/archroot/current marker -> gen-N/,
#    or a dir/symlink named "current" in alternate layouts.)
#    NOTE: no `run-as ... sh -c '...'` here -- adb shell re-joins argv
#    with spaces, so a -c script would be re-parsed by the remote shell
#    and mangled. Single-command probes (ls/test/cat) only.
rootfs=""
cur_perm=$(ras ls -ld "$FILES/archroot/current" 2>/dev/null | cut -c1)
case "$cur_perm" in
    d|l)
        rootfs=$FILES/archroot/current
        info "archroot/current is a directory/symlink -- using it as the rootfs (alternate layout)"
        ;;
    -)
        gen=$(ras cat "$FILES/archroot/current" | tr -d ' \r\n')
        info "archroot/current marker: '$gen'"
        case "$gen" in
            ''|*[!0-9]*)
                fail "archroot/current marker is not a generation number: '$gen'"
                ;;
            *)
                rootfs=$FILES/archroot/gen-$gen
                ;;
        esac
        ;;
    *)
        skip "no rootfs yet (archroot/current listing: '${cur_perm:-<unreadable>}') -- first install not done; complete it in the app UI (CHECKLIST M0, README.md step 3), then rerun"
        finish
        ;;
esac

if [ -n "$rootfs" ]; then
    if ras_rc test -d "$rootfs"; then
        pass "current rootfs directory exists: $rootfs"
        for need in usr/bin/bash usr/bin/true lib/ld-linux-aarch64.so.1; do
            if ras_rc test -e "$rootfs/$need"; then
                pass "rootfs contains $need"
            else
                fail "rootfs missing $need (incomplete extraction/provisioning?)"
            fi
        done
        info "archroot top level: $(ras ls "$FILES/archroot" | tr '\n' ' ')"
    else
        fail "rootfs directory named by the marker does not exist: $rootfs"
    fi
fi

# 2b. Direct-exec limitation probe (evidence only; never gated).
#     Expected to fail on a healthy rootfs -- see LIMITATION above.
#     Called directly (not via ras) with PIPESTATUS so the real remote
#     exit code and the kernel's error text survive into the transcript.
if [ -n "$rootfs" ]; then
    direct_out=$("$ADB" "${SERIAL_opt[@]}" shell run-as "$PKG" "$rootfs/usr/bin/true" 2>&1 | tr -d '\r')
    direct_rc=${PIPESTATUS[0]}
    info "direct-exec probe rc=$direct_rc out='$direct_out'"
    skip "executing a guest glibc binary from adb shell/run-as is impossible by design (host kernel resolves the guest PT_INTERP ld-linux on the host fs, not in the rootfs) -- use LoaderProbeActivity (execGuest via ld-linux) or the in-app terminal; see header LIMITATION"
fi

# 3. Desktop runtime socket (only exists once the desktop is started).
rt_list=$(ras ls -l "$FILES/.wayland-rt" 2>/dev/null)
if printf '%s' "$rt_list" | grep -q 'wayland-0'; then
    if printf '%s\n' "$rt_list" | grep -E '^s[^ ]* +[^ ]* +[^ ]* +[^ ]* +[^ ]* +[^ ]* +[^ ]* +[^ ]* +wayland-0$' >/dev/null 2>&1 \
       || printf '%s\n' "$rt_list" | grep -E '^s.*wayland-0' >/dev/null 2>&1; then
        pass ".wayland-rt/wayland-0 socket present (desktop session has been started)"
    else
        fail ".wayland-rt/wayland-0 listed but is not a socket: $(printf '%s\n' "$rt_list" | grep wayland-0 | head -n 1)"
    fi
else
    info ".wayland-rt listing: '${rt_list:-<absent>}'"
    skip "no .wayland-rt/wayland-0 socket yet -- desktop not started; start it in the app UI, then rerun (socket check is part of CHECKLIST M3)"
fi

# 4. Log markers (evidence). ARCHBOX_PROBE lines only exist after the
#    LoaderProbe activity has run (README.md step 4).
probe_hits=$("$ADB" "${SERIAL_opt[@]}" logcat -d -s ARCHBOX_PROBE:V ARCHBOX:V AndroidRuntime:E 2>/dev/null \
    | tr -d '\r' | grep 'ARCHBOX_PROBE' | tail -n 10)
if [ -n "$probe_hits" ]; then
    pass "ARCHBOX_PROBE markers in logcat:"
    printf '%s\n' "$probe_hits" | sed 's/^/INFO:   /'
else
    skip "no ARCHBOX_PROBE markers in logcat yet -- run LoaderProbe first: adb shell am start -n $PKG/com.archbox.debugprobe.LoaderProbeActivity (README.md step 4)"
fi
recent=$("$ADB" "${SERIAL_opt[@]}" logcat -d -s ARCHBOX:V 2>/dev/null | tr -d '\r' | tail -n 5)
[ -n "$recent" ] && { info "last ARCHBOX lines:"; printf '%s\n' "$recent" | sed 's/^/INFO:   /'; }

skip "in-guest automation from the host stops here by design -- run the remaining M1/M2 checks inside the ArchBox terminal: bash ~/Android/Download/archbox-checks/run-all.sh (CHECKLIST.md), or: bash guest-smoke.sh --guest"

finish
