#!/usr/bin/env bash
# check-wayland.sh -- Wayland client check: env, socket, weston-info and/or foot.
#
# Run inside the Arch guest AFTER the ArchBox compositor/session is up
# (the launcher must have exported WAYLAND_DISPLAY=wayland-0 and
# XDG_RUNTIME_DIR=<host .wayland-rt dir>):
#     bash check-wayland.sh
#
# What it verifies:
#   - WAYLAND_DISPLAY is set, XDG_RUNTIME_DIR exists, the socket file exists
#   - a real client works: `weston-info` runs, and/or `foot` launches and
#     stays alive (foot shows `archbox-foot-ok` for ~3 seconds)
# Manual step: while foot is up, capture a screenshot of the device screen
# (from the host machine:  adb exec-out screencap -p > foot.png ) and
# confirm the foot window/text is visible. The script cannot screenshot
# the Android surface itself.
#
# Safe / idempotent: foot is killed/reaped by the script (trap included);
# nothing is left running. weston-info is a short-lived query client.
# Exit code: 0 = PASS, 1 = FAIL. Last line is `RESULT: PASS|FAIL (check-wayland)`.
set -u

fail=0
client_ok=0
foot_pid=""
pass() { printf 'PASS: %s\n' "$1"; }
fail_line() { printf 'FAIL: %s\n' "$1"; fail=1; }
finish() {
    if [ "$fail" -eq 0 ]; then
        printf 'RESULT: PASS (check-wayland)\n'
        exit 0
    fi
    printf 'RESULT: FAIL (check-wayland)\n'
    exit 1
}
cleanup() {
    if [ -n "$foot_pid" ]; then
        kill "$foot_pid" >/dev/null 2>&1 || true
        wait "$foot_pid" 2>/dev/null || true
        foot_pid=""
    fi
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

printf '=== check-wayland ===\n'

disp=${WAYLAND_DISPLAY:-}
xdg=${XDG_RUNTIME_DIR:-}

# 1. Environment exported by the launcher.
if [ -n "$disp" ]; then
    pass "WAYLAND_DISPLAY=$disp"
else
    fail_line "WAYLAND_DISPLAY unset (launch the guest from ArchBox so the env sets wayland-0)"
fi
if [ -n "$xdg" ] && [ -d "$xdg" ]; then
    pass "XDG_RUNTIME_DIR exists: $xdg"
else
    fail_line "XDG_RUNTIME_DIR missing or not a directory: '$xdg'"
fi

# Socket path: WAYLAND_DISPLAY is normally a bare name resolved in
# XDG_RUNTIME_DIR, but tolerate an absolute path value too.
case "$disp" in
    */*) sock=$disp ;;
    "") sock="" ;;
    *) sock=$xdg/$disp ;;
esac
if [ -n "$sock" ] && [ -S "$sock" ]; then
    pass "Wayland socket present: $sock"
else
    fail_line "Wayland socket not found: '$sock' (compositor running? ARCHBOX/WaylandSession log?)"
fi

# 2a. weston-info (from the `weston` package), if installed.
if command -v weston-info >/dev/null 2>&1; then
    wout=$(weston-info 2>&1)
    wrc=$?
    printf 'INFO: weston-info (first lines):\n'
    printf '%s\n' "$wout" | head -n 5 | sed 's/^/INFO:   /'
    if [ "$wrc" -eq 0 ] && [ -n "$wout" ]; then
        pass "weston-info ran successfully"
        client_ok=1
    else
        fail_line "weston-info failed (rc=$wrc)"
    fi
else
    printf 'INFO: weston-info not installed (pacman -S weston); relying on foot below\n'
fi

# 2b. foot launch (from the `foot` package), if installed.
if command -v foot >/dev/null 2>&1; then
    if [ -n "$sock" ] && [ -S "$sock" ]; then
        printf 'INFO: launching foot for ~3s -- capture a screenshot NOW (adb exec-out screencap -p > foot.png)\n'
        printf 'INFO: the foot window should show: archbox-foot-ok\n'
        foot sh -c 'echo archbox-foot-ok; sleep 3' >/dev/null 2>&1 &
        foot_pid=$!
        sleep 1
        if kill -0 "$foot_pid" 2>/dev/null; then
            pass "foot launched and still running (pid $foot_pid)"
            client_ok=1
        else
            fail_line "foot exited immediately (check ARCHBOX/WaylandSession logcat)"
        fi
        # Let the 3s sleep finish, then reap; kill if it overstays.
        sleep 3
        if kill -0 "$foot_pid" 2>/dev/null; then
            kill "$foot_pid" >/dev/null 2>&1 || true
        fi
        wait "$foot_pid" 2>/dev/null || true
        foot_pid=""
        pass "foot window closed/reaped (screenshot is the manual evidence)"
    else
        fail_line "foot skipped: no Wayland socket to connect to"
    fi
else
    printf 'INFO: foot not installed (pacman -S foot); relying on weston-info above\n'
fi

# 3. At least one real client must have worked.
if [ "$client_ok" -eq 0 ]; then
    fail_line "no Wayland client verified (need weston-info success and/or a foot launch)"
fi

finish
