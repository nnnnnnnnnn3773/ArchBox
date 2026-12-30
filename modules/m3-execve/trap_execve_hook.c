#define _GNU_SOURCE 1

#include "trap_execve_hook.h"

#include <errno.h>
#include <string.h>
#include <unistd.h>

#if defined(__aarch64__) && defined(__linux__)
#include <sys/syscall.h>
#include <sys/ucontext.h>
#include <signal.h>
#include <fcntl.h>

#ifndef __NR_execve
#define __NR_execve 221
#endif
#ifndef __NR_execveat
#define __NR_execveat 281
#endif

/* Live state for the handler. Written only at install/phase entry
 * (normal context), read in the handler. Plain struct copy on the
 * handler stack per trap; no locking (single-writer at startup,
 * then read-only -- the same model as trap.c's cached ids). */
static arch_guest_exec_state_t g_hook_state;
static volatile sig_atomic_t g_hook_state_valid;
/* Recursion guard for the pass-through raw execve: if the filter
 * sentinel/IP ALLOW somehow misses, the raw svc re-traps; the nested
 * entry sees this and answers -ENOSYS (planted in the nested frame),
 * which makes the outer raw call fail cleanly instead of looping.
 * __thread: the trapped thread is already running guest/loader code
 * with TLS initialised (same assumption as trap.c t_in_passthrough). */
static __thread int t_in_execve_passthrough;

/* Sentinel pass-through scratch. Their addresses are the filter
 * sentinel in trap_execve_patch.inc: ALLOW iff
 *   arg0 == &g_arch_execve_scratch_path AND
 *   arg1 == g_arch_execve_scratch_argv AND
 *   arg2 == g_arch_execve_scratch_envp
 * for __NR_execve (execveat sentinel: arg1/arg2/arg3 at the shifted
 * positions). Only the two loader pass-through helpers below write
 * them, always with t_in_passthrough semantics: the nested trap, if
 * the sentinel somehow misses, sees a foreign filter and this code
 * must never recurse -- see arch_trap_handle_execve_entry(). */
char g_arch_execve_scratch_path[PATH_MAX];
char *g_arch_execve_scratch_argv[34];
char *g_arch_execve_scratch_envp[34];

void arch_trap_execve_set_state(const arch_guest_exec_state_t *st) {
    if (!st) {
        g_hook_state_valid = 0;
        return;
    }
    g_hook_state = *st;
    g_hook_state_valid = 1;
}

/* Copy a guest/loader string vector into a scratch pointer array.
 * Returns count or -1/E2BIG. Pointer copies only; strings stay put. */
static int copy_ptr_array(char *const *src, char **dst, int cap) {
    int n = 0;
    if (!src) {
        dst[0] = NULL;
        return 0;
    }
    for (; src[n] != NULL; n++) {
        if (n >= cap) {
            errno = E2BIG;
            return -1;
        }
        dst[n] = src[n];
    }
    dst[n] = NULL;
    return n;
}

long arch_trap_execve_passthrough(long nr, const unsigned long long a[6]) {
    if (nr == __NR_execve) {
        const char *path = (const char *)(uintptr_t)a[0];
        if (!path) {
            return -EINVAL;
        }
        size_t len = strlen(path);
        if (len >= sizeof(g_arch_execve_scratch_path)) {
            return -ENAMETOOLONG;
        }
        memcpy(g_arch_execve_scratch_path, path, len + 1);
        if (copy_ptr_array((char *const *)(uintptr_t)a[1],
                           g_arch_execve_scratch_argv,
                           32) < 0 ||
            copy_ptr_array((char *const *)(uintptr_t)a[2],
                           g_arch_execve_scratch_envp, 32) < 0) {
            return -E2BIG;
        }
        t_in_execve_passthrough = 1;
        long r = arch_loader_raw_execve(
            g_arch_execve_scratch_path, g_arch_execve_scratch_argv,
            g_arch_execve_scratch_envp);
        t_in_execve_passthrough = 0;
        return r < 0 ? r : -EIO;
    }
    if (nr == __NR_execveat) {
        const char *path = (const char *)(uintptr_t)a[1];
        if (!path) {
            return -EINVAL;
        }
        size_t len = strlen(path);
        if (len >= sizeof(g_arch_execve_scratch_path)) {
            return -ENAMETOOLONG;
        }
        memcpy(g_arch_execve_scratch_path, path, len + 1);
        if (copy_ptr_array((char *const *)(uintptr_t)a[2],
                           g_arch_execve_scratch_argv,
                           32) < 0 ||
            copy_ptr_array((char *const *)(uintptr_t)a[3],
                           g_arch_execve_scratch_envp, 32) < 0) {
            return -E2BIG;
        }
        t_in_execve_passthrough = 1;
        long r = arch_loader_raw_execveat(
            (int)(long)a[0], g_arch_execve_scratch_path,
            g_arch_execve_scratch_argv, g_arch_execve_scratch_envp,
            (int)a[4]);
        t_in_execve_passthrough = 0;
        return r < 0 ? r : -EIO;
    }
    return -ENOSYS;
}

/* aarch64 ucontext field extraction (regs[30] is LR). */
static void regs_from_uc(const void *uc, uintptr_t *pc, uintptr_t *lr,
                         uint64_t *sigmask_lo) {
    *pc = 0;
    *lr = 0;
    *sigmask_lo = 0;
    if (!uc) {
        return;
    }
    const ucontext_t *u = (const ucontext_t *)uc;
    *pc = (uintptr_t)u->uc_mcontext.pc;
    *lr = (uintptr_t)u->uc_mcontext.regs[30];
    /* uc_sigmask in the kernel/bionic signal frame is the kernel
     * sigset (8 bytes for 64 signals on asm-generic aarch64). */
    uint64_t m = 0;
    memcpy(&m, &u->uc_sigmask, sizeof(m) < sizeof(u->uc_sigmask)
                                   ? sizeof(m)
                                   : sizeof(u->uc_sigmask));
    *sigmask_lo = m;
}

long arch_trap_handle_execve_entry(long nr,
                                   const unsigned long long a[6],
                                   const void *uc) {
    arch_guest_exec_state_t st;
    uintptr_t pc = 0, lr = 0;
    uint64_t uc_mask = 0;
    regs_from_uc(uc, &pc, &lr, &uc_mask);

    if (t_in_execve_passthrough) {
        return -ENOSYS; /* nested pass-through trap: fail, never recurse */
    }

    if (!g_hook_state_valid) {
        /* No state registered (trap installed without this hook, or
         * install patch not applied): we cannot re-enter. Fail the
         * guest execve cleanly instead of letting it reach the
         * kernel with a host path. */
        return -ENOSYS;
    }
    st = g_hook_state;
    /* Cheap refresh of the loader text range: if the recorded range
     * is empty (sentinel-only build), caller_is_loader() is 0 for
     * everything and the sentinel pass-through below stays the only
     * loader path. */
    if (arch_execve_caller_is_loader(&st, pc, lr)) {
        return arch_trap_execve_passthrough(nr, a);
    }

    /* Guest execve. Record the pre-trap guest mask so reentry can
     * restore it (the handler frame has SIGSYS blocked). */
    st.saved_sigmask = uc_mask;
    st.saved_sigmask_valid = uc != NULL;

    if (nr == __NR_execve) {
        int rc = arch_guest_execve_reenter(
            &st, (const char *)(uintptr_t)a[0],
            (char *const *)(uintptr_t)a[1],
            (char *const *)(uintptr_t)a[2]);
        if (rc == 0) {
            return -EIO; /* unreachable: success never returns */
        }
        {
            int e = errno;
            return e ? -(long)e : -(long)EIO;
        }
    }
    if (nr == __NR_execveat) {
        int rc = arch_guest_execveat_reenter(
            &st, (int)(long)a[0], (const char *)(uintptr_t)a[1],
            (char *const *)(uintptr_t)a[2],
            (char *const *)(uintptr_t)a[3], (int)a[4]);
        if (rc == 0) {
            return -EIO; /* unreachable */
        }
        {
            int e = errno;
            return e ? -(long)e : -(long)EIO;
        }
    }
    return -ENOSYS;
}

#else /* !aarch64 linux: graceful stubs */

void arch_trap_execve_set_state(const arch_guest_exec_state_t *st) {
    (void)st;
}

long arch_trap_execve_passthrough(long nr, const unsigned long long a[6]) {
    (void)nr; (void)a;
    return -ENOSYS;
}

long arch_trap_handle_execve_entry(long nr,
                                   const unsigned long long a[6],
                                   const void *uc) {
    (void)nr; (void)a; (void)uc;
    return -ENOSYS;
}

#endif
