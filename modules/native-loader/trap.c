#define _GNU_SOURCE 1

#include "trap.h"

#include <errno.h>
#include <stddef.h>
#include <string.h>
#include <unistd.h>

#if defined(__aarch64__) && defined(__linux__)

#include <signal.h>
#include <stdint.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/ucontext.h>

#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>

/* Fallbacks if the (NDK/glibc) headers already pull these in, they win. */
#ifndef AUDIT_ARCH_AARCH64
#define AUDIT_ARCH_AARCH64 0xC00000B7u
#endif
#ifndef PR_SET_NO_NEW_PRIVS
#define PR_SET_NO_NEW_PRIVS 38
#endif
#ifndef PR_SET_SECCOMP
#define PR_SET_SECCOMP 22
#endif
#ifndef SECCOMP_MODE_FILTER
#define SECCOMP_MODE_FILTER 2
#endif

/*
 * Starter trapped set. ("mouse" in the brief is read as mknod/mknodat --
 * device-node creation, same risk class as mount -- hence both are here.)
 */
static const unsigned int kTrapNrs[] = {
#ifdef __NR_mount
    __NR_mount, /* 40 on aarch64 */
#endif
#ifdef __NR_umount2
    __NR_umount2,
#endif
#ifdef __NR_unshare
    __NR_unshare,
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
    __NR_clone3, /* 435: glibc falls back to clone() on -ENOSYS */
#endif
#ifdef __NR_mknod
    __NR_mknod,
#endif
#ifdef __NR_mknodat
    __NR_mknodat,
#endif
};

static volatile sig_atomic_t g_log_fd = -1;
static volatile sig_atomic_t g_installed = 0;

/* ------------------------------------------------------------------ */
/* answer table: pure switch, safe in a signal handler                 */
/* ------------------------------------------------------------------ */

long arch_trap_default_answer(unsigned long nr) {
    switch (nr) {
#ifdef __NR_mount
    case __NR_mount:
        /* TODO(mount): intended NixBox-style answer: validate source/target
         * after pathshim rewriting; return 0 (fake success) for guest-local
         * tmpfs/procfs/sysfs/devpts/shmem mounts under $ARCHBOX_ROOT,
         * -EPERM for anything pointing at host paths. Never a real mount:
         * an Android app has no CAP_SYS_ADMIN and the platform seccomp
         * policy blocks it anyway. Skeleton: -ENOSYS for all. */
        return -ENOSYS;
#endif
#ifdef __NR_umount2
    case __NR_umount2:
        /* TODO(umount2): return 0 if the target was faked by the mount case
         * above, -EINVAL otherwise. Skeleton: -ENOSYS. */
        return -ENOSYS;
#endif
#ifdef __NR_unshare
    case __NR_unshare:
        /* TODO(unshare): intended: return 0 (fake success) when flags are a
         * subset of CLONE_NEWNS|CLONE_NEWUSER|CLONE_NEWPID... that guest
         * tools merely probe with, -EINVAL for unsupported flag bits.
         * Note returning 0 fakes namespace isolation we do not provide --
         * decide per caller, long-term a supervisor owns real namespaces.
         * Skeleton: -ENOSYS (tools that require unshare will fail loudly). */
        return -ENOSYS;
#endif
#ifdef __NR_pivot_root
    case __NR_pivot_root:
        /* TODO(pivot_root): intended -EINVAL/-EPERM so proot-style tools
         * fall back to plain path translation. A real pivot_root needs a
         * mount namespace we never get on Android. Skeleton: -ENOSYS. */
        return -ENOSYS;
#endif
#ifdef __NR_delete_module
    case __NR_delete_module:
        /* TODO(delete_module): intended -EPERM (module unloading is a host
         * kernel operation; probing guests should see a clean refusal). */
        return -ENOSYS;
#endif
#ifdef __NR_init_module
    case __NR_init_module:
        /* TODO(init_module): intended -EPERM, never load. Skeleton: -ENOSYS. */
        return -ENOSYS;
#endif
#ifdef __NR_finit_module
    case __NR_finit_module:
        /* TODO(finit_module): intended -EPERM, never load. Skeleton: -ENOSYS. */
        return -ENOSYS;
#endif
#ifdef __NR_kexec_load
    case __NR_kexec_load:
        /* TODO(kexec_load): intended -EPERM, never kexec. Skeleton: -ENOSYS. */
        return -ENOSYS;
#endif
#ifdef __NR_kexec_file_load
    case __NR_kexec_file_load:
        /* TODO(kexec_file_load): intended -EPERM, never kexec. Skeleton: -ENOSYS. */
        return -ENOSYS;
#endif
#ifdef __NR_clone3
    case __NR_clone3:
        /* Known-safe -ENOSYS: glibc (and musl) treat ENOSYS from clone3 as
         * "not available" and fall back to clone().
         * TODO(clone3): long-term emulate by translating struct clone_args
         * (flags/stack/exit_signal/tls) to a real clone() call; until then
         * -ENOSYS is the correct, complete answer. */
        return -ENOSYS;
#endif
#if defined(__NR_mknod) && (!defined(__NR_mknodat) || __NR_mknod != __NR_mknodat)
    case __NR_mknod: /* skipped where mknod aliases mknodat (duplicate label) */
        /* TODO(mknod): intended -EPERM for device nodes (the guest must
         * never create host device nodes), fake-create a placeholder file
         * for FIFO/regular nodes under $ARCHBOX_ROOT/tmp after rewriting.
         * Skeleton: -ENOSYS. */
        return -ENOSYS;
#endif
#ifdef __NR_mknodat
    case __NR_mknodat:
        /* TODO(mknodat): as mknod above, honouring dirfd relative to the
         * already-rewritten guest cwd. Skeleton: -ENOSYS. */
        return -ENOSYS;
#endif
    default:
        /* Any other trapped nr (e.g. caught by the platform policy):
         * -ENOSYS is the least surprising failure for probes. */
        return -ENOSYS;
    }
}

/* ------------------------------------------------------------------ */
/* async-signal-safe logging (write() + hand-rolled formatting only)   */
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

/* ------------------------------------------------------------------ */
/* SIGSYS handler                                                      */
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

    long ret = arch_trap_default_answer(nr < 0 ? (unsigned long)-1
                                                : (unsigned long)nr);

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

    /*
     * Skip the trapped svc and plant the fake return value. Without the
     * pc += 4 the kernel re-executes the syscall and traps forever.
     * TODO: verify pc-relative skipping against the Android kernel +
     * guest glibc build on a real device (bionic/glibc mcontext layout
     * here is regs[31], sp, pc, pstate on aarch64).
     */
    if (uc) {
        uc->uc_mcontext.regs[0] = (unsigned long long)(long long)ret;
        uc->uc_mcontext.pc += 4;
    }
}

/* ------------------------------------------------------------------ */
/* filter construction + install                                       */
/* ------------------------------------------------------------------ */

/*
 * Layout (BPF jump offsets are relative to the next instruction):
 *   0: LD arch
 *   1: JEQ AARCH64  -> 2 ; wrong arch -> KILL
 *   2: LD nr
 *   3..: JEQ nr_i   -> TRAP for each starter nr
 *   then: ALLOW, TRAP, KILL_PROCESS
 * Wrong-arch syscalls cannot be satisfied by the aarch64 handler, so the
 * standard practice is to kill the process (a 32-bit compat syscall here
 * means something is already deeply wrong).
 */
static size_t build_filter(struct sock_filter *f, size_t cap) {
    const size_t n = sizeof(kTrapNrs) / sizeof(kTrapNrs[0]);
    const size_t need = n + 6;
    if (cap < need) {
        return 0;
    }
    size_t i = 0;
    f[i++] = (struct sock_filter){
        .code = BPF_LD | BPF_W | BPF_ABS,
        .jt = 0, .jf = 0,
        .k = (uint32_t)offsetof(struct seccomp_data, arch)};
    f[i++] = (struct sock_filter){
        .code = BPF_JMP | BPF_JEQ | BPF_K,
        .jt = 0,
        .jf = (uint8_t)(n + 3), /* -> KILL at index n+5 */
        .k = AUDIT_ARCH_AARCH64};
    f[i++] = (struct sock_filter){
        .code = BPF_LD | BPF_W | BPF_ABS,
        .jt = 0, .jf = 0,
        .k = (uint32_t)offsetof(struct seccomp_data, nr)};
    for (size_t k = 0; k < n; k++) {
        f[i++] = (struct sock_filter){
            .code = BPF_JMP | BPF_JEQ | BPF_K,
            .jt = (uint8_t)(n - k), /* -> TRAP at index n+4 */
            .jf = 0,
            .k = kTrapNrs[k]};
    }
    f[i++] = (struct sock_filter){
        .code = BPF_RET | BPF_K, .jt = 0, .jf = 0, .k = SECCOMP_RET_ALLOW};
    f[i++] = (struct sock_filter){
        .code = BPF_RET | BPF_K, .jt = 0, .jf = 0, .k = SECCOMP_RET_TRAP};
#ifdef SECCOMP_RET_KILL_PROCESS
    f[i++] = (struct sock_filter){
        .code = BPF_RET | BPF_K, .jt = 0, .jf = 0, .k = SECCOMP_RET_KILL_PROCESS};
#else
    f[i++] = (struct sock_filter){
        .code = BPF_RET | BPF_K, .jt = 0, .jf = 0, .k = SECCOMP_RET_KILL};
#endif
    return i;
}

int arch_trap_install(int log_fd) {
    if (g_installed) {
        return 0;
    }
    g_log_fd = log_fd;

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

    /* Static buffer: no allocation, safe to call right after fork(). */
    static struct sock_filter filter[32];
    size_t len = build_filter(filter, sizeof(filter) / sizeof(filter[0]));
    if (len == 0) {
        return 1;
    }
    struct sock_fprog prog;
    prog.len = (unsigned short)len;
    prog.filter = filter;

    /* Requiring no_new_privs is what lets an unprivileged app install a
     * filter; it also matches Android's own app policy. */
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

int arch_trap_install(int log_fd) {
    (void)log_fd;
    return 1;
}

int arch_trap_is_installed(void) {
    return 0;
}

#endif
