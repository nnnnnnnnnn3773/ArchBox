#!/usr/bin/env bash
# check-bash.sh -- smoke check: guest shell basics (echo, uname, id, bash).
#
# Run inside the Arch guest, e.g. from the ArchBox terminal:
#     bash check-bash.sh
# Running it from a host `adb shell` (mksh, no guest bash on PATH) will
# legitimately FAIL the bash-presence check -- that check needs the guest.
#
# Safe / idempotent: read-only, no state changes.
# Exit code: 0 = PASS, 1 = FAIL. Last line is `RESULT: PASS|FAIL (check-bash)`.
set -u

fail=0
pass() { printf 'PASS: %s\n' "$1"; }
fail_line() { printf 'FAIL: %s\n' "$1"; fail=1; }
finish() {
    if [ "$fail" -eq 0 ]; then
        printf 'RESULT: PASS (check-bash)\n'
        exit 0
    fi
    printf 'RESULT: FAIL (check-bash)\n'
    exit 1
}

printf '=== check-bash ===\n'

# 1. echo hello
out=$(echo hello 2>/dev/null)
rc=$?
if [ "$rc" -eq 0 ] && [ "$out" = "hello" ]; then
    pass "echo hello -> '$out'"
else
    fail_line "echo hello (rc=$rc, out='$out')"
fi

# 2. uname
u=$(uname -a 2>/dev/null)
rc=$?
printf 'INFO: uname -a: %s\n' "$u"
if [ "$rc" -eq 0 ] && [ -n "$u" ]; then
    pass "uname succeeded"
else
    fail_line "uname failed (rc=$rc)"
fi
case "$u" in
    Linux*) pass "uname reports Linux kernel" ;;
    *) fail_line "uname does not report Linux: '$u'" ;;
esac

# 3. id
i=$(id 2>/dev/null)
rc=$?
printf 'INFO: id: %s\n' "$i"
case "$i" in
    *uid=*) pass "id reports a uid" ;;
    *) fail_line "id output has no uid= (rc=$rc, out='$i')" ;;
esac

# 4. bash itself is present in the guest
if command -v bash >/dev/null 2>&1; then
    v=$(bash --version 2>/dev/null | head -n 1)
    pass "bash present: $v"
else
    fail_line "bash not found on PATH (run this inside the guest)"
fi

finish
