#ifndef ARCHBOX_TRAP_H
#define ARCHBOX_TRAP_H

#include <signal.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * Seccomp Tier-0 trap (aarch64 Linux only; graceful no-op elsewhere).
 *
 * Installs a SIGSYS handler plus a SECCOMP_RET_TRAP filter for the
 * skeleton set (mount/umount2/unshare/pivot_root/module loads/kexec/
 * clone3/mknod/mknodat) plus the identity/capability/prctl/uname/
 * signal syscalls listed in README.md. Tier-1 adds mknod/mknodat
 * fake-regular-file handling (char/block -> regular empty file for
 * fake-root, -EPERM otherwise; see trap.c handle_mknodat) and the
 * pure arch_trap_standin_path() helper below. Trapped syscalls are
 * answered in-process from cached fake-identity state; see README.md
 * for the full implemented-vs-TODO table.
 *
 * Identity state (all documented in README.md "State across exec"):
 *   - Default: ruid=euid=suid=rgid=egid=sgid=0 (guest boots fake-root).
 *   - ARCHBOX_FAKE_UID=<n> at install sets all three uid fields to n
 *     (ARCHBOX_FAKE_GID likewise for gids, if present).
 *   - ARCHBOX_IDS="ruid,euid,suid,rgid,egid,sgid" at install wins over
 *     ARCHBOX_FAKE_* and is how state survives a guest execve(): at
 *     install time (normal context, NOT in the handler) the shim
 *     repoints the environ ARCHBOX_IDS entry at a static cache buffer
 *     that the handler rewrites in place on every identity mutation.
 *     setenv()/unsetenv()/getenv() are NOT async-signal-safe and are
 *     never called from the handler; the handler only reads/writes
 *     the cached integers and that cached string buffer.
 *
 * IMPORTANT: signal dispositions reset on execve(). The filter survives
 * exec, the handler does not. loader.c installs this in the child before
 * execve (covers the pre-exec window); libarchshim's constructor reinstalls
 * it inside the guest after exec (that reinstall is also what re-reads
 * ARCHBOX_IDS). Without the shim, a trapped syscall in the guest hits the
 * default SIGSYS action and kills the guest.
 *
 * Returns 0 = installed, 1 = skipped (not aarch64 / seccomp unavailable),
 * -1 = sigaction() failed. Callers should continue on any result: a guest
 * without the trap is worse than no guest, but far better than no exec.
 *
 * log_fd: explicit fd wins. If log_fd < 0, install parses
 * ARCHBOX_TRAP_LOG_FD from the environment (decimal, cached into a
 * static at install time); if that is absent/invalid, logging is
 * disabled (-1). log_fd must be a plain write() target valid in the
 * guest (clear FD_CLOEXEC on it in the parent so it survives exec).
 */
int arch_trap_install(int log_fd);

/* Non-zero once arch_trap_install() has installed filter + handler. */
int arch_trap_is_installed(void);

/*
 * Legacy pure nr-only answer table, kept for API compatibility with the
 * skeleton. The real handler (arch_sigsys_handler in trap.c) dispatches
 * argument/state-dependent syscalls (identity setters, prctl, capget,
 * uname, signals) BEFORE falling back to this table, so it is only
 * authoritative for argument-free answers:
 *   -ENOSYS  clone3, mknod/mknodat (legacy table only; the real handler
 *            intercepts mknod/mknodat first -- Tier-1, see below), and
 *            every arg-dependent nr
 *   -EPERM   mount, umount2, pivot_root, unshare, setns, module loads,
 *            kexec_load/kexec_file_load
 *   -EINVAL  seccomp
 *   0/-EPERM chroot, by fake euid==0 (handler checks the same)
 *   cached id getuid/geteuid/getgid/getegid (single-value getters)
 * Never call this from new code expecting a complete answer; it exists
 * so existing callers/tests that link against the skeleton keep working.
 */
long arch_trap_default_answer(unsigned long nr);

/*
 * NORMAL-CONTEXT ONLY (not async-signal-safe; uses getenv/strtol).
 * Re-read ARCHBOX_IDS (then ARCHBOX_FAKE_UID/ARCHBOX_FAKE_GID) from the
 * environment into the cached fake-identity state and refresh the
 * cached ARCHBOX_IDS= string buffer. Called by arch_trap_install();
 * exported so a future execve interposer / shim constructor can refresh
 * deliberately. Do NOT call mid-process expecting mutations to survive:
 * a successful parse replaces the cached ids wholesale.
 * Returns 1 if a valid ARCHBOX_IDS was parsed, else 0.
 */
int arch_trap_reload_ids_from_env(void);

/*
 * NORMAL-CONTEXT ONLY (may call setenv() when ARCHBOX_IDS is missing).
 * Publish the current cached ids: formats the static ARCHBOX_IDS=
 * cache buffer from the cached integers and (re)points the environ
 * entry at that buffer, so a subsequent guest execve(..., environ)
 * carries the current values without the handler ever calling setenv.
 * Called by arch_trap_install(); also the hook a future execve
 * interposer in pathshim.c should call right before execve if the
 * guest unsetenv()'d/replaced ARCHBOX_IDS behind our back.
 */
void arch_trap_publish_ids_to_env(void);

/*
 * Tier-1 stand-in path helper (PURE function defined in trap.c).
 *
 * If `guest_path` is an absolute /proc/... or /sys/... path (exact
 * "/proc"/"/sys" or under them at a '/' boundary) and `archbox_root`
 * is non-empty, writes
 *   <archbox_root>/usr/lib/archbox-standin<guest_path>
 * NUL-terminated into `out` and returns 0. Trailing '/'s on the root
 * are normalised (root "/" yields "/usr/lib/archbox-standin/...").
 * Returns -1 for any other input, NULL args, or out_cap too small.
 * Pure string work only: no getenv/malloc/filesystem access, and
 * errno is left untouched, so callers may invoke it from any context
 * (normal or, in future, the SIGSYS handler). Tier-0 trap.c traps no
 * path syscalls and does no path translation, so the actual
 * ENOENT/EACCES retry currently lives in pathshim.c, which calls
 * this helper with getenv("ARCHBOX_ROOT") -- see README.md.
 */
int arch_trap_standin_path(const char *archbox_root, const char *guest_path,
                           char *out, size_t out_cap);

#ifdef __cplusplus
}
#endif

#endif /* ARCHBOX_TRAP_H */
