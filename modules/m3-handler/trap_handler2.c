#define _GNU_SOURCE 1

#include "trap_handler2.h"

#include <errno.h>
#include <stddef.h>
#include <stdint.h>
#include <string.h>
#include <unistd.h>

/*
 * Weak m3-pathtrap stub (all ABIs): passthrough. m3-pathtrap's strong
 * arch_guest_translate_path() overrides this at link time. Until it is
 * linked, every path syscall is executed verbatim against the host --
 * fail-open, documented in README.md. Kept outside the aarch64 block
 * so host builds link too.
 */
#if defined(__GNUC__) || defined(__clang__)
__attribute__((weak))
#endif
int arch_guest_translate_path(const char *guest_path, char *out,
                              size_t out_cap) {
    (void)guest_path;
    (void)out;
    (void)out_cap;
    return 0;
}

#if defined(__aarch64__) && defined(__linux__)

/* getenv/setenv/strtol/prctl/syscall below are used exclusively in
 * install-time functions, never in the handler path (the handler
 * audit in README.md is the enforcement checklist). */
#include <limits.h>
#include <stdlib.h>

#include <signal.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/ucontext.h>
#include <sys/utsname.h>

#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>

extern char **environ;

/* ------------------------------------------------------------------ */
/* Upstream UAPI constants (fallbacks only; <sys/prctl.h> wins).      */
/* Verified against include/uapi/linux/prctl.h:                       */
/*   PR_GET_DUMPABLE=3 PR_SET_DUMPABLE=4 PR_GET_KEEPCAPS=7             */
/*   PR_SET_KEEPCAPS=8 PR_GET_SECCOMP=21 PR_SET_SECCOMP=22             */
/*   PR_CAPBSET_READ=23 PR_CAPBSET_DROP=24 PR_GET_SECUREBITS=27        */
/*   PR_SET_SECUREBITS=28 PR_SET_NO_NEW_PRIVS=38                        */
/*   PR_GET_NO_NEW_PRIVS=39 PR_CAP_AMBIENT=47                           */
/* (21/27, not the 31/48 an earlier brief claimed -- see m1-trap.md.) */
/* ------------------------------------------------------------------ */
#ifndef PR_GET_DUMPABLE
#define PR_GET_DUMPABLE 3
#endif
#ifndef PR_SET_DUMPABLE
#define PR_SET_DUMPABLE 4
#endif
#ifndef PR_GET_KEEPCAPS
#define PR_GET_KEEPCAPS 7
#endif
#ifndef PR_SET_KEEPCAPS
#define PR_SET_KEEPCAPS 8
#endif
#ifndef PR_GET_SECCOMP
#define PR_GET_SECCOMP 21
#endif
#ifndef PR_SET_SECCOMP
#define PR_SET_SECCOMP 22
#endif
#ifndef PR_CAPBSET_READ
#define PR_CAPBSET_READ 23
#endif
#ifndef PR_CAPBSET_DROP
#define PR_CAPBSET_DROP 24
#endif
#ifndef PR_GET_SECUREBITS
#define PR_GET_SECUREBITS 27
#endif
#ifndef PR_SET_SECUREBITS
#define PR_SET_SECUREBITS 28
#endif
#ifndef PR_SET_NO_NEW_PRIVS
#define PR_SET_NO_NEW_PRIVS 38
#endif
#ifndef PR_GET_NO_NEW_PRIVS
#define PR_GET_NO_NEW_PRIVS 39
#endif
#ifndef PR_CAP_AMBIENT
#define PR_CAP_AMBIENT 47
#endif
#ifndef AUDIT_ARCH_AARCH64
#define AUDIT_ARCH_AARCH64 0xC00000B7u
#endif
#ifndef SECCOMP_MODE_FILTER
#define SECCOMP_MODE_FILTER 2
#endif
#ifndef AT_FDCWD
#define AT_FDCWD (-100)
#endif
#ifndef AT_EMPTY_PATH
#define AT_EMPTY_PATH 0x1000
#endif
#define AH2_CAP_LAST_CAP 40 /* CAP_LAST_CAP, <linux/capability.h> */
#ifndef _LINUX_CAPABILITY_VERSION_1
#define _LINUX_CAPABILITY_VERSION_1 0x19980330u
#endif
#ifndef _LINUX_CAPABILITY_VERSION_2
#define _LINUX_CAPABILITY_VERSION_2 0x20010522u
#endif
#ifndef _LINUX_CAPABILITY_VERSION_3
#define _LINUX_CAPABILITY_VERSION_3 0x20080522u
#endif
#define AH2_SIGSYS_BIT (1ULL << (SIGSYS - 1)) /* signal 31 -> bit 30 */
#define AH2_KERNEL_SIGSETSIZE 8              /* rt_* sigset size     */

/* ------------------------------------------------------------------ */
/* State. Handler-visible state is plain ints, static buffers and     */
/* __thread words only: no allocation, no libc beyond the             */
/* async-signal-safe shortlist (write/memcpy-grade loops, raw svc).   */
/* Threads share one fake credential store (per-process, documented   */
/* Tier-0 limitation; kernel creds are per-thread).                   */
/* ------------------------------------------------------------------ */
typedef volatile sig_atomic_t ah2_id_t;
static ah2_id_t g_ruid, g_euid, g_suid;
static ah2_id_t g_rgid, g_egid, g_sgid;
static char g_ids_env[96]; /* "ARCHBOX_IDS=r,e,s,rg,eg,sg", rewritten
                              in place; environ points here post-install */
static volatile sig_atomic_t g_log_fd = -1;
static volatile sig_atomic_t g_installed = 0;

/* Per-thread handler state. TLS access from the handler assumes the
 * trapping thread already runs guest/loader code with TLS set up
 * (same assumption as the Tier-0 t_in_passthrough guard). */
static __thread int t_in_handler;
static __thread uint64_t t_saved_mask;
static __thread int t_saved_mask_valid;
/* Alternate signal stack storage. The kernel altstack is per-thread,
 * so the buffer is __thread even though the brief said "per-process
 * static": one shared 64 KiB buffer corrupts when two threads trap
 * concurrently (both frames land on the same memory). Armed per
 * thread by arch_handler_arm_altstack(); see README.md risks. */
static __thread unsigned char t_altstack[ARCH_HANDLER_ALTSTACK_SIZE];

/* Pass-through scratch. Addresses are baked into the seccomp filter
 * at install time (sentinel ALLOW: trapped nr + arg == &scratch), so
 * these are process-global, not per-thread. Concurrent passthroughs
 * are serialised by g_scratch_lock (below); uname fills are identical
 * for every caller anyway, path/sigmask fills are not. */
static struct utsname g_uname_scratch;
static uint64_t g_sigmask_scratch;
static char g_path_scratch[ARCH_HANDLER_PATH_SCRATCH_SIZE];
static volatile int g_scratch_lock;

/* Host rootfs prefix for getcwd() stripping; written at install
 * (normal context) only, read lock-free in the handler. */
static char g_host_prefix[ARCH_HANDLER_HOST_PREFIX_SIZE];

/* Loader text range; 0/0 = check disabled. Set from the weak extern
 * symbols and/or arch_handler_set_loader_text_range() pre-install. */
static volatile uintptr_t g_loader_text_start;
static volatile uintptr_t g_loader_text_end;

/* Kernel-ABI sigaction (asm-generic: handler, flags, restorer, mask). */
struct ah2_kernel_sigaction {
    void (*handler)(int, siginfo_t *, void *);
    unsigned long flags;
    void (*restorer)(void);
    uint64_t mask;
};
static struct ah2_kernel_sigaction g_guest_sigsys_act;
static volatile sig_atomic_t g_guest_sigsys_act_valid = 0;

static void ah2_sigsys_handler(int sig, siginfo_t *info, void *context);

/* ------------------------------------------------------------------ */
/* Raw syscall: aarch64 svc #0, x8=nr, x0..x5=args, x0=result.        */
/* Only called from inside the handler, with t_in_handler == 1 and    */
/* (for trapped nrs) a sentinel-ALLOWed scratch/NULL argument.        */
/* ------------------------------------------------------------------ */
static long ah2_raw6(long nr, long a0, long a1, long a2, long a3, long a4,
                     long a5) {
    register long x0 asm("x0") = a0;
    register long x1 asm("x1") = a1;
    register long x2 asm("x2") = a2;
    register long x3 asm("x3") = a3;
    register long x4 asm("x4") = a4;
    register long x5 asm("x5") = a5;
    register long x8 asm("x8") = nr;
    asm volatile("svc #0"
                 : "+r"(x0)
                 : "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5), "r"(x8)
                 : "memory", "cc");
    return x0; /* raw kernel convention: -errno in x0 */
}

/* Spinlock for the shared passthrough scratch buffers. A thread that
 * traps while another thread holds the lock spins on its own altstack
 * (per-thread storage above makes that safe). The holder never waits
 * on the spinner, and self-recursion is impossible: a nested trap
 * takes the t_in_handler guard and returns -ENOSYS without touching
 * the lock. Caveat: a blocking passthrough (open of a FIFO) holds the
 * lock for its duration and stalls other trapped path syscalls;
 * see README.md risks. */
static void ah2_lock_scratch(void) {
    while (__atomic_exchange_n((int *)&g_scratch_lock, 1, __ATOMIC_ACQUIRE)) {
        do {
            asm volatile("yield" ::: "memory");
        } while (__atomic_load_n((int *)&g_scratch_lock, __ATOMIC_RELAXED));
    }
}

static void ah2_unlock_scratch(void) {
    __atomic_store_n((int *)&g_scratch_lock, 0, __ATOMIC_RELEASE);
}

/* ------------------------------------------------------------------ */
/* Hand-rolled formatting/logging (handler-safe: stack buffer only).  */
/* ------------------------------------------------------------------ */
static void ah2_buf_addn(char *buf, size_t *pos, size_t cap, const char *s,
                         size_t n) {
    if (*pos + n > cap) {
        return;
    }
    memcpy(buf + *pos, s, n);
    *pos += n;
}

static void ah2_buf_adds(char *buf, size_t *pos, size_t cap, const char *s) {
    /* strlen on literals/internal buffers only, never guest memory. */
    size_t n = 0;
    while (s[n] != '\0') {
        n++;
    }
    ah2_buf_addn(buf, pos, cap, s, n);
}

static void ah2_buf_add_u64(char *buf, size_t *pos, size_t cap,
                            unsigned long long v) {
    char tmp[24];
    size_t t = 0;
    if (v == 0) {
        tmp[t++] = '0';
    }
    while (v != 0) {
        tmp[t++] = (char)('0' + (v % 10u));
        v /= 10u;
    }
    while (t > 0) {
        t--;
        ah2_buf_addn(buf, pos, cap, &tmp[t], 1);
    }
}

static void ah2_buf_add_i64(char *buf, size_t *pos, size_t cap, long long v) {
    if (v < 0) {
        ah2_buf_addn(buf, pos, cap, "-", 1);
        ah2_buf_add_u64(buf, pos, cap, (unsigned long long)(-(v + 1)) + 1u);
    } else {
        ah2_buf_add_u64(buf, pos, cap, (unsigned long long)v);
    }
}

static void ah2_buf_add_hex(char *buf, size_t *pos, size_t cap,
                            unsigned long long v) {
    static const char digits[] = "0123456789abcdef";
    char tmp[18];
    size_t t = 0;
    ah2_buf_adds(buf, pos, cap, "0x");
    if (v == 0) {
        tmp[t++] = '0';
    }
    while (v != 0) {
        tmp[t++] = digits[v & 0xfu];
        v >>= 4;
    }
    while (t > 0) {
        t--;
        ah2_buf_addn(buf, pos, cap, &tmp[t], 1);
    }
}

static void ah2_write_all(int fd, const char *buf, size_t len) {
    while (len > 0) {
        ssize_t w = write(fd, buf, len);
        if (w <= 0) {
            return; /* one shot per chunk, no errno/EINTR games */
        }
        buf += (size_t)w;
        len -= (size_t)w;
    }
}

/* One log line per trap: nr, args as hex, answer. Also the unknown-nr
 * log the brief asks for (the dispatch default reports through here).
 * write(2) is on the POSIX async-signal-safe list. */
static void ah2_log_trap(long nr, const unsigned long long a[6], long ret) {
    int fd = (int)g_log_fd;
    if (fd < 0) {
        return;
    }
    char buf[256];
    size_t pos = 0;
    ah2_buf_adds(buf, &pos, sizeof(buf), "archbox-h2 nr=");
    ah2_buf_add_i64(buf, &pos, sizeof(buf), (long long)nr);
    for (int i = 0; i < 6; i++) {
        char tag[4];
        tag[0] = ' ';
        tag[1] = 'a';
        tag[2] = (char)('0' + i);
        tag[3] = '=';
        ah2_buf_addn(buf, &pos, sizeof(buf), tag, sizeof(tag));
        ah2_buf_add_hex(buf, &pos, sizeof(buf), a[i]);
    }
    ah2_buf_adds(buf, &pos, sizeof(buf), " ret=");
    ah2_buf_add_i64(buf, &pos, sizeof(buf), (long long)ret);
    ah2_buf_addn(buf, &pos, sizeof(buf), "\n", 1);
    ah2_write_all(fd, buf, pos);
}

/* Bounded copy from guest memory. Unlike the kernel we cannot return
 * -EFAULT for a bogus pointer that faults mid-copy (documented
 * divergence, same class as Tier-0); but a non-terminated string
 * within cap bytes is reported -ENAMETOOLONG instead of overreading
 * past cap. */
static long ah2_copy_guest_str(const char *src, char *dst, size_t cap) {
    if (!src || !dst || cap == 0) {
        return -EFAULT;
    }
    for (size_t i = 0; i + 1 < cap; i++) {
        char c = src[i];
        dst[i] = c;
        if (c == '\0') {
            return 0;
        }
    }
    return -ENAMETOOLONG;
}

static void ah2_copy_uts_field(char *dst, size_t cap, const char *src) {
    size_t i = 0;
    if (cap == 0) {
        return;
    }
    while (src && src[i] != '\0' && i + 1 < cap) {
        dst[i] = src[i];
        i++;
    }
    while (i < cap) {
        dst[i] = '\0';
        i++;
    }
}

/* Rewrite the ARCHBOX_IDS= cache string in place (handler-safe). */
static void ah2_sync_ids_env(void) {
    int v[6];
    v[0] = (int)g_ruid; v[1] = (int)g_euid; v[2] = (int)g_suid;
    v[3] = (int)g_rgid; v[4] = (int)g_egid; v[5] = (int)g_sgid;
    size_t pos = 0;
    size_t cap = sizeof(g_ids_env) - 1;
    ah2_buf_adds(g_ids_env, &pos, cap, "ARCHBOX_IDS=");
    for (int i = 0; i < 6; i++) {
        if (i > 0) {
            ah2_buf_addn(g_ids_env, &pos, cap, ",", 1);
        }
        ah2_buf_add_u64(g_ids_env, &pos, cap,
                        (unsigned long long)(unsigned int)v[i]);
    }
    g_ids_env[pos] = '\0';
}

/* ------------------------------------------------------------------ */
/* Normal-context parsing/publishing (install time only).             */
/* ------------------------------------------------------------------ */
static int ah2_parse_uint_strict(const char *s, long *out) {
    if (!s || !*s) {
        return 0;
    }
    long v = 0;
    for (const char *p = s; *p; p++) {
        if (*p < '0' || *p > '9') {
            return 0;
        }
        v = v * 10 + (*p - '0');
        if (v > INT_MAX) {
            return 0;
        }
    }
    *out = v;
    return 1;
}

static int ah2_parse_ids_value(const char *s, int out[6]) {
    if (!s) {
        return 0;
    }
    const char *p = s;
    for (int i = 0; i < 6; i++) {
        long v = 0;
        int ndigits = 0;
        while (*p >= '0' && *p <= '9') {
            v = v * 10 + (*p - '0');
            if (v > INT_MAX) {
                return 0;
            }
            p++;
            ndigits++;
        }
        if (ndigits == 0) {
            return 0;
        }
        out[i] = (int)v;
        if (i < 5) {
            if (*p != ',') {
                return 0;
            }
            p++;
        }
    }
    return *p == '\0';
}

int arch_handler_reload_ids_from_env(void) {
    int ids[6];
    const char *v = getenv("ARCHBOX_IDS");
    if (v && ah2_parse_ids_value(v, ids)) {
        g_ruid = ids[0]; g_euid = ids[1]; g_suid = ids[2];
        g_rgid = ids[3]; g_egid = ids[4]; g_sgid = ids[5];
        ah2_sync_ids_env();
        return 1;
    }
    long n;
    v = getenv("ARCHBOX_FAKE_UID");
    if (v && ah2_parse_uint_strict(v, &n)) {
        g_ruid = g_euid = g_suid = (int)n;
    }
    v = getenv("ARCHBOX_FAKE_GID");
    if (v && ah2_parse_uint_strict(v, &n)) {
        g_rgid = g_egid = g_sgid = (int)n;
    }
    ah2_sync_ids_env();
    return 0;
}

void arch_handler_publish_ids_to_env(void) {
    ah2_sync_ids_env();
    if (!environ) {
        return;
    }
    const size_t prefix_len = sizeof("ARCHBOX_IDS=") - 1;
    for (char **e = environ; *e; e++) {
        if (strncmp(*e, "ARCHBOX_IDS=", prefix_len) == 0) {
            *e = g_ids_env;
            return;
        }
    }
    if (setenv("ARCHBOX_IDS", g_ids_env + prefix_len, 1) == 0) {
        for (char **e = environ; *e; e++) {
            if (strncmp(*e, "ARCHBOX_IDS=", prefix_len) == 0) {
                *e = g_ids_env;
                return;
            }
        }
    }
}

/* ------------------------------------------------------------------ */
/* Identity: getters return the cache; setters mutate it with         */
/* kernel-like checks (fake-root euid/egid==0 may set anything;      */
/* anyone else only to a current real/effective/saved id).            */
/* ------------------------------------------------------------------ */
static int ah2_uid_privileged(void) { return g_euid == 0; }
static int ah2_gid_privileged(void) { return g_egid == 0; }

static int ah2_id_allowed(unsigned int target, ah2_id_t *r, ah2_id_t *e,
                          ah2_id_t *s, int privileged) {
    if (privileged) {
        return 1;
    }
    return (int)target == (int)*r || (int)target == (int)*e ||
           (int)target == (int)*s;
}

/* setuid/setgid: privileged sets all three; unprivileged sets euid
 * and saved follows euid unless euid becomes the old ruid. */
static long ah2_set_one(ah2_id_t *r, ah2_id_t *e, ah2_id_t *s, int priv,
                        unsigned int target) {
    if (target > (unsigned int)INT_MAX) {
        return -EINVAL; /* includes (uid_t)-1 for the plain forms */
    }
    if (priv) {
        *r = *e = *s = (int)target;
        return 0;
    }
    if (!ah2_id_allowed(target, r, e, s, 0)) {
        return -EPERM;
    }
    {
        int old_r = (int)*r;
        *e = (int)target;
        if ((int)target != old_r) {
            *s = (int)target;
        }
    }
    return 0;
}

/* setreuid/setregid: (uid_t)-1 = leave unchanged; saved becomes the
 * new euid when ruid was set, or euid was set to != old ruid. */
static long ah2_set_re(ah2_id_t *r, ah2_id_t *e, ah2_id_t *s, int priv,
                       unsigned int want_r, unsigned int want_e) {
    int old_r = (int)*r, old_e = (int)*e, old_s = (int)*s;
    int new_r = old_r, new_e = old_e;
    if (want_r != (unsigned int)-1) {
        if (want_r > (unsigned int)INT_MAX) {
            return -EINVAL;
        }
        if (!ah2_id_allowed(want_r, r, e, s, priv)) {
            return -EPERM;
        }
        new_r = (int)want_r;
    }
    if (want_e != (unsigned int)-1) {
        if (want_e > (unsigned int)INT_MAX) {
            return -EINVAL;
        }
        if (!ah2_id_allowed(want_e, r, e, s, priv)) {
            return -EPERM;
        }
        new_e = (int)want_e;
    }
    *r = new_r;
    *e = new_e;
    if (want_r != (unsigned int)-1 ||
        (want_e != (unsigned int)-1 && new_e != old_r)) {
        *s = new_e;
    }
    (void)old_e;
    (void)old_s;
    return 0;
}

/* setresuid/setresgid: (uid_t)-1 = leave unchanged. Documented
 * simplification (mirrors the setreuid rule): an explicit euid
 * change without an explicit suid drags saved along unless euid
 * becomes the old ruid. */
static long ah2_set_res(ah2_id_t *r, ah2_id_t *e, ah2_id_t *s, int priv,
                        unsigned int want_r, unsigned int want_e,
                        unsigned int want_s) {
    ah2_id_t *trio[3];
    unsigned int want[3];
    int oldv[3];
    int newv[3];
    trio[0] = r; trio[1] = e; trio[2] = s;
    want[0] = want_r; want[1] = want_e; want[2] = want_s;
    oldv[0] = (int)*r; oldv[1] = (int)*e; oldv[2] = (int)*s;
    newv[0] = oldv[0]; newv[1] = oldv[1]; newv[2] = oldv[2];
    for (int i = 0; i < 3; i++) {
        if (want[i] == (unsigned int)-1) {
            continue;
        }
        if (want[i] > (unsigned int)INT_MAX) {
            return -EINVAL;
        }
        if (!ah2_id_allowed(want[i], trio[0], trio[1], trio[2], priv)) {
            return -EPERM;
        }
        newv[i] = (int)want[i];
    }
    *r = newv[0];
    *e = newv[1];
    *s = newv[2];
    if (want[1] != (unsigned int)-1 && want[2] == (unsigned int)-1 &&
        newv[1] != oldv[0]) {
        *s = newv[1];
    }
    return 0;
}

static long ah2_handle_identity(unsigned long nr, unsigned long long a[6]) {
    long rc = -ENOSYS;
    switch (nr) {
#ifdef __NR_getuid
    case __NR_getuid:
        return (long)g_ruid;
#endif
#ifdef __NR_geteuid
    case __NR_geteuid:
        return (long)g_euid;
#endif
#ifdef __NR_getgid
    case __NR_getgid:
        return (long)g_rgid;
#endif
#ifdef __NR_getegid
    case __NR_getegid:
        return (long)g_egid;
#endif
#ifdef __NR_getresuid
    case __NR_getresuid: {
        uid_t *r = (uid_t *)(uintptr_t)a[0];
        uid_t *e = (uid_t *)(uintptr_t)a[1];
        uid_t *s = (uid_t *)(uintptr_t)a[2];
        if (r) *r = (uid_t)g_ruid;
        if (e) *e = (uid_t)g_euid;
        if (s) *s = (uid_t)g_suid;
        return 0;
    }
#endif
#ifdef __NR_getresgid
    case __NR_getresgid: {
        uid_t *r = (uid_t *)(uintptr_t)a[0];
        uid_t *e = (uid_t *)(uintptr_t)a[1];
        uid_t *s = (uid_t *)(uintptr_t)a[2];
        if (r) *r = (uid_t)g_rgid;
        if (e) *e = (uid_t)g_egid;
        if (s) *s = (uid_t)g_sgid;
        return 0;
    }
#endif
#ifdef __NR_setuid
    case __NR_setuid:
        rc = ah2_set_one(&g_ruid, &g_euid, &g_suid, ah2_uid_privileged(),
                         (unsigned int)a[0]);
        break;
#endif
#ifdef __NR_setgid
    case __NR_setgid:
        rc = ah2_set_one(&g_rgid, &g_egid, &g_sgid, ah2_gid_privileged(),
                         (unsigned int)a[0]);
        break;
#endif
#ifdef __NR_setreuid
    case __NR_setreuid:
        rc = ah2_set_re(&g_ruid, &g_euid, &g_suid, ah2_uid_privileged(),
                        (unsigned int)a[0], (unsigned int)a[1]);
        break;
#endif
#ifdef __NR_setregid
    case __NR_setregid:
        rc = ah2_set_re(&g_rgid, &g_egid, &g_sgid, ah2_gid_privileged(),
                        (unsigned int)a[0], (unsigned int)a[1]);
        break;
#endif
#ifdef __NR_setresuid
    case __NR_setresuid:
        rc = ah2_set_res(&g_ruid, &g_euid, &g_suid, ah2_uid_privileged(),
                         (unsigned int)a[0], (unsigned int)a[1],
                         (unsigned int)a[2]);
        break;
#endif
#ifdef __NR_setresgid
    case __NR_setresgid:
        rc = ah2_set_res(&g_rgid, &g_egid, &g_sgid, ah2_gid_privileged(),
                         (unsigned int)a[0], (unsigned int)a[1],
                         (unsigned int)a[2]);
        break;
#endif
#ifdef __NR_setfsuid
    case __NR_setfsuid:
        /* No-op by design (fsuid == euid invariant, not tracked in
         * ARCHBOX_IDS): returns the previous fsuid, which under the
         * invariant is the unchanged euid. Disallowed changes are
         * silently ignored, like the kernel. */
        return (long)g_euid;
#endif
#ifdef __NR_setfsgid
    case __NR_setfsgid:
        return (long)g_egid;
#endif
    default:
        return -ENOSYS; /* unreachable: dispatcher checks membership */
    }
    if (rc == 0) {
        ah2_sync_ids_env();
    }
    return rc;
}

static int ah2_is_identity_nr(long nr) {
    switch (nr) {
#ifdef __NR_getuid
    case __NR_getuid:
#endif
#ifdef __NR_geteuid
    case __NR_geteuid:
#endif
#ifdef __NR_getgid
    case __NR_getgid:
#endif
#ifdef __NR_getegid
    case __NR_getegid:
#endif
#ifdef __NR_getresuid
    case __NR_getresuid:
#endif
#ifdef __NR_getresgid
    case __NR_getresgid:
#endif
#ifdef __NR_setuid
    case __NR_setuid:
#endif
#ifdef __NR_setreuid
    case __NR_setreuid:
#endif
#ifdef __NR_setresuid
    case __NR_setresuid:
#endif
#ifdef __NR_setgid
    case __NR_setgid:
#endif
#ifdef __NR_setregid
    case __NR_setregid:
#endif
#ifdef __NR_setresgid
    case __NR_setresgid:
#endif
#ifdef __NR_setfsuid
    case __NR_setfsuid:
#endif
#ifdef __NR_setfsgid
    case __NR_setfsgid:
#endif
        return 1;
    default:
        return 0;
    }
}

/* getgroups/setgroups: exactly one supplementary group is modelled
 * (egid). setgroups is a root no-op; the list is never read/stored. */
static long ah2_handle_getgroups(unsigned long long a[6]) {
    size_t size = (size_t)a[0];
    gid_t *list = (gid_t *)(uintptr_t)a[1];
    if (size == 0) {
        return 1;
    }
    if (!list) {
        return -EFAULT;
    }
    list[0] = (gid_t)g_egid;
    return 1;
}

static long ah2_handle_setgroups(unsigned long long a[6]) {
    if (!ah2_gid_privileged()) {
        return -EPERM;
    }
    if ((size_t)a[0] > 0 && (uintptr_t)a[1] == 0) {
        return -EFAULT;
    }
    return 0;
}

struct ah2_cap_header {
    uint32_t version;
    int32_t pid;
};
struct ah2_cap_data {
    uint32_t effective;
    uint32_t permitted;
    uint32_t inheritable;
};

static int ah2_cap_words(uint32_t version) {
    if (version == _LINUX_CAPABILITY_VERSION_3) {
        return 2;
    }
    if (version == _LINUX_CAPABILITY_VERSION_1 ||
        version == _LINUX_CAPABILITY_VERSION_2) {
        return 1; /* compat: one word covers caps 0..31 */
    }
    return -1;
}

static long ah2_handle_capget(unsigned long long a[6]) {
    struct ah2_cap_header *hdr =
        (struct ah2_cap_header *)(uintptr_t)a[0];
    struct ah2_cap_data *data = (struct ah2_cap_data *)(uintptr_t)a[1];
    if (!hdr) {
        return -EFAULT;
    }
    int words = ah2_cap_words(hdr->version);
    if (words < 0) {
        return -EINVAL;
    }
    /* pid ignored: we answer fabricated "self" caps (all-ones for
     * fake-root, zero otherwise). */
    if (data) {
        uint32_t v = ah2_uid_privileged() ? 0xffffffffu : 0u;
        for (int i = 0; i < words; i++) {
            data[i].effective = v;
            data[i].permitted = v;
            data[i].inheritable = v;
        }
    }
    return 0;
}

static long ah2_handle_capset(unsigned long long a[6]) {
    struct ah2_cap_header *hdr =
        (struct ah2_cap_header *)(uintptr_t)a[0];
    if (!hdr) {
        return -EFAULT;
    }
    if (ah2_cap_words(hdr->version) < 0) {
        return -EINVAL;
    }
    return 0; /* fabricated caps: nothing real to set */
}

/* ------------------------------------------------------------------ */
/* uname: real passthrough into scratch (sentinel ALLOW), then patch */
/* nodename/release. Kernel sysname/machine/version survive except   */
/* version/domainname normalisation matching the Tier-0 answers.     */
/* Lock held across the copy-out: the scratch is process-global.     */
/* ------------------------------------------------------------------ */
static long ah2_handle_uname(unsigned long long a[6]) {
#ifndef __NR_uname
    (void)a;
    return -ENOSYS;
#else
    struct utsname *guest = (struct utsname *)(uintptr_t)a[0];
    if (!guest) {
        return -EFAULT;
    }
    ah2_lock_scratch();
    long raw = ah2_raw6(__NR_uname, (long)(uintptr_t)&g_uname_scratch,
                        0, 0, 0, 0, 0);
    if (raw < 0) {
        ah2_unlock_scratch();
        return raw;
    }
    ah2_copy_uts_field(guest->sysname, sizeof(guest->sysname),
                       g_uname_scratch.sysname);
    ah2_copy_uts_field(guest->nodename, sizeof(guest->nodename), "archbox");
    ah2_copy_uts_field(guest->release, sizeof(guest->release),
                       "7.4.0-archbox");
    ah2_copy_uts_field(guest->version, sizeof(guest->version),
                       "#1 SMP PREEMPT_DYNAMIC archbox");
    ah2_copy_uts_field(guest->machine, sizeof(guest->machine),
                       g_uname_scratch.machine);
    ah2_copy_uts_field(guest->domainname, sizeof(guest->domainname),
                       "(none)");
    ah2_unlock_scratch();
    return 0;
#endif
}

/* prctl subset. Kernel contracts differ per op and are honoured:
 * PR_GET_DUMPABLE/PR_GET_KEEPCAPS store through arg2;
 * PR_GET_NO_NEW_PRIVS/PR_GET_SECUREBITS return the value in the
 * return register and must NOT dereference arg2 (canonical callers
 * pass no pointer). Everything outside the subset is refused loudly. */
static long ah2_handle_prctl(unsigned long long a[6]) {
    unsigned long op = (unsigned long)a[0];
    unsigned long arg2 = (unsigned long)a[1];
    switch (op) {
    case PR_SET_NO_NEW_PRIVS:
    case PR_SET_DUMPABLE:
    case PR_CAPBSET_DROP:
    case PR_SET_KEEPCAPS:
    case PR_SET_SECUREBITS:
    case PR_CAP_AMBIENT: /* any sub-operation */
        return 0;
    case PR_GET_DUMPABLE:
    case PR_GET_KEEPCAPS:
        if (arg2) {
            *(volatile int *)(uintptr_t)arg2 = 0;
        }
        return 0;
    case PR_GET_NO_NEW_PRIVS:
    case PR_GET_SECUREBITS:
        return 0; /* value-in-register getters: deliberately no store */
    case PR_GET_SECCOMP:
        return 0; /* brief-mandated plain 0 (kernel would say 2) */
    case PR_CAPBSET_READ:
        return (arg2 <= (unsigned long)AH2_CAP_LAST_CAP) ? 1 : -EINVAL;
    default:
        return -EINVAL; /* incl. PR_SET_SECCOMP (22) */
    }
}

/* ------------------------------------------------------------------ */
/* Signal virtualisation (minimal). Guest rt_sigprocmask sets are     */
/* stripped of SIGSYS before reaching the kernel, so the trap signal  */
/* can never be blocked out from under us. Guest SIGSYS rt_sigaction */
/* is sequestered (stored, never installed): the real kernel         */
/* disposition stays ours. This is safe here precisely because the    */
/* handler survives in the manually-mapped guest -- the integrated    */
/* trap.c had to ALLOW SIGSYS installs after execve instead.         */
/* ------------------------------------------------------------------ */
static void ah2_copy_kernel_sigaction(struct ah2_kernel_sigaction *dst,
                                      const struct ah2_kernel_sigaction *src) {
    dst->handler = src->handler;
    dst->flags = src->flags;
    dst->restorer = src->restorer;
    dst->mask = src->mask;
}

static long ah2_handle_rt_sigaction(unsigned long long a[6]) {
#ifndef __NR_rt_sigaction
    (void)a;
    return -ENOSYS;
#else
    long signum = (long)a[0];
    struct ah2_kernel_sigaction *act =
        (struct ah2_kernel_sigaction *)(uintptr_t)a[1];
    struct ah2_kernel_sigaction *oldact =
        (struct ah2_kernel_sigaction *)(uintptr_t)a[2];
    if ((long)a[3] != AH2_KERNEL_SIGSETSIZE) {
        return -EINVAL;
    }
    if (signum < 1 || signum > 64) {
        return -EINVAL;
    }
    if (signum != SIGSYS) {
        /* Filter ALLOWs non-SIGSYS straight to the kernel; this raw
         * passthrough only serves a lower platform filter that trapped
         * it anyway. A re-trap lands in the t_in_handler guard. */
        return ah2_raw6(__NR_rt_sigaction, a[0], a[1], a[2], a[3], 0, 0);
    }
    struct ah2_kernel_sigaction prev;
    int prev_valid = (int)g_guest_sigsys_act_valid;
    if (prev_valid) {
        ah2_copy_kernel_sigaction(&prev, &g_guest_sigsys_act);
    }
    if (act) {
        ah2_copy_kernel_sigaction(&g_guest_sigsys_act, act);
        g_guest_sigsys_act_valid = 1;
    }
    if (oldact) {
        if (prev_valid) {
            ah2_copy_kernel_sigaction(oldact, &prev);
        } else {
            oldact->handler = ah2_sigsys_handler;
            oldact->flags = (unsigned long)SA_SIGINFO;
            oldact->restorer = NULL;
            oldact->mask = 0;
        }
    }
    return 0;
#endif
}

static long ah2_handle_rt_sigprocmask(unsigned long long a[6]) {
#ifndef __NR_rt_sigprocmask
    (void)a;
    return -ENOSYS;
#else
    if ((long)a[3] != AH2_KERNEL_SIGSETSIZE) {
        return -EINVAL;
    }
    if (!(uintptr_t)a[1]) {
        /* Pure query: filter ALLOWs arg1==NULL; passthrough serves
         * the platform-trapped case. Kernel answer is authoritative
         * (its mask can never contain SIGSYS: every set passing
         * through here is stripped). */
        return ah2_raw6(__NR_rt_sigprocmask, a[0], 0, a[2], a[3], 0, 0);
    }
    uint64_t cleaned = *(uint64_t *)(uintptr_t)a[1];
    cleaned &= ~AH2_SIGSYS_BIT;
    ah2_lock_scratch();
    g_sigmask_scratch = cleaned;
    long raw = ah2_raw6(__NR_rt_sigprocmask, a[0],
                        (long)(uintptr_t)&g_sigmask_scratch, a[2], a[3],
                        0, 0);
    ah2_unlock_scratch();
    return raw;
#endif
}

/* Handler-entry mask save: query-only (set==NULL, sentinel ALLOW)
 * into per-thread storage -- no shared scratch, no lock. The kernel
 * already blocks SIGSYS (plus the empty sa_mask) while the handler
 * runs because SA_NODEFER is deliberately not set; entry/exit only
 * guarantees a saved guest mask can never reintroduce the SIGSYS bit
 * (exit restores only if the bit somehow got set -- see handler). */
static void ah2_save_mask(void) {
#ifdef __NR_rt_sigprocmask
    t_saved_mask_valid = 0;
    long rc = ah2_raw6(__NR_rt_sigprocmask, SIG_BLOCK, 0,
                       (long)(uintptr_t)&t_saved_mask,
                       AH2_KERNEL_SIGSETSIZE, 0, 0);
    if (rc == 0) {
        t_saved_mask_valid = 1;
    }
#endif
}

static void ah2_restore_mask_if_needed(void) {
#ifdef __NR_rt_sigprocmask
    if (t_saved_mask_valid && (t_saved_mask & AH2_SIGSYS_BIT)) {
        ah2_lock_scratch();
        g_sigmask_scratch = t_saved_mask & ~AH2_SIGSYS_BIT;
        (void)ah2_raw6(__NR_rt_sigprocmask, SIG_SETMASK,
                       (long)(uintptr_t)&g_sigmask_scratch, 0,
                       AH2_KERNEL_SIGSETSIZE, 0, 0);
        ah2_unlock_scratch();
    }
    t_saved_mask_valid = 0;
#endif
}

/* ------------------------------------------------------------------ */
/* Path syscalls. The guest path (always arg1 except getcwd) is       */
/* materialised into g_path_scratch -- translated by m3-pathtrap or   */
/* copied verbatim -- and the real syscall is issued from the handler */
/* with arg1 == &g_path_scratch, which the filter sentinel ALLOWs.    */
/* Always copying (even for passthrough) is what makes the sentinel   */
/* usable: a raw svc with the original guest pointer would re-trap.   */
/* Blocking note: the raw svc runs to completion on the altstack, so  */
/* a blocking open/fstat simply waits in the handler with the         */
/* interrupted guest context saved in the ucontext -- acceptable M1   */
/* semantics (the guest thread waits, like any syscall). It does hold */
/* g_scratch_lock meanwhile; see README risks.                         */
/* ------------------------------------------------------------------ */
static long ah2_handle_getcwd(unsigned long long a[6]) {
#ifndef __NR_getcwd
    (void)a;
    return -ENOSYS;
#else
    char *guest_buf = (char *)(uintptr_t)a[0];
    size_t guest_cap = (size_t)a[1];
    if (!guest_buf || guest_cap == 0) {
        return -EFAULT;
    }
    ah2_lock_scratch();
    long raw = ah2_raw6(__NR_getcwd, (long)(uintptr_t)g_path_scratch,
                        (long)sizeof(g_path_scratch), 0, 0, 0, 0);
    if (raw < 0) {
        ah2_unlock_scratch();
        return raw;
    }
    /* raw > 0 is the kernel's byte count including the NUL. Strip the
     * host rootfs prefix when the cwd lives under it: exact match ->
     * "/", prefix + "/..." -> the part from that slash. Anything else
     * (cwd outside the rootfs) is copied verbatim -- a documented
     * host-path leak until Tier-1 /proc faking lands. */
    const char *src = g_path_scratch;
    size_t plen = 0;
    while (g_host_prefix[plen] != '\0') {
        plen++;
    }
    if (plen > 1) {
        size_t i = 0;
        while (i < plen && g_path_scratch[i] == g_host_prefix[i]) {
            i++;
        }
        if (i == plen && g_path_scratch[plen] == '\0') {
            src = "/";
        } else if (i == plen && g_path_scratch[plen] == '/') {
            src = g_path_scratch + plen;
        }
    }
    /* Bounded copy into the guest buffer; kernel getcwd contract on
     * overflow is -ERANGE. */
    size_t len = 0;
    long rc = 0;
    for (;;) {
        char c = src[len];
        if (len + 1 >= guest_cap) {
            rc = -ERANGE;
            break;
        }
        guest_buf[len] = c;
        len++;
        if (c == '\0') {
            break;
        }
    }
    ah2_unlock_scratch();
    if (rc != 0) {
        return rc;
    }
    return (long)len; /* bytes incl. NUL, like the kernel */
#endif
}

static long ah2_handle_path(unsigned long nr, unsigned long long a[6]) {
#ifdef __NR_getcwd
    if (nr == (unsigned long)__NR_getcwd) {
        return ah2_handle_getcwd(a);
    }
#endif
    const char *guest_path = (const char *)(uintptr_t)a[1];
    /* AT_EMPTY_PATH forms may pass an empty/NULL pathname operating
     * on dirfd itself. Flag position: newfstatat a3, statx a2. An
     * empty string in scratch is equivalent for the kernel here. */
    int empty_path = 0;
#ifdef __NR_newfstatat
    if (nr == (unsigned long)__NR_newfstatat &&
        ((unsigned long)a[3] & (unsigned long)AT_EMPTY_PATH)) {
        empty_path = 1;
    }
#endif
#ifdef __NR_statx
    if (nr == (unsigned long)__NR_statx &&
        ((unsigned long)a[2] & (unsigned long)AT_EMPTY_PATH)) {
        empty_path = 1;
    }
#endif
    if (!guest_path && !empty_path) {
        return -EFAULT;
    }

    ah2_lock_scratch();
    if (empty_path && (!guest_path || guest_path[0] == '\0')) {
        g_path_scratch[0] = '\0';
    } else {
        int tr = arch_guest_translate_path(guest_path, g_path_scratch,
                                           sizeof(g_path_scratch));
        if (tr == 0) {
            /* Passthrough (relative path, /proc//dev allowlist, or
             * m3-pathtrap not linked): verbatim copy, then raw svc
             * with the scratch pointer. Relative resolution is the
             * kernel's job against the (host) dirfd/cwd -- see the
             * documented ".." escape caveat in README.md. */
            long crc = ah2_copy_guest_str(guest_path, g_path_scratch,
                                          sizeof(g_path_scratch));
            if (crc < 0) {
                ah2_unlock_scratch();
                return crc;
            }
        } else if (tr < 0) {
            ah2_unlock_scratch();
            return (tr == -2) ? -EFAULT : -ENAMETOOLONG;
        }
        /* tr == 1: scratch already holds the translation (contract). */
    }
    /* All other args pass through untouched: dirfd a0, and for
     * openat2 the struct open_how* a2 (its ->resolve flags are NOT
     * validated in M1 -- documented risk), newfstatat buf/flags,
     * statx mask/buf, faccessat mode/flags, readlinkat buf/size. */
    long raw = ah2_raw6((long)nr, a[0], (long)(uintptr_t)g_path_scratch,
                        a[2], a[3], a[4], a[5]);
    ah2_unlock_scratch();
    return raw;
}

static int ah2_is_path_nr(long nr) {
    switch (nr) {
#ifdef __NR_openat
    case __NR_openat:
#endif
#ifdef __NR_openat2
    case __NR_openat2:
#endif
#ifdef __NR_newfstatat
    case __NR_newfstatat:
#endif
#ifdef __NR_statx
    case __NR_statx:
#endif
#ifdef __NR_faccessat
    case __NR_faccessat:
#endif
#ifdef __NR_faccessat2
    case __NR_faccessat2:
#endif
#ifdef __NR_readlinkat
    case __NR_readlinkat:
#endif
#ifdef __NR_getcwd
    case __NR_getcwd:
#endif
        return 1;
    default:
        return 0;
    }
}

/* execve/execveat: delegate to m3-execve's re-entry hook. The hook
 * must not return on success (contract in the header); if it does --
 * or is not linked -- the guest sees -ENOSYS rather than a real
 * host exec of guest paths. execveat with dirfd != AT_FDCWD cannot
 * be represented to the hook and is refused the same way. */
static long ah2_handle_execve(unsigned long nr, unsigned long long a[6]) {
    int dirfd = AT_FDCWD;
    const char *path = NULL;
    unsigned long long argv_raw = 0, envp_raw = 0;
    unsigned long long flags_raw = 0;
#ifdef __NR_execveat
    if (nr == (long)__NR_execveat) {
        dirfd = (int)a[0];
        path = (const char *)(uintptr_t)a[1];
        argv_raw = a[2];
        envp_raw = a[3];
        flags_raw = a[4];
        if (dirfd != AT_FDCWD) {
            return -ENOSYS;
        }
    } else
#endif
    {
        path = (const char *)(uintptr_t)a[0];
        argv_raw = a[1];
        envp_raw = a[2];
    }
    if (!path) {
        return -EFAULT;
    }
#if defined(__GNUC__) || defined(__clang__)
    if (!arch_guest_execve_reenter) {
        return -ENOSYS;
    }
    arch_guest_execve_reenter(
        dirfd, path, (char *const *)(uintptr_t)argv_raw,
        (char *const *)(uintptr_t)envp_raw, (int)flags_raw);
    return -ENOSYS; /* hook returned: it did not take over */
#else
    (void)dirfd;
    (void)flags_raw;
    return -ENOSYS;
#endif
}

/* Argument-free answers (also the public legacy table). */
long arch_handler_default_answer(unsigned long nr) {
    switch (nr) {
#ifdef __NR_getuid
    case __NR_getuid:
        return (long)g_ruid;
#endif
#ifdef __NR_geteuid
    case __NR_geteuid:
        return (long)g_euid;
#endif
#ifdef __NR_getgid
    case __NR_getgid:
        return (long)g_rgid;
#endif
#ifdef __NR_getegid
    case __NR_getegid:
        return (long)g_egid;
#endif
#ifdef __NR_mount
    case __NR_mount:
#endif
#ifdef __NR_umount2
    case __NR_umount2:
#endif
#ifdef __NR_unshare
    case __NR_unshare:
#endif
#ifdef __NR_setns
    case __NR_setns:
#endif
#ifdef __NR_pivot_root
    case __NR_pivot_root:
#endif
#ifdef __NR_delete_module
    case __NR_delete_module:
#endif
#ifdef __NR_init_module
    case __NR_init_module:
#endif
#ifdef __NR_finit_module
    case __NR_finit_module:
#endif
#ifdef __NR_kexec_load
    case __NR_kexec_load:
#endif
#ifdef __NR_kexec_file_load
    case __NR_kexec_file_load:
        return -EPERM;
#endif
#ifdef __NR_clone3
    case __NR_clone3:
        return -ENOSYS; /* glibc/musl fall back to clone() */
#endif
#ifdef __NR_seccomp
    case __NR_seccomp:
        return -EINVAL;
#endif
#ifdef __NR_chroot
    case __NR_chroot:
        return ah2_uid_privileged() ? 0 : -EPERM; /* fake-root no-op */
#endif
#if defined(__NR_mknod) && (!defined(__NR_mknodat) || __NR_mknod != __NR_mknodat)
    case __NR_mknod: /* skipped where mknod aliases mknodat */
        return -ENOSYS;
#endif
#ifdef __NR_mknodat
    case __NR_mknodat:
        return -ENOSYS;
#endif
    default:
        return -ENOSYS;
    }
}

static long ah2_dispatch(long nr, unsigned long long a[6]) {
    if (nr < 0) {
        return -ENOSYS;
    }
    if (ah2_is_identity_nr(nr)) {
        return ah2_handle_identity((unsigned long)nr, a);
    }
    if (ah2_is_path_nr(nr)) {
        return ah2_handle_path((unsigned long)nr, a);
    }
#ifdef __NR_uname
    if (nr == __NR_uname) {
        return ah2_handle_uname(a);
    }
#endif
#ifdef __NR_prctl
    if (nr == __NR_prctl) {
        return ah2_handle_prctl(a);
    }
#endif
#ifdef __NR_capget
    if (nr == __NR_capget) {
        return ah2_handle_capget(a);
    }
#endif
#ifdef __NR_capset
    if (nr == __NR_capset) {
        return ah2_handle_capset(a);
    }
#endif
#ifdef __NR_getgroups
    if (nr == __NR_getgroups) {
        return ah2_handle_getgroups(a);
    }
#endif
#ifdef __NR_setgroups
    if (nr == __NR_setgroups) {
        return ah2_handle_setgroups(a);
    }
#endif
#ifdef __NR_rt_sigaction
    if (nr == __NR_rt_sigaction) {
        return ah2_handle_rt_sigaction(a);
    }
#endif
#ifdef __NR_rt_sigprocmask
    if (nr == __NR_rt_sigprocmask) {
        return ah2_handle_rt_sigprocmask(a);
    }
#endif
#ifdef __NR_execve
    if (nr == __NR_execve) {
        return ah2_handle_execve(nr, a);
    }
#endif
#ifdef __NR_execveat
    if (nr == __NR_execveat) {
        return ah2_handle_execve(nr, a);
    }
#endif
    /* clone3/seccomp/privileged group and every unknown trapped nr
     * land here; the caller logs nr+args+ret for all of them. */
    return arch_handler_default_answer((unsigned long)nr);
}

/* ------------------------------------------------------------------ */
/* SIGSYS handler. Async-signal-safe by construction: no malloc, no   */
/* stdio, no getenv/setenv, no locks except the bounded scratch       */
/* spinlock held only around sentinel raw svcs. Reads the syscall     */
/* number from siginfo si_syscall (fallback: ucontext x8) and the     */
/* call address from si_call_addr (fallback: ucontext pc).            */
/* ------------------------------------------------------------------ */
static void ah2_sigsys_handler(int sig, siginfo_t *info, void *context) {
    (void)sig;
    ucontext_t *uc = (ucontext_t *)context;

    long nr = -1;
    unsigned long long a[6] = {0, 0, 0, 0, 0, 0};
    uintptr_t call_addr = 0;
    if (uc) {
        nr = (long)uc->uc_mcontext.regs[8];
        call_addr = (uintptr_t)uc->uc_mcontext.pc;
        for (int i = 0; i < 6; i++) {
            a[i] = (unsigned long long)uc->uc_mcontext.regs[i];
        }
    }
    if (info) {
        if (info->si_syscall > 0) {
            nr = (long)info->si_syscall;
        }
        if (info->si_call_addr) {
            call_addr = (uintptr_t)info->si_call_addr;
        }
    }

    long ret;
    if (t_in_handler) {
        /* Recursive trap: a passthrough raw svc re-trapped despite
         * its sentinel (lower platform filter won) or guest code
         * somehow entered the handler while already inside. Never
         * recurse, never touch the scratch lock: answer -ENOSYS in
         * this nested frame; the outer handler sees it as the raw
         * result and propagates/degrades. */
        ret = -ENOSYS;
        ah2_log_trap(nr, a, ret);
        if (uc) {
            uc->uc_mcontext.regs[0] = (unsigned long long)(long long)ret;
            uc->uc_mcontext.pc += 4;
        }
        return;
    }

    t_in_handler = 1;
    ah2_save_mask(); /* query only; sentinel ALLOW (arg1 == NULL) */

    uintptr_t range_start = g_loader_text_start;
    uintptr_t range_end = g_loader_text_end;
    if (range_start != 0 && range_end > range_start &&
        call_addr >= range_start && call_addr < range_end) {
        /* Loader-range rule: syscalls issued by the loader/handler
         * image itself must not receive fake guest answers. We
         * cannot "run it for real" from here (the svc would just
         * re-trap), so the honest in-handler answer is -ENOSYS and
         * skip the svc. Loader code that needs a real trapped nr
         * must issue it before install, or via one of the sentinel
         * passthrough forms. Passthrough svcs from this handler
         * never reach this branch in the normal case: they are
         * sentinel-ALLOWed by our filter, and if a lower filter
         * traps one anyway the t_in_handler guard above fires
         * first. */
        ret = -ENOSYS;
    } else {
        ret = ah2_dispatch(nr, a);
    }

    ah2_restore_mask_if_needed();
    t_in_handler = 0;
    ah2_log_trap(nr, a, ret);

    /* Skip the trapped svc and plant the answer. Without pc += 4 the
     * kernel re-executes the syscall and traps forever.
     * TODO(device): verify pc-relative skipping on the Android
     * kernel + guest glibc build (same open item as Tier-0). */
    if (uc) {
        uc->uc_mcontext.regs[0] = (unsigned long long)(long long)ret;
        uc->uc_mcontext.pc += 4;
    }
}

/* ------------------------------------------------------------------ */
/* Trapped set. Every dispatched nr must appear here (or in a         */
/* sentinel special case), or it silently runs untrapped against the  */
/* real kernel. clone3/seccomp are filter-ERRNO (answers survive     */
/* even if a handler were ever lost); their handler cases exist for   */
/* the platform-traps-above-us case.                                  */
/* ------------------------------------------------------------------ */
static const unsigned int kAh2TrapNrs[] = {
#ifdef __NR_mount
    __NR_mount,
#endif
#ifdef __NR_umount2
    __NR_umount2,
#endif
#ifdef __NR_unshare
    __NR_unshare,
#endif
#ifdef __NR_setns
    __NR_setns,
#endif
#ifdef __NR_pivot_root
    __NR_pivot_root,
#endif
#ifdef __NR_delete_module
    __NR_delete_module,
#endif
#ifdef __NR_init_module
    __NR_init_module,
#endif
#ifdef __NR_finit_module
    __NR_finit_module,
#endif
#ifdef __NR_kexec_load
    __NR_kexec_load,
#endif
#ifdef __NR_kexec_file_load
    __NR_kexec_file_load,
#endif
#ifdef __NR_clone3
    __NR_clone3,
#endif
#ifdef __NR_mknod
    __NR_mknod,
#endif
#ifdef __NR_mknodat
    __NR_mknodat,
#endif
#ifdef __NR_seccomp
    __NR_seccomp,
#endif
#ifdef __NR_chroot
    __NR_chroot,
#endif
#ifdef __NR_getuid
    __NR_getuid,
#endif
#ifdef __NR_geteuid
    __NR_geteuid,
#endif
#ifdef __NR_getgid
    __NR_getgid,
#endif
#ifdef __NR_getegid
    __NR_getegid,
#endif
#ifdef __NR_getresuid
    __NR_getresuid,
#endif
#ifdef __NR_getresgid
    __NR_getresgid,
#endif
#ifdef __NR_setuid
    __NR_setuid,
#endif
#ifdef __NR_setgid
    __NR_setgid,
#endif
#ifdef __NR_setreuid
    __NR_setreuid,
#endif
#ifdef __NR_setregid
    __NR_setregid,
#endif
#ifdef __NR_setresuid
    __NR_setresuid,
#endif
#ifdef __NR_setresgid
    __NR_setresgid,
#endif
#ifdef __NR_setfsuid
    __NR_setfsuid,
#endif
#ifdef __NR_setfsgid
    __NR_setfsgid,
#endif
#ifdef __NR_getgroups
    __NR_getgroups,
#endif
#ifdef __NR_setgroups
    __NR_setgroups,
#endif
#ifdef __NR_capget
    __NR_capget,
#endif
#ifdef __NR_capset
    __NR_capset,
#endif
#ifdef __NR_uname
    __NR_uname,
#endif
#ifdef __NR_prctl
    __NR_prctl,
#endif
#ifdef __NR_rt_sigaction
    __NR_rt_sigaction,
#endif
#ifdef __NR_rt_sigprocmask
    __NR_rt_sigprocmask,
#endif
#ifdef __NR_openat
    __NR_openat,
#endif
#ifdef __NR_openat2
    __NR_openat2,
#endif
#ifdef __NR_newfstatat
    __NR_newfstatat,
#endif
#ifdef __NR_statx
    __NR_statx,
#endif
#ifdef __NR_faccessat
    __NR_faccessat,
#endif
#ifdef __NR_faccessat2
    __NR_faccessat2,
#endif
#ifdef __NR_readlinkat
    __NR_readlinkat,
#endif
#ifdef __NR_getcwd
    __NR_getcwd,
#endif
#ifdef __NR_execve
    __NR_execve,
#endif
#ifdef __NR_execveat
    __NR_execveat,
#endif
};

/* ------------------------------------------------------------------ */
/* Filter construction. Layout (all jumps forward, patched by label   */
/* at install time -- no hand-computed offsets):                      */
/*   arch gate -> KILL on mismatch                                    */
/*   uname sentinel:     nr==uname && a0==&g_uname_scratch -> ALLOW    */
/*   rt_sigaction spec:  nr==rt_sigaction && a0==SIGSYS -> TRAP,       */
/*                       .. && a0!=SIGSYS -> ALLOW                     */
/*   rt_sigprocmask:     a1==NULL || a1==&g_sigmask_scratch -> ALLOW,  */
/*                       other guest sets fall through to scan (TRAP)  */
/*   path sentinel:      nr in path set && a1==&g_path_scratch -> ALLOW */
/*   getcwd sentinel:    nr==getcwd && a0==&g_path_scratch -> ALLOW    */
/*   scan: each trapped nr -> TRAP, except clone3 -> ERRNO ENOSYS and  */
/*         seccomp -> ERRNO EINVAL                                    */
/*   ALLOW / TRAP / ERRNOs / KILL                                     */
/* Every block reloads nr first (arg loads clobber A) and failure     */
/* exits chain to the NEXT block, never straight to scan, until the   */
/* last sentinel.                                                     */
/* ------------------------------------------------------------------ */
enum ah2_bf_label {
    AH2_LAB_SCAN = 0,
    AH2_LAB_ALLOW,
    AH2_LAB_TRAP,
    AH2_LAB_E_ENOSYS,
    AH2_LAB_E_EINVAL,
    AH2_LAB_KILL,
    AH2_LAB_SA,
    AH2_LAB_PM,
    AH2_LAB_PM_SCRATCH,
    AH2_LAB_PATH,
    AH2_LAB_PATH_ARG,
    AH2_LAB_GETCWD,
    AH2_LAB_GETCWD_ARG,
    AH2_LAB_COUNT
};
struct ah2_bf_patch {
    size_t idx;
    int is_jf;
    int label;
};

static void ah2_bf_emit(struct sock_filter *f, size_t *i, unsigned short code,
                        unsigned char jt, unsigned char jf, unsigned int k) {
    f[*i] = (struct sock_filter){.code = code, .jt = jt, .jf = jf, .k = k};
    (*i)++;
}

static void ah2_bf_record(struct ah2_bf_patch *patches, size_t *npatch,
                          size_t cap, size_t idx, int is_jf, int label) {
    if (*npatch < cap) {
        patches[*npatch] =
            (struct ah2_bf_patch){.idx = idx, .is_jf = is_jf, .label = label};
    }
    (*npatch)++; /* count past cap too: resolve step rejects overflow */
}

static size_t ah2_bf_ld_abs(struct sock_filter *f, size_t *i,
                            uint32_t offset) {
    size_t at = *i;
    ah2_bf_emit(f, i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
                offset);
    return at;
}

static size_t ah2_bf_jeq(struct sock_filter *f, size_t *i, uint32_t k) {
    size_t at = *i;
    ah2_bf_emit(f, i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0, k);
    return at;
}

#define AH2_REC(patches, npatch, cap, idx, is_jf, label)                     \
    ah2_bf_record((patches), (npatch), (cap), (idx), (is_jf), (label))

static size_t ah2_build_filter(struct sock_filter *f, size_t cap) {
    const size_t n = sizeof(kAh2TrapNrs) / sizeof(kAh2TrapNrs[0]);
    /* Worst case: gate 3 + uname 5 + sigaction 5 + sigprocmask 10 +
     * path (1 + 2*7 nrs + 4 arg) + getcwd 6 + scan reload 1 + scan n +
     * terminals 5. Overestimating compiled-out blocks only affects
     * the cap check. */
    size_t need = n + 45;
    if (cap < need) {
        return 0;
    }
    struct ah2_bf_patch patches[256];
    size_t npatch = 0;
    const size_t pcap = sizeof(patches) / sizeof(patches[0]);
    size_t labels[AH2_LAB_COUNT];
    for (int i = 0; i < AH2_LAB_COUNT; i++) {
        labels[i] = (size_t)-1;
    }
    const uint32_t args_off = (uint32_t)offsetof(struct seccomp_data, args);
    const uintptr_t uname_scratch = (uintptr_t)(void *)&g_uname_scratch;
    const uintptr_t sigmask_scratch = (uintptr_t)(void *)&g_sigmask_scratch;
    const uintptr_t path_scratch = (uintptr_t)(void *)g_path_scratch;
    size_t i = 0;
    size_t at;

    /* arch gate */
    ah2_bf_ld_abs(f, &i, (uint32_t)offsetof(struct seccomp_data, arch));
    at = ah2_bf_jeq(f, &i, AUDIT_ARCH_AARCH64);
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_KILL);
    ah2_bf_ld_abs(f, &i, (uint32_t)offsetof(struct seccomp_data, nr));

#ifdef __NR_uname
    /* uname sentinel (A holds nr). Failures chain to the sigaction
     * block so it is never skipped. */
    at = ah2_bf_jeq(f, &i, (unsigned int)__NR_uname);
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_SA);
    ah2_bf_ld_abs(f, &i, args_off + 4); /* a0 hi */
    at = ah2_bf_jeq(f, &i, (uint32_t)(uname_scratch >> 32));
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_SA);
    ah2_bf_ld_abs(f, &i, args_off); /* a0 lo */
    at = ah2_bf_jeq(f, &i, (uint32_t)uname_scratch);
    AH2_REC(patches, &npatch, pcap, at, 0, AH2_LAB_ALLOW);
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_SA);
#endif

#ifdef __NR_rt_sigaction
    /* Only SIGSYS dispositions trap (sequester); everything else is
     * kernel ALLOWed. Reload nr first: A holds an arg word above.
     * Hi word nonzero -> ALLOW (kernel -EINVALs the signum itself). */
    labels[AH2_LAB_SA] = i;
    ah2_bf_ld_abs(f, &i, (uint32_t)offsetof(struct seccomp_data, nr));
    at = ah2_bf_jeq(f, &i, (unsigned int)__NR_rt_sigaction);
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_PM);
    ah2_bf_ld_abs(f, &i, args_off + 4);
    at = ah2_bf_jeq(f, &i, 0u);
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_ALLOW);
    ah2_bf_ld_abs(f, &i, args_off);
    at = ah2_bf_jeq(f, &i, (uint32_t)SIGSYS);
    AH2_REC(patches, &npatch, pcap, at, 0, AH2_LAB_TRAP);
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_ALLOW);
#else
    labels[AH2_LAB_SA] = i;
#endif

#ifdef __NR_rt_sigprocmask
    /* ALLOW arg1==NULL (guest query; the kernel mask can never hold
     * SIGSYS) and arg1==&g_sigmask_scratch (handler passthrough).
     * Any other guest set falls through path/getcwd checks (nr
     * mismatch) into scan, where rt_sigprocmask TRAPs. */
    labels[AH2_LAB_PM] = i;
    ah2_bf_ld_abs(f, &i, (uint32_t)offsetof(struct seccomp_data, nr));
    at = ah2_bf_jeq(f, &i, (unsigned int)__NR_rt_sigprocmask);
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_PATH);
    ah2_bf_ld_abs(f, &i, args_off + 8 + 4); /* a1 hi */
    at = ah2_bf_jeq(f, &i, 0u);
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_PM_SCRATCH);
    ah2_bf_ld_abs(f, &i, args_off + 8); /* a1 lo */
    at = ah2_bf_jeq(f, &i, 0u);
    AH2_REC(patches, &npatch, pcap, at, 0, AH2_LAB_ALLOW);
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_PM_SCRATCH);
    labels[AH2_LAB_PM_SCRATCH] = i;
    ah2_bf_ld_abs(f, &i, args_off + 8 + 4);
    at = ah2_bf_jeq(f, &i, (uint32_t)(sigmask_scratch >> 32));
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_PATH);
    ah2_bf_ld_abs(f, &i, args_off + 8);
    at = ah2_bf_jeq(f, &i, (uint32_t)sigmask_scratch);
    AH2_REC(patches, &npatch, pcap, at, 0, AH2_LAB_ALLOW);
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_PATH);
#else
    labels[AH2_LAB_PM] = i;
#endif

    /* Path sentinel: nr in the path set && a1 == &g_path_scratch.
     * Each nr check's true-exit jumps over the remaining checks to
     * AH2_LAB_PATH_ARG; false falls through to the next check, and
     * the last check jumps explicitly to the getcwd block (never a
     * bare fallthrough: when getcwd is compiled out the next insn
     * would be the arg check itself, which a crafted non-path nr
     * matching the scratch address could slip through). */
    labels[AH2_LAB_PATH] = i;
    ah2_bf_ld_abs(f, &i, (uint32_t)offsetof(struct seccomp_data, nr));
    {
        static const unsigned int kPathNrs[] = {
#ifdef __NR_openat
            __NR_openat,
#endif
#ifdef __NR_openat2
            __NR_openat2,
#endif
#ifdef __NR_newfstatat
            __NR_newfstatat,
#endif
#ifdef __NR_statx
            __NR_statx,
#endif
#ifdef __NR_faccessat
            __NR_faccessat,
#endif
#ifdef __NR_faccessat2
            __NR_faccessat2,
#endif
#ifdef __NR_readlinkat
            __NR_readlinkat,
#endif
        };
        size_t nk = sizeof(kPathNrs) / sizeof(kPathNrs[0]);
        for (size_t k = 0; k < nk; k++) {
            at = ah2_bf_jeq(f, &i, kPathNrs[k]);
            AH2_REC(patches, &npatch, pcap, at, 0, AH2_LAB_PATH_ARG);
            if (k + 1 == nk) {
                /* last check: explicit jump, no fallthrough (above) */
                AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_GETCWD);
            }
            /* jf = fallthrough: next nr check */
        }
    }

#ifdef __NR_getcwd
    /* getcwd sentinel: a0 == &g_path_scratch (same buffer reused). */
    labels[AH2_LAB_GETCWD] = i;
    ah2_bf_ld_abs(f, &i, (uint32_t)offsetof(struct seccomp_data, nr));
    at = ah2_bf_jeq(f, &i, (unsigned int)__NR_getcwd);
    AH2_REC(patches, &npatch, pcap, at, 0, AH2_LAB_GETCWD_ARG);
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_SCAN);
#else
    /* No getcwd block: AH2_LAB_GETCWD is aliased to AH2_LAB_SCAN at
     * the scan label below, so the last path check lands in scan. */
#endif

    labels[AH2_LAB_PATH_ARG] = i;
    ah2_bf_ld_abs(f, &i, args_off + 8 + 4); /* path a1 hi */
    at = ah2_bf_jeq(f, &i, (uint32_t)(path_scratch >> 32));
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_SCAN);
    ah2_bf_ld_abs(f, &i, args_off + 8); /* path a1 lo */
    at = ah2_bf_jeq(f, &i, (uint32_t)path_scratch);
    AH2_REC(patches, &npatch, pcap, at, 0, AH2_LAB_ALLOW);
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_SCAN);

#ifdef __NR_getcwd
    labels[AH2_LAB_GETCWD_ARG] = i;
    ah2_bf_ld_abs(f, &i, args_off + 4); /* getcwd a0 hi */
    at = ah2_bf_jeq(f, &i, (uint32_t)(path_scratch >> 32));
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_SCAN);
    ah2_bf_ld_abs(f, &i, args_off); /* getcwd a0 lo */
    at = ah2_bf_jeq(f, &i, (uint32_t)path_scratch);
    AH2_REC(patches, &npatch, pcap, at, 0, AH2_LAB_ALLOW);
    AH2_REC(patches, &npatch, pcap, at, 1, AH2_LAB_SCAN);
#else
    labels[AH2_LAB_GETCWD_ARG] = i;
#endif

    /* Scan. Reload nr: paths arriving from sentinel arg checks have
     * an arg word in A. clone3/seccomp keep filter-level errno
     * answers (identical to their handler cases). */
    labels[AH2_LAB_SCAN] = i;
#ifndef __NR_getcwd
    labels[AH2_LAB_GETCWD] = i;
#endif
    ah2_bf_ld_abs(f, &i, (uint32_t)offsetof(struct seccomp_data, nr));
    for (size_t k = 0; k < n; k++) {
        int lab = AH2_LAB_TRAP;
        switch (kAh2TrapNrs[k]) {
#ifdef __NR_clone3
            case __NR_clone3:
                lab = AH2_LAB_E_ENOSYS;
                break;
#endif
#ifdef __NR_seccomp
            case __NR_seccomp:
                lab = AH2_LAB_E_EINVAL;
                break;
#endif
            default:
                break;
        }
        at = ah2_bf_jeq(f, &i, kAh2TrapNrs[k]);
        AH2_REC(patches, &npatch, pcap, at, 0, lab);
    }
    labels[AH2_LAB_ALLOW] = i;
    ah2_bf_emit(f, &i, (unsigned short)(BPF_RET | BPF_K), 0, 0,
                SECCOMP_RET_ALLOW);
    labels[AH2_LAB_TRAP] = i;
    ah2_bf_emit(f, &i, (unsigned short)(BPF_RET | BPF_K), 0, 0,
                SECCOMP_RET_TRAP);
    labels[AH2_LAB_E_ENOSYS] = i;
    ah2_bf_emit(f, &i, (unsigned short)(BPF_RET | BPF_K), 0, 0,
                (unsigned int)(SECCOMP_RET_ERRNO |
                               (unsigned int)(ENOSYS & SECCOMP_RET_DATA)));
    labels[AH2_LAB_E_EINVAL] = i;
    ah2_bf_emit(f, &i, (unsigned short)(BPF_RET | BPF_K), 0, 0,
                (unsigned int)(SECCOMP_RET_ERRNO |
                               (unsigned int)(EINVAL & SECCOMP_RET_DATA)));
    labels[AH2_LAB_KILL] = i;
#ifdef SECCOMP_RET_KILL_PROCESS
    ah2_bf_emit(f, &i, (unsigned short)(BPF_RET | BPF_K), 0, 0,
                SECCOMP_RET_KILL_PROCESS);
#else
    ah2_bf_emit(f, &i, (unsigned short)(BPF_RET | BPF_K), 0, 0,
                SECCOMP_RET_KILL);
#endif

    /* Resolve patches; all jumps are forward and must fit in u8. */
    if (npatch > pcap) {
        return 0;
    }
    for (size_t p = 0; p < npatch; p++) {
        size_t target = labels[patches[p].label];
        if (target == (size_t)-1 || target <= patches[p].idx) {
            return 0;
        }
        long off = (long)target - (long)(patches[p].idx + 1);
        if (off < 0 || off > 255) {
            return 0;
        }
        if (patches[p].is_jf) {
            f[patches[p].idx].jf = (unsigned char)off;
        } else {
            f[patches[p].idx].jt = (unsigned char)off;
        }
    }
    return i;
}

#undef AH2_REC

/* ------------------------------------------------------------------ */
/* Install (normal context).                                          */
/* ------------------------------------------------------------------ */
int arch_handler_arm_altstack(void) {
    stack_t ss;
    ss.ss_sp = t_altstack;
    ss.ss_size = sizeof(t_altstack);
    ss.ss_flags = 0;
    return sigaltstack(&ss, NULL) == 0 ? 0 : -1;
}

void arch_handler_set_loader_text_range(const void *start, const void *end) {
    if (start && end && (uintptr_t)end > (uintptr_t)start) {
        g_loader_text_start = (uintptr_t)start;
        g_loader_text_end = (uintptr_t)end;
    }
}

int arch_handler_install_from_env(int log_fd, const char *host_root_prefix) {
    return arch_handler_install(log_fd, NULL, host_root_prefix);
}

int arch_handler_install(int log_fd, const int fake_ids[6],
                         const char *host_root_prefix) {
    if (g_installed) {
        return 0; /* idempotent: filters cannot be restacked/removed */
    }
    if (fake_ids) {
        for (int i = 0; i < 6; i++) {
            if (fake_ids[i] < 0) {
                return -1;
            }
        }
    }

    /* Log fd: explicit wins, else env parsed once here. */
    if (log_fd >= 0) {
        g_log_fd = log_fd;
    } else {
        g_log_fd = -1;
        const char *v = getenv("ARCHBOX_TRAP_LOG_FD");
        if (v && *v) {
            char *end = NULL;
            long nfd = strtol(v, &end, 10);
            if (end != v && *end == '\0' && nfd >= 0 && nfd <= 65535) {
                g_log_fd = (int)nfd;
            }
        }
    }

    /* Identity cache -> static buffer environ will point at. */
    if (fake_ids) {
        g_ruid = fake_ids[0]; g_euid = fake_ids[1]; g_suid = fake_ids[2];
        g_rgid = fake_ids[3]; g_egid = fake_ids[4]; g_sgid = fake_ids[5];
        ah2_sync_ids_env();
    } else {
        (void)arch_handler_reload_ids_from_env();
    }
    arch_handler_publish_ids_to_env();

    /* Host prefix for getcwd stripping: bounded copy, trailing
     * slashes trimmed (a lone "/" is kept and disables stripping). */
    g_host_prefix[0] = '\0';
    if (host_root_prefix && host_root_prefix[0] != '\0') {
        size_t len = 0;
        while (host_root_prefix[len] != '\0' &&
               len + 1 < sizeof(g_host_prefix)) {
            g_host_prefix[len] = host_root_prefix[len];
            len++;
        }
        g_host_prefix[len] = '\0';
        while (len > 1 && g_host_prefix[len - 1] == '/') {
            g_host_prefix[len - 1] = '\0';
            len--;
        }
    }

    /* Loader range from weak extern symbols, unless the setter
     * already provided one (runtime-known ranges win). */
    if (g_loader_text_start == 0) {
#if defined(__GNUC__) || defined(__clang__)
        uintptr_t s = (uintptr_t)(const void *)arch_loader_text_start;
        uintptr_t e = (uintptr_t)(const void *)arch_loader_text_end;
        if (s != 0 && e > s) {
            g_loader_text_start = s;
            g_loader_text_end = e;
        }
#endif
    }

    /* Altstack for this thread, then handler, THEN filter: if the
     * filter lands but sigaction failed we must never be left
     * trapping into the default SIGSYS action. SA_ONSTACK forces
     * execution on t_altstack; SA_NODEFER is deliberately absent
     * (kernel blocks SIGSYS while we run -- see mask save notes).
     * The empty sa_mask plus the guest-mask virtualisation above
     * guarantees other signals keep their guest dispositions. */
    if (arch_handler_arm_altstack() != 0) {
        return -1;
    }
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = ah2_sigsys_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_SIGINFO | SA_ONSTACK;
    if (sigaction(SIGSYS, &sa, NULL) != 0) {
        return -1;
    }

    static struct sock_filter filter[224];
    size_t len = ah2_build_filter(filter,
                                  sizeof(filter) / sizeof(filter[0]));
    if (len == 0) {
        return 1; /* filter would not build: handler stays, no trap */
    }
    struct sock_fprog prog;
    prog.len = (unsigned short)len;
    prog.filter = filter;

    /* Required for unprivileged seccomp; real call, pre-filter. */
    (void)prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);

    long rc = -1;
#ifdef SYS_seccomp
    rc = syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0u, &prog);
#endif
    if (rc != 0) {
        if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog) != 0) {
            if (g_log_fd >= 0) {
                static const char msg[] =
                    "archbox-h2: seccomp unavailable, continuing "
                    "without filter\n";
                ah2_write_all((int)g_log_fd, msg, sizeof(msg) - 1);
            }
            return 1; /* graceful no-op, as Tier-0 */
        }
    }

    g_installed = 1;
    return 0;
}

int arch_handler_is_installed(void) {
    return (int)g_installed;
}

#else /* !aarch64 linux: graceful no-op stubs (host builds) */

int arch_handler_arm_altstack(void) {
    return 1;
}

void arch_handler_set_loader_text_range(const void *start, const void *end) {
    (void)start;
    (void)end;
}

long arch_handler_default_answer(unsigned long nr) {
    (void)nr;
    return -ENOSYS;
}

int arch_handler_reload_ids_from_env(void) {
    return 0;
}

void arch_handler_publish_ids_to_env(void) {
}

int arch_handler_install_from_env(int log_fd, const char *host_root_prefix) {
    (void)log_fd;
    (void)host_root_prefix;
    return 1;
}

int arch_handler_install(int log_fd, const int fake_ids[6],
                         const char *host_root_prefix) {
    (void)log_fd;
    (void)fake_ids;
    (void)host_root_prefix;
    return 1;
}

int arch_handler_is_installed(void) {
    return 0;
}

#endif
