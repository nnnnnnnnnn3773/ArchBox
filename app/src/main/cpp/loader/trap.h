#ifndef ARCHBOX_TRAP_H
#define ARCHBOX_TRAP_H

#include <signal.h>
#include <stddef.h>

/* Tier-1 pure helper (all ABIs): build "<root>/usr/lib/archbox-standin<guest>"
 * for /proc//sys guest paths; -1 when not applicable / buffer too small. */
int arch_trap_standin_path(const char *archbox_root, const char *guest_path,
                           char *out, size_t out_cap);

#ifdef __cplusplus
extern "C" {
#endif

/*
 * Seccomp Tier-0 trap (aarch64 Linux only; graceful no-op elsewhere).
 *
 * Installs a SIGSYS handler plus a SECCOMP_RET_TRAP filter for the
 * skeleton set (mount/umount2/unshare/pivot_root/module loads/kexec/
 * clone3/mknod/mknodat) plus the identity/capability/prctl/uname/
 * signal syscalls listed in README.md. Trapped syscalls are answered
 * in-process from cached fake-identity state; see README.md for the
 * full implemented-vs-TODO table.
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

/* Manual-map children only: call before arch_trap_install() so the
 * filter TRAPs identity/uname syscalls to the handler (which survives
 * there) instead of answering ERRNO. Default (execve loader) is off. */
void arch_trap_set_manual_mode(int on);

/* Cache the guest rootfs host path for execve path translation.
 * Normal context only (parent, pre-fork); bounded copy, no alloc. */
void arch_trap_set_guest_rootfs(const char *rootfs_host);

/* Non-zero once arch_trap_install() has installed filter + handler. */
int arch_trap_is_installed(void);

/*
 * Legacy pure nr-only answer table, kept for API compatibility with the
 * skeleton. The real handler (arch_sigsys_handler in trap.c) dispatches
 * argument/state-dependent syscalls (identity setters, prctl, capget,
 * uname, signals) BEFORE falling back to this table, so it is only
 * authoritative for argument-free answers:
 *   -ENOSYS  clone3, mknod/mknodat, and every arg-dependent nr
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

#ifdef __cplusplus
}
#endif

#endif /* ARCHBOX_TRAP_H */
