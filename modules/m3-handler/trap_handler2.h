#ifndef ARCHBOX_TRAP_HANDLER2_H
#define ARCHBOX_TRAP_HANDLER2_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * trap_handler2 -- evolved SIGSYS handler for the manual-map guest.
 *
 * Staging module (not yet wired into app/). Unlike the integrated
 * app/src/main/cpp/loader/trap.c, whose signal handler is lost across
 * execve() and whose filter therefore answers most syscalls with
 * filter-level errno only, this handler is designed to be installed
 * pre-jump by the manual-map loader in the *same* process image and to
 * keep running inside the guest afterwards (no execve in between, so
 * the SIGSYS disposition survives). That is what makes the
 * argument/state-dependent answers below (fake ids, path translation,
 * uname patching, execve re-entry) possible at all.
 *
 * Cross-module contracts owned by sibling m3 agents:
 *   - arch_guest_translate_path()  (m3-pathtrap): guest -> host path.
 *   - arch_guest_execve_reenter()  (m3-execve): nested guest exec.
 * This header declares both; this translation unit provides a weak
 * passthrough stub for the first and declares the second weak so the
 * handler links (and answers -ENOSYS for exec) when m3-execve has not
 * been linked in yet.
 */

#define ARCH_HANDLER_ALTSTACK_SIZE 65536 /* 64 KiB, see README.md */
#define ARCH_HANDLER_PATH_SCRATCH_SIZE 4096
#define ARCH_HANDLER_HOST_PREFIX_SIZE 512

/*
 * Loader text range (optional). If the manual-map loader links with
 * symbols named arch_loader_text_start / arch_loader_text_end (e.g.
 * from a linker script), arch_handler_install() copies them at install
 * time. The preferred mechanism for a manual-mapped image, whose
 * ranges are only known at load time, is
 * arch_handler_set_loader_text_range() called before install.
 * Trapped syscalls whose call address lies inside this range are NOT
 * given fake guest answers (see README.md "Loader-range rule").
 */
#if defined(__GNUC__) || defined(__clang__)
extern __attribute__((weak)) const char arch_loader_text_start[];
extern __attribute__((weak)) const char arch_loader_text_end[];
#endif

void arch_handler_set_loader_text_range(const void *start, const void *end);

/*
 * Install altstack + SIGSYS handler + seccomp filter. Call pre-jump,
 * in normal context, on the thread that will enter the guest.
 * Idempotent: a second call returns 0 without touching live state
 * (seccomp filters cannot be stacked twice usefully or removed).
 *
 *   log_fd           fd for the async-safe trap log; -1 = parse
 *                    ARCHBOX_TRAP_LOG_FD from the environment, absent
 *                    or invalid = logging disabled.
 *   fake_ids         NULL, or int[6] {ruid,euid,suid,rgid,egid,sgid}
 *                    with every value in [0, INT_MAX]. NULL = parse
 *                    ARCHBOX_IDS / ARCHBOX_FAKE_UID(_GID) from the
 *                    environment, defaulting to all-zero (fake root),
 *                    exactly as the Tier-0 handler does.
 *   host_root_prefix NULL/empty, or the host path of the guest rootfs
 *                    (e.g. ".../rootfs"). Only used to strip that
 *                    prefix from getcwd() results. Copied (bounded)
 *                    at install; trailing slashes are trimmed.
 *
 * Returns 0 installed, 1 skipped (seccomp unavailable; handler stays
 * installed but nothing traps), -1 invalid argument / sigaltstack /
 * sigaction failure. Callers should continue on 1, stop on -1 only if
 * they cannot tolerate an untrapped guest.
 */
int arch_handler_install(int log_fd, const int fake_ids[6],
                         const char *host_root_prefix);

/* Convenience wrapper: fake_ids taken from the environment. */
int arch_handler_install_from_env(int log_fd, const char *host_root_prefix);

int arch_handler_is_installed(void);

/*
 * (Re)arm the 64 KiB alternate signal stack for the *calling* thread.
 * sigaltstack is per-thread in the kernel; install arms the pre-jump
 * thread, and the loader's thread-creation path should call this for
 * every guest thread. Returns 0 on success, 1 on non-aarch64 stubs,
 * -1 on failure.
 */
int arch_handler_arm_altstack(void);

/*
 * Legacy pure nr-only answer table (same contract as Tier-0's
 * arch_trap_default_answer): argument-free answers only. The real
 * dispatcher in trap_handler2.c handles arg/state-dependent syscalls
 * before ever consulting this table.
 */
long arch_handler_default_answer(unsigned long nr);

/* Normal-context only (getenv/setenv/strtol). See README.md. */
int arch_handler_reload_ids_from_env(void);
void arch_handler_publish_ids_to_env(void);

/*
 * ---- m3-pathtrap contract ---------------------------------------------
 * Translate a guest absolute path to the host path the kernel should
 * open. Called from inside the SIGSYS handler: must be async-signal-
 * safe apart from using its caller-provided output buffer (no malloc,
 * no stdio, no locks that a signal could deadlock; readlink of
 * /proc/self/fd needs a sentinel raw svc if attempted -- see README).
 *
 * Returns:
 *   1  translated; `out` holds a NUL-terminated host path within cap.
 *   0  no translation; handler copies the guest path verbatim.
 *  -1  `out` too small for the translation (-> handler: -ENAMETOOLONG)
 *  -2  guest pointer invalid (-> handler: -EFAULT)
 * A weak passthrough stub (return 0) is provided in trap_handler2.c;
 * m3-pathtrap's strong definition overrides it at link time.
 */
int arch_guest_translate_path(const char *guest_path, char *out,
                              size_t out_cap);

/*
 * ---- m3-execve contract -----------------------------------------------
 * Re-entry hook for a nested guest execve/execveat, provided by
 * m3-execve (declared weak here: may be absent at link time).
 * Contract: on success the hook takes over the process image
 * (manual-maps the new guest program) and MUST NOT return to the
 * handler. If it returns at all, the handler answers -ENOSYS for the
 * trapped exec syscall. execveat with dirfd != AT_FDCWD is never
 * passed to the hook (handler answers -ENOSYS): the signature below
 * deliberately only forwards AT_FDCWD execs.
 */
#if defined(__GNUC__) || defined(__clang__)
extern __attribute__((weak)) void arch_guest_execve_reenter(
    int dirfd, const char *path, char *const argv[], char *const envp[],
    int flags);
#endif

#ifdef __cplusplus
}
#endif

#endif /* ARCHBOX_TRAP_HANDLER2_H */
