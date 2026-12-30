#!/usr/bin/env bash
# check-pacman.sh -- pacman cycle: sync DBs, install tiny `hello`, run it, remove it.
#
# Run inside the Arch guest (needs network + a synced mirror):
#     bash check-pacman.sh
#
# Safe / idempotent: installs and then removes the `hello` package. If
# `hello` was already installed it is removed by the final step as well,
# so a rerun always starts from the same clean state. A trap removes
# `hello` if the script is interrupted mid-cycle.
# Note: this uses `pacman -Sy` (DB refresh + install) per the milestone
# spec, NOT a full `-Syu`; the full upgrade is a manual M2 checklist step.
# Exit code: 0 = PASS, 1 = FAIL. Last line is `RESULT: PASS|FAIL (check-pacman)`.
set -u

fail=0
should_remove=0
pass() { printf 'PASS: %s\n' "$1"; }
fail_line() { printf 'FAIL: %s\n' "$1"; fail=1; }
finish() {
    if [ "$fail" -eq 0 ]; then
        printf 'RESULT: PASS (check-pacman)\n'
        exit 0
    fi
    printf 'RESULT: FAIL (check-pacman)\n'
    exit 1
}
cleanup() {
    if [ "$should_remove" -eq 1 ]; then
        printf 'INFO: cleanup: removing hello (trap)\n'
        pacman -R --noconfirm hello >/dev/null 2>&1 || true
        should_remove=0
    fi
}
trap cleanup EXIT

printf '=== check-pacman ===\n'

# 0. pacman present?
if ! command -v pacman >/dev/null 2>&1; then
    fail_line "pacman not found on PATH"
    finish
fi
pass "pacman present: $(command -v pacman)"

# 1. Refresh package databases (pacman -Sy). Output goes to the console.
printf 'INFO: running: pacman -Sy --noconfirm\n'
if pacman -Sy --noconfirm; then
    pass "pacman -Sy succeeded"
else
    fail_line "pacman -Sy failed (network? mirror? see output above)"
    finish
fi

# 2. Install the tiny `hello` package.
printf 'INFO: running: pacman -S --noconfirm --needed hello\n'
if pacman -S --noconfirm --needed hello; then
    should_remove=1
    pass "pacman -S hello succeeded"
else
    fail_line "pacman -S hello failed"
    finish
fi

# 3. Run it: GNU hello prints "Hello, world!".
if command -v hello >/dev/null 2>&1; then
    hout=$(hello 2>&1)
    printf 'INFO: hello output: %s\n' "$hout"
    case "$hout" in
        *Hello*) pass "hello runs and greets" ;;
        *) fail_line "hello output unexpected: '$hout'" ;;
    esac
else
    fail_line "hello binary not on PATH after install"
fi

# 4. Remove it and verify removal.
printf 'INFO: running: pacman -R --noconfirm hello\n'
if pacman -R --noconfirm hello; then
    should_remove=0
    pass "pacman -R hello succeeded"
else
    fail_line "pacman -R hello failed"
fi
if command -v hello >/dev/null 2>&1; then
    fail_line "hello still on PATH after removal"
else
    pass "hello gone from PATH after removal"
fi
if pacman -Q hello >/dev/null 2>&1; then
    fail_line "pacman -Q hello still succeeds after removal"
else
    pass "pacman -Q hello reports not installed"
fi

finish
