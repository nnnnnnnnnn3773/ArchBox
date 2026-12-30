#!/usr/bin/env bash
# check-net.sh -- network/DNS check via the guest resolv.conf.
#
# Run inside the Arch guest:
#     bash check-net.sh
#
# Verdict (PASS/FAIL) is based on DNS: /etc/resolv.conf must name a
# nameserver and `getent hosts` must resolve at least one host. The ping
# probe is ADVISORY only (prints PASS/WARN, never fails the verdict):
# ICMP ping commonly needs privileges an unprivileged proot guest does
# not have, even when DNS/network are perfectly healthy.
#
# Safe / idempotent: read-only probes, no state changes.
# Exit code: 0 = PASS, 1 = FAIL. Last line is `RESULT: PASS|FAIL (check-net)`.
set -u

fail=0
pass() { printf 'PASS: %s\n' "$1"; }
fail_line() { printf 'FAIL: %s\n' "$1"; fail=1; }
finish() {
    if [ "$fail" -eq 0 ]; then
        printf 'RESULT: PASS (check-net)\n'
        exit 0
    fi
    printf 'RESULT: FAIL (check-net)\n'
    exit 1
}

printf '=== check-net ===\n'

# 1. resolv.conf exists and names a server.
if [ -f /etc/resolv.conf ]; then
    printf 'INFO: /etc/resolv.conf:\n'
    sed 's/^/INFO:   /' /etc/resolv.conf
    if grep -q '^nameserver' /etc/resolv.conf 2>/dev/null; then
        pass "resolv.conf has a nameserver"
    else
        fail_line "resolv.conf has no nameserver line"
    fi
else
    fail_line "/etc/resolv.conf missing in guest"
fi

# 2. DNS resolution through resolv.conf (getent).
dns_ok=0
if command -v getent >/dev/null 2>&1; then
    for host in archlinux.org mirror.archlinux.org; do
        resolved=$(getent hosts "$host" 2>/dev/null)
        rc=$?
        if [ "$rc" -eq 0 ] && [ -n "$resolved" ]; then
            pass "getent hosts $host -> $(printf '%s' "$resolved" | head -n 1)"
            dns_ok=1
        else
            printf 'INFO: getent hosts %s failed (rc=%d)\n' "$host" "$rc"
        fi
    done
    if [ "$dns_ok" -eq 0 ]; then
        fail_line "getent could not resolve any host (DNS via resolv.conf broken?)"
    fi
else
    fail_line "getent not found (glibc guest expected)"
fi

# 3. Ping probe (advisory only -- does not affect the verdict).
if command -v ping >/dev/null 2>&1; then
    pout=$(ping -c 1 -W 3 1.1.1.1 2>&1)
    prc=$?
    # Show only the first line to keep output readable.
    printf 'INFO: ping first line: %s\n' "$(printf '%s' "$pout" | head -n 1)"
    if [ "$prc" -eq 0 ]; then
        pass "ping 1.1.1.1 succeeded (advisory)"
    else
        printf 'WARN: ping 1.1.1.1 failed (rc=%d) -- advisory only, often ICMP permissions under proot\n' "$prc"
    fi
else
    printf 'INFO: ping not installed -- advisory probe skipped\n'
fi

finish
