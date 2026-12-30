#!/usr/bin/env bash
# run-all.sh -- run every on-device check and aggregate PASS/FAIL.
#
# Run inside the Arch guest, from the directory containing the scripts:
#     bash run-all.sh
# (Uses bash if available, else sh. Order: bash, net, pacman, wayland --
# wayland last because it briefly opens a foot window on screen.)
#
# Each check script prints its own PASS/FAIL lines and a final
# `RESULT: PASS|FAIL (<name>)` line, and exits 0/1 to match. This script
# runs them all (continuing past failures) and prints one summary line
# per check plus an overall verdict.
#
# Safe / idempotent: safe to rerun; check-pacman removes `hello` after
# itself, check-wayland reaps its foot process.
# Exit code: 0 = all PASS, 1 = at least one FAIL/missing.
set -u

DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
RUNNER=sh
if command -v bash >/dev/null 2>&1; then
    RUNNER=bash
fi

pass_count=0
fail_count=0
failed_names=""

printf '=== ArchBox on-device checks (run-all) ===\n'
printf 'INFO: scripts dir: %s\n' "$DIR"
printf 'INFO: runner: %s\n' "$RUNNER"
printf 'INFO: date: %s\n' "$(date 2>/dev/null || echo unknown)"

for name in check-bash check-net check-pacman check-wayland; do
    script=$DIR/$name.sh
    printf '\n----- %s -----\n' "$name"
    if [ ! -f "$script" ]; then
        printf 'FAIL: %s missing (%s)\n' "$name" "$script"
        fail_count=$((fail_count + 1))
        failed_names="$failed_names $name"
        continue
    fi
    "$RUNNER" "$script"
    rc=$?
    if [ "$rc" -eq 0 ]; then
        printf 'PASS: %s\n' "$name"
        pass_count=$((pass_count + 1))
    else
        printf 'FAIL: %s (exit %d)\n' "$name" "$rc"
        fail_count=$((fail_count + 1))
        failed_names="$failed_names $name"
    fi
done

total=$((pass_count + fail_count))
printf '\nSUMMARY: %d passed, %d failed, %d total\n' "$pass_count" "$fail_count" "$total"
if [ "$fail_count" -eq 0 ]; then
    printf 'OVERALL: PASS\n'
    exit 0
fi
printf 'OVERALL: FAIL (failed:%s)\n' "$failed_names"
exit 1
