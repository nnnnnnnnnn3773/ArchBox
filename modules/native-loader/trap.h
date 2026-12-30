#ifndef ARCHBOX_TRAP_H
#define ARCHBOX_TRAP_H

#include <signal.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * Seccomp skeleton (aarch64 only, graceful no-op elsewhere / when the
 * kernel or Android policy refuses the filter).
 *
 * Installs a SIGSYS handler and a seccomp filter that returns
 * SECCOMP_RET_TRAP for a starter syscall set (mount, umount2, unshare,
 * pivot_root, module loading, kexec, clone3, mknod/mknodat). The handler
 * logs "nr + args" to log_fd and answers with arch_trap_default_answer().
 *
 * IMPORTANT: signal dispositions reset on execve(). The filter survives
 * exec, the handler does not. loader.c installs this in the child before
 * execve (covers the pre-exec window); libarchshim's constructor reinstalls
 * it inside the guest after exec. Without the shim, a trapped syscall in
 * the guest hits the default SIGSYS action and kills the guest.
 *
 * log_fd must be a valid, async-signal-safe fd (plain write() target).
 * Pass STDERR_FILENO for guest stderr, or an app-owned pipe/file fd > 2
 * (clear FD_CLOEXEC on it in the parent so it survives exec).
 *
 * Returns 0 = installed, 1 = skipped (not aarch64 / seccomp unavailable),
 * -1 = sigaction() failed. Callers should continue on any result: a guest
 * without the trap is worse than no guest, but far better than no exec.
 */
int arch_trap_install(int log_fd);

/* Non-zero once arch_trap_install() has installed filter + handler. */
int arch_trap_is_installed(void);

/*
 * Pure answer table used by the SIGSYS handler: the fake errno-style return
 * value written into x0 for a trapped syscall. Currently -ENOSYS for every
 * trapped syscall (the known-safe skeleton answer); per-syscall intended
 * final answers are TODO comments in trap.c. Kept pure/no libc calls so it
 * is safe inside a signal handler.
 */
long arch_trap_default_answer(unsigned long nr);

#ifdef __cplusplus
}
#endif

#endif /* ARCHBOX_TRAP_H */
