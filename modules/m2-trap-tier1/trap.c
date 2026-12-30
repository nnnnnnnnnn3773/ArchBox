#define _GNU_SOURCE 1

#include "trap.h"

#include <errno.h>
#include <stddef.h>
#include <string.h>
#include <unistd.h>

/* ------------------------------------------------------------------ */
/* Tier-1: arch_trap_standin_path() -- PURE string helper, defined    */
/* outside the aarch64 block so it links on every ABI.                */
/*                                                                    */
/* Tier-0 trap.c traps no path syscalls (open/openat/stat/access/     */
/* newfstatat are not in kTrapNrs) and performs no path translation,  */
/* so the /proc+/sys ENOENT/EACCES stand-in retry is implemented in   */
/* pathshim.c, which calls this helper with its ARCHBOX_ROOT. A       */
/* future handler-side retry would need those nrs added to the trap   */
/* set with pass-through sentinels plus the root cached at install    */
/* time (like g_log_fd); see trap_tier1.c patch-notes. This function  */
/* touches no globals and no libc beyond string compares/copies, so   */
/* it is safe to call from the handler if that ever happens.          */
/* ------------------------------------------------------------------ */
static int arch_path_is_or_under(const char *path, const char *prefix) {
    size_t plen = strlen(prefix);
    if (strncmp(path, prefix, plen) != 0) {
        return 0;
    }
    return path[plen] == '\0' || path[plen] == '/';
}

int arch_trap_standin_path(const char *archbox_root, const char *guest_path,
                           char *out, size_t out_cap) {
    static const char kMid[] = "/usr/lib/archbox-standin";
    if (!archbox_root || !guest_path || !out || out_cap == 0) {
        return -1;
    }
    if (archbox_root[0] == '\0' || guest_path[0] != '/') {
        return -1;
    }
    if (!arch_path_is_or_under(guest_path, "/proc") &&
        !arch_path_is_or_under(guest_path, "/sys")) {
        return -1;
    }
    size_t root_len = strlen(archbox_root);
    while (root_len > 1 && archbox_root[root_len - 1] == '/') {
        root_len--;
    }
    /* Root "/" contributes nothing: result is "/usr/lib/...". */
    size_t root_part =
        (root_len == 1 && archbox_root[0] == '/') ? 0 : root_len;
    size_t guest_len = strlen(guest_path);
    size_t need = root_part + (sizeof(kMid) - 1) + guest_len + 1;
    if (need < root_part + guest_len || need > out_cap) {
        return -1; /* too small (or size_t wrap paranoia) */
    }
    char *p = out;
    memcpy(p, archbox_root, root_part);
    p += root_part;
    memcpy(p, kMid, sizeof(kMid) - 1);
    p += sizeof(kMid) - 1;
    memcpy(p, guest_path, guest_len + 1); /* includes NUL */
    return 0;
}

#if defined(__aarch64__) && defined(__linux__)

/* Normal-context-only headers (getenv/setenv/strtol). NEVER used by the
 * signal handler path below; see trap.h / README.md "State across exec". */
#include <limits.h>
#include <stdlib.h>

#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <sys/prctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/ucontext.h>
#include <sys/utsname.h>

#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>

extern char **environ;

/* ------------------------------------------------------------------ */
/* prctl option numbers. Primary source is <sys/prctl.h> (which on     */
/* glibc/bionic mirrors <linux/prctl.h>); the literals below are the   */
/* upstream uapi values as fallbacks only. Verified against upstream   */
/* include/uapi/linux/prctl.h:                                         */
/*   PR_GET_DUMPABLE=3 PR_SET_DUMPABLE=4 PR_GET_KEEPCAPS=7             */
/*   PR_SET_KEEPCAPS=8 PR_GET_SECCOMP=21 PR_SET_SECCOMP=22             */
/*   PR_CAPBSET_READ=23 PR_CAPBSET_DROP=24 PR_GET_SECUREBITS=27        */
/*   PR_SET_SECUREBITS=28 PR_SET_NO_NEW_PRIVS=38                       */
/*   PR_GET_NO_NEW_PRIVS=39 PR_CAP_AMBIENT=47                          */
/* NOTE: the M1 brief listed PR_GET_SECCOMP=31 and PR_GET_SECUREBITS=  */
/* 48. Both are wrong upstream (31=PR_TASK_PERF_EVENTS_DISABLE, and    */
/* 48 is unused there); the header values above win.                   */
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
/* CAP_LAST_CAP in <linux/capability.h> (currently 40, CAP_CHECKPOINT_RESTORE). */
#define ARCH_CAP_LAST_CAP 40
/* _LINUX_CAPABILITY_VERSION_* from <linux/capability.h>. */
#ifndef _LINUX_CAPABILITY_VERSION_1
#define _LINUX_CAPABILITY_VERSION_1 0x19980330u
#endif
#ifndef _LINUX_CAPABILITY_VERSION_2
#define _LINUX_CAPABILITY_VERSION_2 0x20010522u
#endif
#ifndef _LINUX_CAPABILITY_VERSION_3
#define _LINUX_CAPABILITY_VERSION_3 0x20080522u
#endif
#ifndef SA_SIGINFO
#define ARCH_SA_SIGINFO 0x0004u /* generic-kernel SA_SIGINFO */
#else
#define ARCH_SA_SIGINFO SA_SIGINFO
#endif

static void arch_sigsys_handler(int sig, siginfo_t *info, void *context);

/* ------------------------------------------------------------------ */
/* Trapped set: skeleton list + Tier-0 additions. Numbers come from   */
/* __NR_* macros (asm-generic on aarch64, e.g. getuid=174, uname=160,  */
/* prctl=167, rt_sigprocmask=135); nothing is hard-coded, so a header  */
/* that lacks a macro simply leaves that nr untrapped (fail-open to   */
/* the real kernel) -- see README risks.                               */
/* ------------------------------------------------------------------ */
static const unsigned int kTrapNrs[] = {
    /* skeleton set */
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
    __NR_setns, /* NEW: -EPERM (no CLONE_NEWUSER / CAP_SYS_ADMIN games) */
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
    __NR_clone3, /* stays -ENOSYS: glibc/musl fall back to clone() */
#endif
#ifdef __NR_mknod
    __NR_mknod,
#endif
#ifdef __NR_mknodat
    __NR_mknodat,
#endif
    /* Tier-0 identity */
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
#ifdef __NR_setreuid
    __NR_setreuid,
#endif
#ifdef __NR_setresuid
    __NR_setresuid,
#endif
#ifdef __NR_setgid
    __NR_setgid,
#endif
#ifdef __NR_setregid
    __NR_setregid,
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
    /* Tier-0 capabilities / misc */
#ifdef __NR_capget
    __NR_capget,
#endif
#ifdef __NR_capset
    __NR_capset,
#endif
#ifdef __NR_uname
    __NR_uname, /* handler passes through to kernel, then patches */
#endif
#ifdef __NR_prctl
    __NR_prctl, /* subset only; default -EINVAL (see handle_prctl) */
#endif
#ifdef __NR_seccomp
    __NR_seccomp, /* -> -EINVAL: guests may not stack their own filter */
#endif
#ifdef __NR_chroot
    __NR_chroot, /* fake-root: no-op 0; else -EPERM */
#endif
    /* Tier-0 signal protection */
#ifdef __NR_rt_sigaction
    __NR_rt_sigaction, /* SIGSYS only (filter special-cases it) */
#endif
#ifdef __NR_rt_sigprocmask
    __NR_rt_sigprocmask, /* SIGSYS bit stripped, then pass-through */
#endif
};

/* ------------------------------------------------------------------ */
/* State. All handler-visible state lives here as plain ints / static */
/* buffers so the handler never allocates, never calls libc beyond    */
/* async-signal-safe helpers (memcpy/strlen/write, raw svc).          */
/* Threads share this one fake credential triple: kernel creds are    */
/* per-thread, ours are per-process (documented Tier-0 limitation).   */
/* Ids are assumed < 2^31; setters reject larger targets -EINVAL.     */
/* ------------------------------------------------------------------ */
static volatile sig_atomic_t g_ruid, g_euid, g_suid;
static volatile sig_atomic_t g_rgid, g_egid, g_sgid;
/* "ARCHBOX_IDS=r,e,s,rg,eg,sg" -- the buffer environ points at after
 * install (see arch_trap_publish_ids_to_env). Handler rewrites it in
 * place; it is never realloc'd, so the environ pointer stays valid. */
static char g_ids_env[96];
static volatile sig_atomic_t g_log_fd = -1;
static volatile sig_atomic_t g_installed = 0;
/* Per-thread re-entry guard for handler pass-through syscalls. The
 * primary pass-through mechanism is the filter sentinel (below); this
 * flag is the safety net: if a pass-through svc somehow re-traps (e.g.
 * the platform filter above ours traps uname), the nested handler
 * sees the flag and answers -ENOSYS instead of recursing forever.
 * __thread access from a signal handler on a thread that is already
 * running guest code (TLS initialised) is the documented assumption. */
static __thread int t_in_passthrough;
/* Pass-through scratch buffers. Their addresses are baked into the
 * seccomp filter at install time (sentinel ALLOW: uname with
 * arg0 == &g_uname_scratch, rt_sigprocmask with arg1 == &g_sigmask...).
 * g_uname_scratch is process-global: concurrent uname fills are
 * byte-identical for every caller, so the benign race cannot produce
 * a distinguishable wrong answer (formal data race, Tier-0 accepted). */
static struct utsname g_uname_scratch;
static uint64_t g_sigmask_scratch; /* kernel sigset: 64 signals = 8 bytes */

/* Kernel-ABI struct sigaction for aarch64 generic (asm-generic
 * KBUILD_SIGACTION: handler, flags, restorer, mask[1]). The guest
 * libc translates its struct sigaction to this before rt_sigaction,
 * which is the form the syscall layer (and therefore we) see. */
struct arch_kernel_sigaction {
    void (*handler)(int, siginfo_t *, void *);
    unsigned long flags;
    void (*restorer)(void);
    uint64_t mask;
};
/* Sequestered guest SIGSYS disposition (see handle_rt_sigaction). */
static struct arch_kernel_sigaction g_guest_sigsys_act;
static volatile sig_atomic_t g_guest_sigsys_act_valid = 0;

/* ------------------------------------------------------------------ */
/* Raw syscall (no libc wrapper): aarch64 svc #0, x8=nr, x0..x5=args. */
/* Used only from inside the handler for pass-through. The filter     */
/* sentinel ALLOWs exactly the (nr,arg) pairs this helper is called   */
/* with for uname / rt_sigprocmask; other trapped nrs re-trap and hit */
/* the t_in_passthrough guard, so do not widen its use casually.      */
/* ------------------------------------------------------------------ */
static long arch_raw_syscall6(long nr, long a0, long a1, long a2,
                              long a3, long a4, long a5) {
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

/* ------------------------------------------------------------------ */
/* Hand-rolled formatting (also used for the ARCHBOX_IDS= cache).     */
/* memcpy/strlen are POSIX async-signal-safe; no stdio, no malloc.    */
/* ------------------------------------------------------------------ */
static void buf_addn(char *buf, size_t *pos, size_t cap,
                     const char *s, size_t n) {
    if (*pos + n > cap) {
        return;
    }
    memcpy(buf + *pos, s, n);
    *pos += n;
}

static void buf_adds(char *buf, size_t *pos, size_t cap, const char *s) {
    buf_addn(buf, pos, cap, s, strlen(s));
}

static void buf_add_u64(char *buf, size_t *pos, size_t cap,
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
        buf_addn(buf, pos, cap, &tmp[t], 1);
    }
}

static void buf_add_i64(char *buf, size_t *pos, size_t cap, long long v) {
    if (v < 0) {
        buf_addn(buf, pos, cap, "-", 1);
        buf_add_u64(buf, pos, cap, (unsigned long long)(-(v + 1)) + 1u);
    } else {
        buf_add_u64(buf, pos, cap, (unsigned long long)v);
    }
}

static void buf_add_hex(char *buf, size_t *pos, size_t cap,
                        unsigned long long v) {
    static const char digits[] = "0123456789abcdef";
    char tmp[18];
    size_t t = 0;
    buf_adds(buf, pos, cap, "0x");
    if (v == 0) {
        tmp[t++] = '0';
    }
    while (v != 0) {
        tmp[t++] = digits[v & 0xfu];
        v >>= 4;
    }
    while (t > 0) {
        t--;
        buf_addn(buf, pos, cap, &tmp[t], 1);
    }
}

static void write_all(int fd, const char *buf, size_t len) {
    while (len > 0) {
        ssize_t w = write(fd, buf, len);
        if (w < 0) {
            if (errno == EINTR) {
                continue;
            }
            return;
        }
        buf += (size_t)w;
        len -= (size_t)w;
    }
}

/* Rewrite the cached "ARCHBOX_IDS=..." string from the cached ids.
 * Handler-safe: pure formatting into a static buffer. This buffer is
 * what environ points at after install, so execve(environ) carries
 * the new values with no setenv() anywhere near the handler. */
static void sync_ids_env_cache(void) {
    int v[6];
    v[0] = (int)g_ruid; v[1] = (int)g_euid; v[2] = (int)g_suid;
    v[3] = (int)g_rgid; v[4] = (int)g_egid; v[5] = (int)g_sgid;
    size_t pos = 0;
    size_t cap = sizeof(g_ids_env) - 1; /* reserve NUL */
    buf_adds(g_ids_env, &pos, cap, "ARCHBOX_IDS=");
    for (int i = 0; i < 6; i++) {
        if (i > 0) {
            buf_addn(g_ids_env, &pos, cap, ",", 1);
        }
        buf_add_u64(g_ids_env, &pos, cap,
                    (unsigned long long)(unsigned int)v[i]);
    }
    g_ids_env[pos] = '\0';
}

/* ------------------------------------------------------------------ */
/* NORMAL-CONTEXT parsing/publishing (install time, shim constructor). */
/* These use getenv/setenv/strtol and must never run in the handler.  */
/* ------------------------------------------------------------------ */
static int parse_uint_strict(const char *s, long *out) {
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

/* Parse "r,e,s,rg,eg,sg" (digits and commas only, no spaces). */
static int parse_ids_value(const char *s, int out[6]) {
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

int arch_trap_reload_ids_from_env(void) {
    int ids[6];
    const char *v = getenv("ARCHBOX_IDS");
    if (v && parse_ids_value(v, ids)) {
        g_ruid = ids[0]; g_euid = ids[1]; g_suid = ids[2];
        g_rgid = ids[3]; g_egid = ids[4]; g_sgid = ids[5];
        sync_ids_env_cache();
        return 1;
    }
    /* Defaults / explicit fake identity. ARCHBOX_FAKE_UID is the
     * documented knob; ARCHBOX_FAKE_GID is its gid twin. Unset or
     * malformed leaves the field at its current (initially 0) value,
     * i.e. the guest boots fake-root unless told otherwise. Values
     * are cached at install only: later guest setenv() has no effect
     * until someone deliberately calls this again. */
    long n;
    v = getenv("ARCHBOX_FAKE_UID");
    if (v && parse_uint_strict(v, &n)) {
        g_ruid = g_euid = g_suid = (int)n;
    }
    v = getenv("ARCHBOX_FAKE_GID");
    if (v && parse_uint_strict(v, &n)) {
        g_rgid = g_egid = g_sgid = (int)n;
    }
    sync_ids_env_cache();
    return 0;
}

void arch_trap_publish_ids_to_env(void) {
    sync_ids_env_cache();
    if (!environ) {
        return;
    }
    const size_t prefix_len = sizeof("ARCHBOX_IDS=") - 1; /* 12 */
    for (char **e = environ; *e; e++) {
        if (strncmp(*e, "ARCHBOX_IDS=", prefix_len) == 0) {
            *e = g_ids_env; /* point the slot at our stable buffer */
            return;
        }
    }
    /* Missing: setenv (normal context only) allocates the entry, then
     * we repoint it at the static buffer so handler mutations show. */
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
/* Identity helpers (handler-safe).                                   */
/* ------------------------------------------------------------------ */
static int id_privileged_uid(void) { return g_euid == 0; }
static int id_privileged_gid(void) { return g_egid == 0; }

/* Kernel-like rule from the brief: fake-root (CAP_SETUID/GID) may set
 * anything; anyone else may only move to a current real/eff/saved id. */
static int can_change_id(unsigned int target, int r, int e, int s,
                         int privileged) {
    if (privileged) {
        return 1;
    }
    return (int)target == r || (int)target == e || (int)target == s;
}

static void copy_kernel_sigaction(struct arch_kernel_sigaction *dst,
                                  const struct arch_kernel_sigaction *src) {
    dst->handler = src->handler;
    dst->flags = src->flags;
    dst->restorer = src->restorer;
    dst->mask = src->mask;
}

/* ------------------------------------------------------------------ */
/* Per-syscall handlers. Pure integer/pointer work on cached state;   */
/* the only dereferences are to guest pointers the kernel itself      */
/* would dereference (getresuid/group lists, prctl GET out-params,    */
/* uname/cap buffers, sigaction/sigset structs). A bogus guest        */
/* pointer therefore faults in the handler instead of returning       */
/* -EFAULT -- documented divergence; there is no portable way to      */
/* probe guest memory async-signal-safely.                           */
/* ------------------------------------------------------------------ */

static long handle_identity(unsigned long nr, unsigned long long a[6]) {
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
    case __NR_setuid: {
        uid_t u = (uid_t)a[0];
        if (u == (uid_t)-1 || u > (uid_t)INT_MAX) return -EINVAL;
        if (id_privileged_uid()) {
            g_ruid = g_euid = g_suid = (int)u;
        } else if (can_change_id(u, (int)g_ruid, (int)g_euid, (int)g_suid, 0)) {
            int old_r = (int)g_ruid;
            g_euid = (int)u;
            /* Kernel-ish: saved follows euid unless euid becomes ruid
             * (this is what lets a dropped setuid-root binary regain
             * privilege through the saved id). */
            if ((int)u != old_r) g_suid = (int)u;
        } else {
            return -EPERM;
        }
        sync_ids_env_cache();
        return 0;
    }
#endif
#ifdef __NR_setgid
    case __NR_setgid: {
        uid_t g = (uid_t)a[0];
        if (g == (uid_t)-1 || g > (uid_t)INT_MAX) return -EINVAL;
        if (id_privileged_gid()) {
            g_rgid = g_egid = g_sgid = (int)g;
        } else if (can_change_id(g, (int)g_rgid, (int)g_egid, (int)g_sgid, 0)) {
            int old_r = (int)g_rgid;
            g_egid = (int)g;
            if ((int)g != old_r) g_sgid = (int)g;
        } else {
            return -EPERM;
        }
        sync_ids_env_cache();
        return 0;
    }
#endif
#ifdef __NR_setreuid
    case __NR_setreuid: {
        uid_t want_r = (uid_t)a[0];
        uid_t want_e = (uid_t)a[1];
        int old_r = (int)g_ruid, old_e = (int)g_euid, old_s = (int)g_suid;
        int priv = id_privileged_uid();
        int new_r = old_r, new_e = old_e;
        if (want_r != (uid_t)-1) {
            if (want_r > (uid_t)INT_MAX ||
                !can_change_id(want_r, old_r, old_e, old_s, priv)) {
                return (want_r > (uid_t)INT_MAX) ? -EINVAL : -EPERM;
            }
            new_r = (int)want_r;
        }
        if (want_e != (uid_t)-1) {
            if (want_e > (uid_t)INT_MAX ||
                !can_change_id(want_e, old_r, old_e, old_s, priv)) {
                return (want_e > (uid_t)INT_MAX) ? -EINVAL : -EPERM;
            }
            new_e = (int)want_e;
        }
        g_ruid = new_r;
        g_euid = new_e;
        /* Man setreuid: saved = new euid when ruid was set, or when
         * euid was set to a value != the old ruid. */
        if (want_r != (uid_t)-1 || (want_e != (uid_t)-1 && new_e != old_r)) {
            g_suid = new_e;
        }
        sync_ids_env_cache();
        return 0;
    }
#endif
#ifdef __NR_setregid
    case __NR_setregid: {
        uid_t want_r = (uid_t)a[0];
        uid_t want_e = (uid_t)a[1];
        int old_r = (int)g_rgid, old_e = (int)g_egid, old_s = (int)g_sgid;
        int priv = id_privileged_gid();
        int new_r = old_r, new_e = old_e;
        if (want_r != (uid_t)-1) {
            if (want_r > (uid_t)INT_MAX ||
                !can_change_id(want_r, old_r, old_e, old_s, priv)) {
                return (want_r > (uid_t)INT_MAX) ? -EINVAL : -EPERM;
            }
            new_r = (int)want_r;
        }
        if (want_e != (uid_t)-1) {
            if (want_e > (uid_t)INT_MAX ||
                !can_change_id(want_e, old_r, old_e, old_s, priv)) {
                return (want_e > (uid_t)INT_MAX) ? -EINVAL : -EPERM;
            }
            new_e = (int)want_e;
        }
        g_rgid = new_r;
        g_egid = new_e;
        if (want_r != (uid_t)-1 || (want_e != (uid_t)-1 && new_e != old_r)) {
            g_sgid = new_e;
        }
        sync_ids_env_cache();
        return 0;
    }
#endif
#ifdef __NR_setresuid
    case __NR_setresuid: {
        uid_t want[3] = {(uid_t)a[0], (uid_t)a[1], (uid_t)a[2]};
        int oldv[3] = {(int)g_ruid, (int)g_euid, (int)g_suid};
        int priv = id_privileged_uid();
        int newv[3] = {oldv[0], oldv[1], oldv[2]};
        for (int i = 0; i < 3; i++) {
            if (want[i] == (uid_t)-1) continue; /* leave unchanged */
            if (want[i] > (uid_t)INT_MAX) return -EINVAL;
            if (!can_change_id(want[i], oldv[0], oldv[1], oldv[2], priv)) {
                return -EPERM;
            }
            newv[i] = (int)want[i];
        }
        g_ruid = newv[0]; g_euid = newv[1]; g_suid = newv[2];
        /* Documented simplification (mirrors the setreuid rule): an
         * explicit euid change without an explicit suid drags saved
         * along unless euid becomes the old ruid. */
        if (want[1] != (uid_t)-1 && want[2] == (uid_t)-1 &&
            newv[1] != oldv[0]) {
            g_suid = newv[1];
        }
        sync_ids_env_cache();
        return 0;
    }
#endif
#ifdef __NR_setresgid
    case __NR_setresgid: {
        uid_t want[3] = {(uid_t)a[0], (uid_t)a[1], (uid_t)a[2]};
        int oldv[3] = {(int)g_rgid, (int)g_egid, (int)g_sgid};
        int priv = id_privileged_gid();
        int newv[3] = {oldv[0], oldv[1], oldv[2]};
        for (int i = 0; i < 3; i++) {
            if (want[i] == (uid_t)-1) continue;
            if (want[i] > (uid_t)INT_MAX) return -EINVAL;
            if (!can_change_id(want[i], oldv[0], oldv[1], oldv[2], priv)) {
                return -EPERM;
            }
            newv[i] = (int)want[i];
        }
        g_rgid = newv[0]; g_egid = newv[1]; g_sgid = newv[2];
        if (want[1] != (uid_t)-1 && want[2] == (uid_t)-1 &&
            newv[1] != oldv[0]) {
            g_sgid = newv[1];
        }
        sync_ids_env_cache();
        return 0;
    }
#endif
#ifdef __NR_setfsuid
    case __NR_setfsuid:
        /* No-op by design: fsuid is not tracked separately (not in
         * ARCHBOX_IDS), so the invariant fsuid == euid is kept. The
         * kernel returns the *previous* fsuid; under that invariant
         * previous fsuid == (unchanged) euid, which is what we
         * return. Like the kernel, a disallowed change is silently
         * ignored rather than -EPERM. Access checks in the guest
         * will follow euid, not a diverged fsuid -- see README. */
        (void)a[0];
        return (long)g_euid;
#endif
#ifdef __NR_setfsgid
    case __NR_setfsgid:
        (void)a[0];
        return (long)g_egid;
#endif
    default:
        return -ENOSYS; /* unreachable: dispatcher checks membership */
    }
}

static int is_identity_nr(long nr) {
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

static long handle_getgroups(unsigned long long a[6]) {
    size_t size = (size_t)a[0];
    gid_t *list = (gid_t *)(uintptr_t)a[1];
    /* Exactly one supplementary group is modelled: 0 for fake-root
     * (egid==0), else the egid. Supplementary lists are not part of
     * ARCHBOX_IDS and do not survive exec as data (only egid does). */
    gid_t mine = (gid_t)g_egid;
    if (size == 0) {
        return 1; /* count query: kernel returns the count, writes nothing */
    }
    if (!list) {
        return -EFAULT;
    }
    list[0] = mine;
    return 1;
}

static long handle_setgroups(unsigned long long a[6]) {
    if (!id_privileged_gid()) {
        return -EPERM;
    }
    if ((size_t)a[0] > 0 && (uintptr_t)a[1] == 0) {
        return -EFAULT; /* root no-op still validates a non-empty list ptr */
    }
    return 0; /* root: success, list deliberately not read or stored */
}

struct arch_cap_header {
    uint32_t version;
    int32_t pid;
};
struct arch_cap_data {
    uint32_t effective;
    uint32_t permitted;
    uint32_t inheritable;
};

/* Returns data words for a version, or -1 if the version is unknown. */
static int cap_words_for_version(uint32_t version) {
    if (version == _LINUX_CAPABILITY_VERSION_3) return 2;
    if (version == _LINUX_CAPABILITY_VERSION_1 ||
        version == _LINUX_CAPABILITY_VERSION_2) {
        return 1; /* compat: single u32 word covers caps 0..31 */
    }
    return -1;
}

static long handle_capget(unsigned long long a[6]) {
    struct arch_cap_header *hdr = (struct arch_cap_header *)(uintptr_t)a[0];
    struct arch_cap_data *data = (struct arch_cap_data *)(uintptr_t)a[1];
    if (!hdr) {
        return -EFAULT;
    }
    int words = cap_words_for_version(hdr->version);
    if (words < 0) {
        return -EINVAL;
    }
    /* pid is ignored (we answer for "self"); a guest asking about
     * another pid gets our fabricated self answer -- documented. */
    if (data) {
        uint32_t v = id_privileged_uid() ? 0xFFFFFFFFu : 0u;
        for (int i = 0; i < words; i++) {
            data[i].effective = v;
            data[i].permitted = v;
            data[i].inheritable = v;
        }
    }
    return 0;
}

static long handle_capset(unsigned long long a[6]) {
    struct arch_cap_header *hdr = (struct arch_cap_header *)(uintptr_t)a[0];
    if (!hdr) {
        return -EFAULT;
    }
    if (cap_words_for_version(hdr->version) < 0) {
        return -EINVAL;
    }
    return 0; /* no-op: capabilities are fabricated, never real */
}

static void copy_uts_field(char *dst, size_t cap, const char *src) {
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

static long handle_uname(unsigned long long a[6]) {
#ifndef __NR_uname
    (void)a;
    return -ENOSYS;
#else
    struct utsname *guest = (struct utsname *)(uintptr_t)a[0];
    if (!guest) {
        return -EFAULT;
    }
    /* Pass through to the real kernel into scratch. The filter
     * sentinel ALLOWs (nr==uname && arg0==&g_uname_scratch), so this
     * svc does not re-trap under our filter; t_in_passthrough turns a
     * platform-filter re-trap into a clean -ENOSYS instead of a loop. */
    t_in_passthrough = 1;
    long raw = arch_raw_syscall6(__NR_uname,
                                 (long)(uintptr_t)&g_uname_scratch,
                                 0, 0, 0, 0, 0);
    t_in_passthrough = 0;
    if (raw < 0) {
        return raw; /* real kernel error (or -ENOSYS from the guard) */
    }
    /* Keep kernel sysname/machine; override the identity fields so
     * guest tools stop tripping over the Android kernel version. */
    copy_uts_field(guest->sysname, sizeof(guest->sysname),
                   g_uname_scratch.sysname);
    copy_uts_field(guest->nodename, sizeof(guest->nodename), "archbox");
    copy_uts_field(guest->release, sizeof(guest->release), "7.4.0-archbox");
    copy_uts_field(guest->version, sizeof(guest->version),
                   "#1 SMP PREEMPT_DYNAMIC archbox");
    copy_uts_field(guest->machine, sizeof(guest->machine),
                   g_uname_scratch.machine);
    copy_uts_field(guest->domainname, sizeof(guest->domainname), "(none)");
    return 0;
#endif
}

static long handle_prctl(unsigned long long a[6]) {
    unsigned long op = (unsigned long)a[0];
    unsigned long arg2 = (unsigned long)a[1];
    switch (op) {
    /* --- silent-success setters (no state is modelled) --- */
    case PR_SET_NO_NEW_PRIVS:
    case PR_SET_DUMPABLE:
    case PR_CAPBSET_DROP:
    case PR_SET_KEEPCAPS:
    case PR_SET_SECUREBITS:
    case PR_CAP_AMBIENT: /* any sub-operation (RAISE/LOWER/IS_SET/...) */
        return 0;
    /* --- getters whose kernel contract writes through arg2 (int*) --- */
    case PR_GET_DUMPABLE:
    case PR_GET_KEEPCAPS:
        if (arg2) {
            *(volatile int *)(uintptr_t)arg2 = 0;
        }
        return 0;
    /* --- getters whose kernel contract returns the value in the
     *     return register and never dereferences arg2. The brief
     *     lumped these under "write 0 to arg2"; doing so would crash
     *     canonical callers such as prctl(PR_GET_NO_NEW_PRIVS), which
     *     pass no pointer at all. Return 0 is the conforming answer
     *     for both, so we deliberately do NOT store here. --- */
    case PR_GET_NO_NEW_PRIVS:
    case PR_GET_SECUREBITS:
        return 0;
    case PR_GET_SECCOMP:
        return 0; /* brief: plain 0 (kernel would say 2=filter mode) */
    case PR_CAPBSET_READ:
        return (arg2 <= (unsigned long)ARCH_CAP_LAST_CAP) ? 1 : -EINVAL;
    default:
        /* Everything else -- including PR_SET_SECCOMP and
         * PR_SET_DUMPABLE-adjacent options outside the subset -- is
         * refused loudly rather than faked. Note the real
         * PR_SET_NO_NEW_PRIVS=1 done by arch_trap_install() before
         * the filter landed is unaffected by this fake 0. */
        return -EINVAL;
    }
}

static long handle_rt_sigaction(unsigned long long a[6]) {
#ifndef __NR_rt_sigaction
    (void)a;
    return -ENOSYS;
#else
    long signum = (long)a[0];
    struct arch_kernel_sigaction *act =
        (struct arch_kernel_sigaction *)(uintptr_t)a[1];
    struct arch_kernel_sigaction *oldact =
        (struct arch_kernel_sigaction *)(uintptr_t)a[2];
    if ((long)a[3] != 8) {
        return -EINVAL; /* kernel sigsetsize for rt_sigaction is 8 */
    }
    if (signum < 1 || signum > 64) {
        return -EINVAL;
    }
    if (signum != SIGSYS) {
        /* Unreachable under our filter (non-SIGSYS rt_sigaction is
         * ALLOWed straight to the kernel -- see build_filter). Only
         * reachable if a platform filter above ours trapped it;
         * then attempt a raw pass-through with the guest pointers.
         * A platform re-trap lands in the guard and yields -ENOSYS,
         * which is the honest degradation in that environment. */
        t_in_passthrough = 1;
        long raw = arch_raw_syscall6(__NR_rt_sigaction, a[0], a[1], a[2],
                                     a[3], 0, 0);
        t_in_passthrough = 0;
        return raw;
    }
    /* SIGSYS sequester: remember the guest's disposition separately,
     * never install it (the real kernel disposition stays ours, so
     * SECCOMP_RET_TRAP keeps reaching arch_sigsys_handler). The filter
     * traps every SIGSYS rt_sigaction (installs and queries alike --
     * it special-cases on signum only), so both paths land here: an
     * install stores the new action, and any oldact (from an install
     * or a pure query) is filled with the *previous* sequestered
     * disposition, or ours if none was stored yet.
     * Consequence: a guest SIGSYS handler is never actually invoked
     * for trap-generated SIGSYS; it only sees the state it set. */
    struct arch_kernel_sigaction prev;
    int prev_valid = (int)g_guest_sigsys_act_valid;
    if (prev_valid) {
        copy_kernel_sigaction(&prev, &g_guest_sigsys_act);
    }
    if (act) {
        copy_kernel_sigaction(&g_guest_sigsys_act, act);
        g_guest_sigsys_act_valid = 1;
    }
    if (oldact) {
        if (prev_valid) {
            copy_kernel_sigaction(oldact, &prev);
        } else {
            oldact->handler = arch_sigsys_handler;
            oldact->flags = (unsigned long)ARCH_SA_SIGINFO;
            oldact->restorer = NULL;
            oldact->mask = 0;
        }
    }
    return 0;
#endif
}

static long handle_rt_sigprocmask(unsigned long long a[6]) {
#ifndef __NR_rt_sigprocmask
    (void)a;
    return -ENOSYS;
#else
    if ((long)a[3] != 8) {
        return -EINVAL; /* kernel sigsetsize for rt_sigprocmask is 8 */
    }
    uint64_t cleaned = 0;
    uint64_t *setp = (uint64_t *)(uintptr_t)a[1];
    if (setp) {
        cleaned = *setp;
    }
    /* Strip SIGSYS (signal 31 => bit 30 of the first u64) so the guest
     * can never block the trap signal in its real kernel mask. With
     * set==NULL (query) this passes an all-zero set: BLOCK/UNBLOCK of
     * nothing changes no mask bits, and oldset still comes back real.
     * (Under our filter set==NULL never reaches here; it is ALLOWed.
     * This branch serves the platform-traps-above-us case.) */
    cleaned &= ~(1ULL << (SIGSYS - 1));
    g_sigmask_scratch = cleaned;
    /* Pass-through with the cleaned set in scratch; the filter
     * sentinel ALLOWs (nr==rt_sigprocmask && arg1==&g_sigmask_scratch),
     * oldset (arg2) goes to the guest pointer untouched. */
    t_in_passthrough = 1;
    long raw = arch_raw_syscall6(__NR_rt_sigprocmask, a[0],
                                 (long)(uintptr_t)&g_sigmask_scratch,
                                 a[2], a[3], 0, 0);
    t_in_passthrough = 0;
    return raw;
#endif
}

/* ------------------------------------------------------------------ */
/* mknod/mknodat (Tier-1). Char/block devices can never be created by */
/* an untrusted_app (no CAP_MKNOD, SELinux denies it, and a real      */
/* device node in the rootfs would be a host escape hatch), so:       */
/*   - S_IFCHR/S_IFBLK, fake-root (cached euid==0): create a REGULAR  */
/*     EMPTY FILE at the path and return 0 -- guest build systems     */
/*     probing /dev/null-style nodes under the rootfs then proceed    */
/*     instead of dying on -ENOSYS/-EPERM. The file is not a device:  */
/*     reads see EOF, not the device semantics (documented fake).     */
/*   - S_IFCHR/S_IFBLK, non-root guest: -EPERM (kernel-like).         */
/*   - S_IFREG / no type bits: create the regular empty file for any  */
/*     guest (the real kernel allows regular mknod to anyone with     */
/*     write permission on the directory).                            */
/*   - S_IFIFO: -ENOSYS as in Tier-0. A faithful FIFO needs a raw     */
/*     mknodat pass-through with a filter sentinel (the nr is         */
/*     trapped), which is out of Tier-1 scope -- see trap_tier1.c.    */
/*   - S_IFSOCK / anything else: -EINVAL (kernel mknod rejects).      */
/* Creation uses a raw openat(O_CREAT|O_EXCL|O_WRONLY) svc: openat   */
/* is NOT in kTrapNrs, so it cannot re-trap under our filter and     */
/* needs no sentinel; t_in_passthrough only guards the case where a  */
/* platform filter above ours traps openat into this handler. The    */
/* guest path pointer is passed straight to the kernel (it copies    */
/* and validates it, -EFAULT included); `dev` (a[3]) is meaningless   */
/* for a regular file and is ignored. O_EXCL gives the same EEXIST   */
/* answer the real mknod would. Mode perm bits (incl. setid/sticky)  */
/* are passed to openat; the kernel applies umask exactly as it      */
/* would for mknod.                                                   */
/* ------------------------------------------------------------------ */
#ifndef S_IFMT
#define S_IFMT 0170000
#endif
#ifndef S_IFSOCK
#define S_IFSOCK 0140000
#endif
#ifndef S_IFLNK
#define S_IFLNK 0120000
#endif
#ifndef S_IFREG
#define S_IFREG 0100000
#endif
#ifndef S_IFBLK
#define S_IFBLK 0060000
#endif
#ifndef S_IFDIR
#define S_IFDIR 0040000
#endif
#ifndef S_IFCHR
#define S_IFCHR 0020000
#endif
#ifndef S_IFIFO
#define S_IFIFO 0010000
#endif

static long create_regular_empty(int dirfd, const char *path,
                                 unsigned long mode) {
#ifndef __NR_openat
    (void)dirfd;
    (void)path;
    (void)mode;
    return -ENOSYS;
#else
    long perm = (long)(mode & 07777ul);
    t_in_passthrough = 1;
    long raw = arch_raw_syscall6(__NR_openat, (long)dirfd,
                                 (long)(uintptr_t)path,
                                 (long)(O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC),
                                 perm, 0, 0);
    t_in_passthrough = 0;
    if (raw < 0) {
        return raw; /* raw kernel -errno convention */
    }
#ifdef __NR_close
    (void)arch_raw_syscall6(__NR_close, raw, 0, 0, 0, 0, 0);
#else
    close((int)raw);
#endif
    return 0;
#endif
}

/* mknodat(dirfd, path, mode, dev) */
static long handle_mknodat(unsigned long long a[6]) {
    const char *path = (const char *)(uintptr_t)a[1];
    unsigned long mode = (unsigned long)a[2];
    unsigned long type = mode & (unsigned long)S_IFMT;
    switch (type) {
    case 0:
    case S_IFREG:
        return create_regular_empty((int)a[0], path, mode);
    case S_IFCHR:
    case S_IFBLK:
        if (!id_privileged_uid()) {
            return -EPERM;
        }
        return create_regular_empty((int)a[0], path, mode);
    case S_IFIFO:
        return -ENOSYS; /* Tier-1 scope; needs sentinel pass-through */
    default: /* S_IFSOCK, S_IFDIR, unknown types */
        return -EINVAL;
    }
}

#if defined(__NR_mknod) && (!defined(__NR_mknodat) || __NR_mknod != __NR_mknodat)
/* mknod(path, mode, dev): same shape with an implicit AT_FDCWD. */
static long handle_mknod(unsigned long long a[6]) {
    unsigned long long b[6] = {(unsigned long long)(long)AT_FDCWD, a[0],
                               a[1], a[2], 0, 0};
    return handle_mknodat(b);
}
#endif

/* ------------------------------------------------------------------ */
/* Legacy nr-only answer table (see trap.h). The handler dispatches   */
/* arg/state-dependent syscalls first; this covers the rest.          */
/* ------------------------------------------------------------------ */
long arch_trap_default_answer(unsigned long nr) {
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
        return -EPERM; /* never a real mount; fake-success TODO, README */
#endif
#ifdef __NR_umount2
    case __NR_umount2:
        return -EPERM;
#endif
#ifdef __NR_unshare
    case __NR_unshare:
        return -EPERM; /* no fake namespace success (no NEWUSER either) */
#endif
#ifdef __NR_setns
    case __NR_setns:
        return -EPERM;
#endif
#ifdef __NR_pivot_root
    case __NR_pivot_root:
        return -EPERM;
#endif
#ifdef __NR_delete_module
    case __NR_delete_module:
        return -EPERM;
#endif
#ifdef __NR_init_module
    case __NR_init_module:
        return -EPERM;
#endif
#ifdef __NR_finit_module
    case __NR_finit_module:
        return -EPERM;
#endif
#ifdef __NR_kexec_load
    case __NR_kexec_load:
        return -EPERM;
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
        return id_privileged_uid() ? 0 : -EPERM; /* fake-root no-op */
#endif
#if defined(__NR_mknod) && (!defined(__NR_mknodat) || __NR_mknod != __NR_mknodat)
    case __NR_mknod: /* skipped where mknod aliases mknodat */
        /* Legacy nr-only answer kept for API compat: the real handler
         * intercepts mknod/mknodat via handle_mknod/handle_mknodat
         * before ever reaching this table (see above). */
        return -ENOSYS;
#endif
#ifdef __NR_mknodat
    case __NR_mknodat:
        return -ENOSYS; /* legacy table only; handler intercepts first */
#endif
    default:
        /* Arg/state-dependent nrs (setters, getres*, groups, caps,
         * uname, prctl, rt_sig*) land here only if called through
         * this legacy table; the real handler never sends them here. */
        return -ENOSYS;
    }
}

/* ------------------------------------------------------------------ */
/* SIGSYS handler. Async-signal-safe: no malloc, no stdio, no         */
/* setenv/getenv, no locks. Only write() to the cached log fd.        */
/* ------------------------------------------------------------------ */
static void arch_sigsys_handler(int sig, siginfo_t *info, void *context) {
    (void)sig;
    (void)info;
    ucontext_t *uc = (ucontext_t *)context;

    /* aarch64 syscall convention: x8 = nr, x0..x5 = args, x0 = result. */
    long nr = -1;
    unsigned long long a[6] = {0, 0, 0, 0, 0, 0};
    if (uc) {
        nr = (long)uc->uc_mcontext.regs[8];
        for (int i = 0; i < 6; i++) {
            a[i] = (unsigned long long)uc->uc_mcontext.regs[i];
        }
    }

    long ret;
    if (t_in_passthrough) {
        /* Nested trap from a handler pass-through svc (filter sentinel
         * or platform policy did not ALLOW it). Answer -ENOSYS and
         * skip the svc in the nested frame; the outer handler code
         * sees that as the raw syscall result. Never recurse. */
        ret = -ENOSYS;
    } else if (nr >= 0 && is_identity_nr(nr)) {
        ret = handle_identity((unsigned long)nr, a);
#ifdef __NR_uname
    } else if (nr == __NR_uname) {
        ret = handle_uname(a);
#endif
#ifdef __NR_prctl
    } else if (nr == __NR_prctl) {
        ret = handle_prctl(a);
#endif
#ifdef __NR_capget
    } else if (nr == __NR_capget) {
        ret = handle_capget(a);
#endif
#ifdef __NR_capset
    } else if (nr == __NR_capset) {
        ret = handle_capset(a);
#endif
#ifdef __NR_getgroups
    } else if (nr == __NR_getgroups) {
        ret = handle_getgroups(a);
#endif
#ifdef __NR_setgroups
    } else if (nr == __NR_setgroups) {
        ret = handle_setgroups(a);
#endif
#ifdef __NR_rt_sigaction
    } else if (nr == __NR_rt_sigaction) {
        ret = handle_rt_sigaction(a);
#endif
#ifdef __NR_rt_sigprocmask
    } else if (nr == __NR_rt_sigprocmask) {
        ret = handle_rt_sigprocmask(a);
#endif
#ifdef __NR_mknodat
    } else if (nr == __NR_mknodat) {
        ret = handle_mknodat(a);
#endif
#if defined(__NR_mknod) && (!defined(__NR_mknodat) || __NR_mknod != __NR_mknodat)
    } else if (nr == __NR_mknod) {
        ret = handle_mknod(a);
#endif
    } else {
        ret = arch_trap_default_answer(nr < 0 ? (unsigned long)-1
                                              : (unsigned long)nr);
    }

    int fd = (int)g_log_fd;
    if (fd >= 0) {
        char buf[256];
        size_t pos = 0;
        buf_adds(buf, &pos, sizeof(buf), "archbox-trap nr=");
        buf_add_i64(buf, &pos, sizeof(buf), (long long)nr);
        for (int i = 0; i < 6; i++) {
            char tag[4];
            tag[0] = ' ';
            tag[1] = 'a';
            tag[2] = (char)('0' + i);
            tag[3] = '=';
            buf_addn(buf, &pos, sizeof(buf), tag, sizeof(tag));
            buf_add_hex(buf, &pos, sizeof(buf), a[i]);
        }
        buf_adds(buf, &pos, sizeof(buf), " ret=");
        buf_add_i64(buf, &pos, sizeof(buf), (long long)ret);
        buf_addn(buf, &pos, sizeof(buf), "\n", 1);
        write_all(fd, buf, pos);
    }

    /* Skip the trapped svc and plant the fake return value. Without
     * the pc += 4 the kernel re-executes the syscall and traps forever.
     * TODO(device): verify pc-relative skipping against the Android
     * kernel + guest glibc build on a real device (bionic/glibc
     * mcontext layout here is regs[31], sp, pc, pstate on aarch64). */
    if (uc) {
        uc->uc_mcontext.regs[0] = (unsigned long long)(long long)ret;
        uc->uc_mcontext.pc += 4;
    }
}

/* ------------------------------------------------------------------ */
/* Filter construction + install.                                     */
/*                                                                    */
/* Layout (BPF jump offsets are relative to the next instruction):    */
/*   LD arch; JEQ AARCH64 -> fallthrough, wrong arch -> KILL          */
/*   LD nr                                                              */
/*   [uname sentinel]        nr==uname && a0==&g_uname_scratch -> ALLOW */
/*   [rt_sigaction special]  nr==rt_sigaction: a0==SIGSYS -> TRAP,     */
/*                           else -> ALLOW (kernel handles it)         */
/*   [rt_sigprocmask sent.]  nr==rt_sigprocmask && (a1==NULL ||        */
/*                           a1==&g_sigmask_scratch) -> ALLOW,         */
/*                           else fall through to the nr scan          */
/*   scan: LD nr; JEQ nr_i -> TRAP for every trapped nr                */
/* Every special block reloads nr before its nr compare and chains    */
/* its failure exits to the NEXT block (never straight to scan, or    */
/* later blocks would be skipped); the arg loads clobber A, so scan   */
/* reloads nr too. (This chaining was checked with a host BPF model  */
/*  simulation of the emitted sequence; still needs on-device proof.) */
/*   then: ALLOW, TRAP, KILL_PROCESS                                    */
/* Jumps are emitted as placeholders and patched after all sections   */
/* are emitted (install-time, mutable array), so each special block   */
/* only has to name its target label -- no hand-computed offsets.     */
/* ------------------------------------------------------------------ */
enum bf_label { LAB_SCAN = 0, LAB_ALLOW, LAB_TRAP, LAB_KILL, LAB_PM_SCRATCH, LAB_SA_NR, LAB_PM_NR, LAB_COUNT };
struct bf_patch {
    size_t idx;
    int is_jf; /* 0 = jt field, 1 = jf field */
    int label;
};

static void bf_emit(struct sock_filter *f, size_t *i, unsigned short code,
                    unsigned char jt, unsigned char jf, unsigned int k) {
    f[*i] = (struct sock_filter){.code = code, .jt = jt, .jf = jf, .k = k};
    (*i)++;
}

static void bf_record(struct bf_patch *patches, size_t *npatch, size_t cap,
                      size_t idx, int is_jf, int label) {
    if (*npatch < cap) {
        patches[*npatch] = (struct bf_patch){.idx = idx, .is_jf = is_jf, .label = label};
    }
    (*npatch)++; /* count past cap too: resolve step rejects overflow */
}

static size_t build_filter(struct sock_filter *f, size_t cap,
                           uintptr_t uname_scratch,
                           uintptr_t sigmask_scratch) {
    const size_t n = sizeof(kTrapNrs) / sizeof(kTrapNrs[0]);
    /* Worst case: header(3: LD arch, JEQ arch, LD nr) + uname(5) +
     * sigaction special(6: LD nr + JEQ + 2x(LD+JEQ)) + sigprocmask
     * special(10: LD nr + JEQ + 2x(LD+JEQ) + 2x(LD+JEQ)) + scan
     * reload LD nr(1) + scan n + ALLOW/TRAP/KILL(3). Overestimating
     * when a block is compiled out is fine (cap check only). */
    size_t need = n + 3 + 3 + 1;
#ifdef __NR_uname
    need += 5;
#endif
#ifdef __NR_rt_sigaction
    need += 6;
#endif
#ifdef __NR_rt_sigprocmask
    need += 10;
#endif
    if (cap < need) {
        return 0;
    }
    struct bf_patch patches[128];
    size_t npatch = 0;
    size_t labels[LAB_COUNT];
    for (int i = 0; i < LAB_COUNT; i++) {
        labels[i] = (size_t)-1;
    }
    const uint32_t args_off = (uint32_t)offsetof(struct seccomp_data, args);
    size_t i = 0;
    size_t at;

    /* arch gate */
    bf_emit(f, &i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
            (uint32_t)offsetof(struct seccomp_data, arch));
    at = i;
    bf_emit(f, &i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0,
            AUDIT_ARCH_AARCH64);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 1, LAB_KILL);

    /* nr */
    bf_emit(f, &i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
            (uint32_t)offsetof(struct seccomp_data, nr));

#ifdef __NR_uname
    /* uname pass-through sentinel: arg0 is our scratch buffer.
     * A is nr here (just loaded). Every failure exit chains to the
     * sigaction block, NOT to scan -- otherwise that block (and the
     * sigprocmask block after it) would never be evaluated. */
    at = i;
    bf_emit(f, &i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0,
            (unsigned int)__NR_uname);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 1, LAB_SA_NR);
    bf_emit(f, &i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
            args_off + 4); /* args[0] hi */
    at = i;
    bf_emit(f, &i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0,
            (uint32_t)(uname_scratch >> 32));
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 1, LAB_SA_NR);
    bf_emit(f, &i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
            args_off); /* args[0] lo */
    at = i;
    bf_emit(f, &i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0,
            (uint32_t)uname_scratch);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 0, LAB_ALLOW);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 1, LAB_SA_NR);
#endif
#ifndef __NR_rt_sigaction
    labels[LAB_SA_NR] = i; /* absent block: chain on to the next stage */
#endif

#ifdef __NR_rt_sigaction
    /* Only SIGSYS dispositions are sequestered; everything else goes
     * straight to the kernel (installs and queries alike). A holds
     * an arg word from the uname block here, so reload nr first. */
    labels[LAB_SA_NR] = i;
    bf_emit(f, &i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
            (uint32_t)offsetof(struct seccomp_data, nr));
    at = i;
    bf_emit(f, &i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0,
            (unsigned int)__NR_rt_sigaction);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 1, LAB_PM_NR);
    bf_emit(f, &i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
            args_off + 4); /* signum hi: nonzero -> ALLOW (kernel -EINVALs) */
    at = i;
    bf_emit(f, &i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0, 0u);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 1, LAB_ALLOW);
    bf_emit(f, &i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
            args_off); /* signum lo */
    at = i;
    bf_emit(f, &i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0,
            (uint32_t)SIGSYS);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 0, LAB_TRAP);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 1, LAB_ALLOW);
#endif
#ifndef __NR_rt_sigprocmask
    labels[LAB_PM_NR] = i; /* absent block: chain on to scan */
#endif

#ifdef __NR_rt_sigprocmask
    /* ALLOW when the guest is only querying (set==NULL; kernel answer
     * is authoritative and its mask can never contain SIGSYS because
     * every set we pass through is stripped) or when the handler is
     * passing its cleaned set through (arg1==&g_sigmask_scratch).
     * Reload nr first: A holds a signum word from the block above. */
    labels[LAB_PM_NR] = i;
    bf_emit(f, &i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
            (uint32_t)offsetof(struct seccomp_data, nr));
    at = i;
    bf_emit(f, &i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0,
            (unsigned int)__NR_rt_sigprocmask);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 1, LAB_SCAN);
    bf_emit(f, &i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
            args_off + 8 + 4); /* args[1] hi */
    at = i;
    bf_emit(f, &i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0, 0u);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 1, LAB_PM_SCRATCH);
    bf_emit(f, &i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
            args_off + 8); /* args[1] lo */
    at = i;
    bf_emit(f, &i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0, 0u);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 0, LAB_ALLOW);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 1, LAB_PM_SCRATCH);
    labels[LAB_PM_SCRATCH] = i;
    bf_emit(f, &i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
            args_off + 8 + 4); /* args[1] hi ?= scratch hi */
    at = i;
    bf_emit(f, &i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0,
            (uint32_t)(sigmask_scratch >> 32));
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 1, LAB_SCAN);
    bf_emit(f, &i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
            args_off + 8); /* args[1] lo */
    at = i;
    bf_emit(f, &i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0,
            (uint32_t)sigmask_scratch);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 0, LAB_ALLOW);
    bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
              at, 1, LAB_SCAN);
#endif

    labels[LAB_SCAN] = i;
    /* Reload nr: paths arriving from the sigprocmask scratch check
     * have an arg word in A, not the nr the scan compares against. */
    bf_emit(f, &i, (unsigned short)(BPF_LD | BPF_W | BPF_ABS), 0, 0,
            (uint32_t)offsetof(struct seccomp_data, nr));
    for (size_t k = 0; k < n; k++) {
        at = i;
        bf_emit(f, &i, (unsigned short)(BPF_JMP | BPF_JEQ | BPF_K), 0, 0,
                kTrapNrs[k]);
        bf_record(patches, &npatch, sizeof(patches) / sizeof(patches[0]),
                  at, 0, LAB_TRAP);
    }
    labels[LAB_ALLOW] = i;
    bf_emit(f, &i, (unsigned short)(BPF_RET | BPF_K), 0, 0,
            SECCOMP_RET_ALLOW);
    labels[LAB_TRAP] = i;
    bf_emit(f, &i, (unsigned short)(BPF_RET | BPF_K), 0, 0,
            SECCOMP_RET_TRAP);
    labels[LAB_KILL] = i;
#ifdef SECCOMP_RET_KILL_PROCESS
    bf_emit(f, &i, (unsigned short)(BPF_RET | BPF_K), 0, 0,
            SECCOMP_RET_KILL_PROCESS);
#else
    bf_emit(f, &i, (unsigned short)(BPF_RET | BPF_K), 0, 0,
            SECCOMP_RET_KILL);
#endif

    /* Resolve patches; all jumps are forward and must fit in u8. */
    if (npatch > sizeof(patches) / sizeof(patches[0])) {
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

int arch_trap_install(int log_fd) {
    if (g_installed) {
        return 0; /* idempotent: do not re-read env over live mutations */
    }

    /* Log fd (normal context): explicit arg wins, else the env value,
     * cached into g_log_fd for the handler. Never re-read in-handler. */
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

    /* Identity cache: read env once, then point environ at the static
     * buffer so handler mutations ride along on the next execve. */
    (void)arch_trap_reload_ids_from_env();
    arch_trap_publish_ids_to_env();

    /* Handler first: if the filter lands but sigaction somehow fails we
     * must not be left trapping into the default SIGSYS action. */
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = arch_sigsys_handler;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = SA_SIGINFO;
    if (sigaction(SIGSYS, &sa, NULL) != 0) {
        return -1;
    }

    /* Static buffer: no allocation, safe to call right after fork().
     * Worst-case filter length is need-computed in build_filter(); 96
     * slots cover the current trapped set with headroom. */
    static struct sock_filter filter[96];
    size_t len = build_filter(filter, sizeof(filter) / sizeof(filter[0]),
                              (uintptr_t)(void *)&g_uname_scratch,
                              (uintptr_t)(void *)&g_sigmask_scratch);
    if (len == 0) {
        return 1;
    }
    struct sock_fprog prog;
    prog.len = (unsigned short)len;
    prog.filter = filter;

    /* Requiring no_new_privs is what lets an unprivileged app install a
     * filter; it also matches Android's own app policy. This real call
     * happens before the filter exists, so it is never trapped. */
    (void)prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0);

    long rc = -1;
#ifdef SYS_seccomp
    rc = syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, 0u, &prog);
#endif
    if (rc != 0) {
        /* Fallback for kernels/headers without SYS_seccomp. */
        if (prctl(PR_SET_SECCOMP, SECCOMP_MODE_FILTER, &prog) != 0) {
            if (g_log_fd >= 0) {
                static const char msg[] =
                    "archbox-trap: seccomp unavailable, continuing without filter\n";
                write_all((int)g_log_fd, msg, sizeof(msg) - 1);
            }
            return 1; /* graceful no-op: handler stays, nothing traps ours */
        }
    }

    g_installed = 1;
    return 0;
}

int arch_trap_is_installed(void) {
    return (int)g_installed;
}

#else /* !aarch64 linux: graceful no-op stubs (host builds, other ABIs) */

long arch_trap_default_answer(unsigned long nr) {
    (void)nr;
    return -ENOSYS;
}

int arch_trap_reload_ids_from_env(void) {
    return 0;
}

void arch_trap_publish_ids_to_env(void) {
}

int arch_trap_install(int log_fd) {
    (void)log_fd;
    return 1;
}

int arch_trap_is_installed(void) {
    return 0;
}

#endif
