#define _GNU_SOURCE 1

#include "execve_reentry.h"

#include <errno.h>
#include <fcntl.h>
#include <string.h>
#include <unistd.h>

#if defined(__linux__)
#include <sys/stat.h>
#include <signal.h>
#include <alloca.h>
/* Normal-context-only helpers (arch_execve_state_capture_self). */
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#endif

/*
 * See execve_reentry.h for the context contract. In short: everything
 * reachable from arch_guest_execve_reenter() uses stack buffers and
 * plain syscalls only -- no malloc, stdio, getenv or locks -- so the
 * same code is callable from the SIGSYS trap handler and from a
 * normal-context execve interposer. The only normal-context-only
 * parts are arch_execve_state_capture_self() (dladdr/fopen) and the
 * pure string helpers.
 */

/* Loader-originated exec goes in its own text section when the
 * integrator links archloader_text_range.ld (see README/CMake
 * snippet); the seccomp filter ALLOWs execve/execveat by
 * instruction_pointer range, so the svc must live here. */
#if defined(ARCHBOX_EXECVE_TEXT_SECTION)
#define ARCHLOAD_TEXT __attribute__((section(".text.archload"), used))
#else
#define ARCHLOAD_TEXT
#endif

#if defined(__aarch64__) && defined(__linux__)
#include <sys/syscall.h>

#ifndef __NR_execve
#define __NR_execve 221
#endif
#ifndef __NR_execveat
#define __NR_execveat 281
#endif
#ifndef __NR_rt_sigprocmask
#define __NR_rt_sigprocmask 135
#endif
#ifndef __NR_openat2
#define __NR_openat2 437
#endif

/* Kernel openat2() argument (include/uapi/linux/openat2.h shapes). */
struct arch_openat2_how {
    uint64_t flags;
    uint64_t mode;
    uint64_t resolve;
};
#define ARCH_RESOLVE_NO_MAGICLINKS 0x02u
#define ARCH_RESOLVE_BENEATH       0x08u
/* RESOLVE_IN_ROOT treats the dirfd as the filesystem root (absolute
 * symlink targets re-root under it) -- the chroot semantics the
 * manual fallback implements. RESOLVE_BENEATH alone would resolve
 * an absolute target in the HOST root and then fail the beneath
 * check, which is m1-resolver's launcher rule, not guest exec
 * semantics; IN_ROOT is the matching primitive here. */
#define ARCH_RESOLVE_IN_ROOT       0x10u

/* execveat flags we accept; anything else is -EINVAL in the core. */
#ifndef AT_SYMLINK_NOFOLLOW
#define AT_SYMLINK_NOFOLLOW 0x100
#endif
#ifndef AT_EMPTY_PATH
#define AT_EMPTY_PATH 0x1000
#endif

static long arch_reexec_raw_syscall6(long nr, long a0, long a1, long a2,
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
    return x0; /* kernel convention: -errno */
}

ARCHLOAD_TEXT
long arch_loader_raw_execve(const char *path, char *const argv[],
                            char *const envp[]) {
    return arch_reexec_raw_syscall6(__NR_execve, (long)(uintptr_t)path,
                                    (long)(uintptr_t)argv,
                                    (long)(uintptr_t)envp, 0, 0, 0);
}

ARCHLOAD_TEXT
long arch_loader_raw_execveat(int dirfd, const char *path,
                              char *const argv[], char *const envp[],
                              int flags) {
    return arch_reexec_raw_syscall6(__NR_execveat, (long)dirfd,
                                    (long)(uintptr_t)path,
                                    (long)(uintptr_t)argv,
                                    (long)(uintptr_t)envp, (long)flags, 0);
}

/* Query (set==NULL, how==SIG_BLOCK changes nothing) or replace the
 * kernel mask. Called only around the re-exec below; when the trap
 * filter intercepts rt_sigprocmask (set arg is not trap.c's scratch
 * sentinel) handle_rt_sigprocmask() in trap.c strips SIGSYS and
 * passes it through, which is exactly the cleaned value we want. */
static int arch_reexec_set_sigmask(uint64_t mask_lo) {
    long r = arch_reexec_raw_syscall6(__NR_rt_sigprocmask, SIG_SETMASK,
                                      (long)(uintptr_t)&mask_lo, 0, 8, 0, 0);
    if (r < 0) {
        errno = (int)-r;
        return -1;
    }
    return 0;
}

static int arch_reexec_query_sigmask(uint64_t *out) {
    uint64_t cur = 0;
    long r = arch_reexec_raw_syscall6(__NR_rt_sigprocmask, SIG_BLOCK,
                                      0, (long)(uintptr_t)&cur, 8, 0, 0);
    if (r < 0) {
        errno = (int)-r;
        return -1;
    }
    *out = cur;
    return 0;
}
#else /* !aarch64 linux: stubs so host builds still type-check */
long arch_loader_raw_execve(const char *path, char *const argv[],
                            char *const envp[]) {
    (void)path; (void)argv; (void)envp;
    errno = ENOSYS;
    return -ENOSYS;
}
long arch_loader_raw_execveat(int dirfd, const char *path,
                              char *const argv[], char *const envp[],
                              int flags) {
    (void)dirfd; (void)path; (void)argv; (void)envp; (void)flags;
    errno = ENOSYS;
    return -ENOSYS;
}
#endif

/* ------------------------------------------------------------------ */
/* Small stack-string helpers (no snprintf: stdio-adjacent, and the  */
/* handler path must stay allocation/lock free).                      */
/* ------------------------------------------------------------------ */

static int buf_append(char *buf, size_t cap, size_t *pos,
                      const char *s, size_t n) {
    if (*pos + n >= cap) {
        return -1;
    }
    memcpy(buf + *pos, s, n);
    *pos += n;
    buf[*pos] = '\0';
    return 0;
}

static int buf_append_str(char *buf, size_t cap, size_t *pos, const char *s) {
    return buf_append(buf, cap, pos, s, strlen(s));
}

/* Copy src into dst[cap]; -1/ENAMETOOLONG if it does not fit. */
static int copy_bounded(char *dst, size_t cap, const char *src) {
    size_t n = strlen(src);
    if (n >= cap) {
        errno = ENAMETOOLONG;
        return -1;
    }
    memcpy(dst, src, n + 1);
    return 0;
}

static int has_prefix(const char *s, const char *prefix) {
    size_t n = strlen(prefix);
    return strncmp(s, prefix, n) == 0;
}

/* Is `path` equal to or under `root` (both host paths, root without
 * trailing '/' unless root is "/")? */
static int path_is_or_under(const char *path, const char *root) {
    size_t rl = strlen(root);
    if (rl == 1 && root[0] == '/') {
        return path[0] == '/';
    }
    if (strncmp(path, root, rl) != 0) {
        return 0;
    }
    return path[rl] == '\0' || path[rl] == '/';
}

/* Format "/proc/self/fd/<fd>" or "/proc/self/cwd" without snprintf. */
static int format_proc_fd_path(int dirfd, char *out, size_t cap) {
    static const char kFd[] = "/proc/self/fd/";
    static const char kCwd[] = "/proc/self/cwd";
    size_t pos = 0;
    if (dirfd == AT_FDCWD) {
        if (strlen(kCwd) >= cap) { errno = ENAMETOOLONG; return -1; }
        memcpy(out, kCwd, strlen(kCwd) + 1);
        return 0;
    }
    if (buf_append_str(out, cap, &pos, kFd) != 0) {
        errno = ENAMETOOLONG;
        return -1;
    }
    char tmp[16];
    size_t t = 0;
    unsigned int v;
    if (dirfd < 0) { /* AT_FDCWD is -100; handled above. Other <0: bad. */
        if (buf_append(out, cap, &pos, "-1", 2) != 0) {
            errno = ENAMETOOLONG;
            return -1;
        }
        (void)tmp; (void)t; (void)v;
        out[pos] = '\0';
        return 0;
    }
    v = (unsigned int)dirfd;
    while (v > 0) {
        tmp[t++] = (char)('0' + (v % 10u));
        v /= 10u;
    }
    if (t == 0) {
        tmp[t++] = '0';
    }
    while (t > 0) {
        t--;
        if (buf_append(out, cap, &pos, &tmp[t], 1) != 0) {
            errno = ENAMETOOLONG;
            return -1;
        }
    }
    return 0;
}

/* readlink("/proc/self/fd/<dirfd>" or cwd) into out. Strips a
 * trailing " (deleted)". -1/errno on failure. */
static int readlink_dir_base(int dirfd, char *out, size_t cap) {
    char linkpath[64];
    if (format_proc_fd_path(dirfd, linkpath, sizeof(linkpath)) != 0) {
        return -1;
    }
    ssize_t n = readlink(linkpath, out, cap - 1);
    if (n < 0) {
        return -1;
    }
    if ((size_t)n >= cap - 1) {
        errno = ENAMETOOLONG;
        return -1;
    }
    out[n] = '\0';
    static const char kDeleted[] = " (deleted)";
    size_t blen = (size_t)n;
    size_t dlen = sizeof(kDeleted) - 1;
    if (blen > dlen && strcmp(out + blen - dlen, kDeleted) == 0) {
        errno = ENOENT; /* deleted dirs: materialized path would be stale */
        return -1;
    }
    return 0;
}

/* ------------------------------------------------------------------ */
/* Global state                                                       */
/* ------------------------------------------------------------------ */

static arch_guest_exec_state_t g_state;

arch_guest_exec_state_t *arch_guest_exec_state_global(void) {
    return &g_state;
}

void arch_execve_record_loader_text_range(arch_guest_exec_state_t *st,
                                          uintptr_t lo, uintptr_t hi) {
    if (!st || lo == 0 || hi <= lo) {
        return;
    }
    if (st->loader_text_lo == 0 || lo < st->loader_text_lo) {
        st->loader_text_lo = lo;
    }
    if (hi > st->loader_text_hi) {
        st->loader_text_hi = hi;
    }
}

int arch_execve_caller_is_loader(const arch_guest_exec_state_t *st,
                                 uintptr_t pc, uintptr_t lr) {
    if (!st || st->loader_text_lo == 0 || st->loader_text_hi <= st->loader_text_lo) {
        return 0;
    }
    if ((pc >= st->loader_text_lo && pc < st->loader_text_hi) ||
        (lr >= st->loader_text_lo && lr < st->loader_text_hi)) {
        return 1;
    }
    return 0;
}

/* Optional linker-script symbols (archloader_text_range.ld). Weak so
 * builds without the script still link; addresses are 0 then. */
extern char __arch_loader_text_start __attribute__((weak));
extern char __arch_loader_text_end __attribute__((weak));

int arch_execve_state_capture_self(arch_guest_exec_state_t *st) {
    if (!st) {
        errno = EINVAL;
        return -1;
    }
    /* Loader binary path: the process image IS the loader bin in the
     * manual-map design (the mapper never kernel-execs the guest),
     * so /proc/self/exe is stable for the life of the process. */
    if (st->loader_bin[0] == '\0') {
        ssize_t n = readlink("/proc/self/exe", st->loader_bin,
                             sizeof(st->loader_bin) - 1);
        if (n > 0) {
            st->loader_bin[n] = '\0';
        }
    }
    if (&__arch_loader_text_start != NULL && &__arch_loader_text_end != NULL &&
        (uintptr_t)&__arch_loader_text_end > (uintptr_t)&__arch_loader_text_start) {
        arch_execve_record_loader_text_range(
            st, (uintptr_t)&__arch_loader_text_start,
            (uintptr_t)&__arch_loader_text_end);
    }
    /* Union the mappings of this module's file (bin or shim .so):
     * covers text in every PT_LOAD, not just .text.archload. */
#if defined(__linux__)
    {
        char modpath[PATH_MAX];
        modpath[0] = '\0';
#if defined(__has_include)
        /* dladdr is in <dlfcn.h> on Linux; guarded at compile time by
         * the include below being unconditional on Linux. */
#endif
        Dl_info info;
        memset(&info, 0, sizeof(info));
        if (dladdr((const void *)&arch_guest_execve_reenter, &info) != 0 &&
            info.dli_fname && info.dli_fname[0] != '\0') {
            size_t ln = strlen(info.dli_fname);
            if (ln < sizeof(modpath)) {
                memcpy(modpath, info.dli_fname, ln + 1);
            }
        }
        if (modpath[0] == '\0' && st->loader_bin[0] != '\0') {
            memcpy(modpath, st->loader_bin, strlen(st->loader_bin) + 1);
        }
        if (modpath[0] != '\0') {
            FILE *f = fopen("/proc/self/maps", "r");
            if (f) {
                char line[1024];
                while (fgets(line, sizeof(line), f)) {
                    if (!strstr(line, modpath)) {
                        continue;
                    }
                    char *dash = strchr(line, '-');
                    if (!dash) {
                        continue;
                    }
                    *dash = '\0';
                    char *end1 = NULL;
                    char *end2 = NULL;
                    unsigned long long lo = strtoull(line, &end1, 16);
                    unsigned long long hi = strtoull(dash + 1, &end2, 16);
                    if (end1 != line && end2 != dash + 1 && hi > lo) {
                        arch_execve_record_loader_text_range(
                            st, (uintptr_t)lo, (uintptr_t)hi);
                    }
                }
                fclose(f);
            }
        }
    }
#endif
    return st->loader_bin[0] != '\0' ? 0 : -1;
}

/* ------------------------------------------------------------------ */
/* ARCHBOX_STATE format / parse                                      */
/* ------------------------------------------------------------------ */

static int field_has_pipe(const char *s) {
    return s && strchr(s, '|') != NULL;
}

static int append_field(char *out, size_t cap, size_t *pos, const char *s) {
    if (buf_append_str(out, cap, pos, s) != 0) {
        errno = ENAMETOOLONG;
        return -1;
    }
    return 0;
}

int arch_format_state_value(const arch_guest_exec_state_t *st,
                            char *out, size_t cap) {
    if (!st || !out || cap == 0) {
        errno = EINVAL;
        return -1;
    }
    if (st->rootfs[0] == '\0' || st->guest_exe[0] == '\0' ||
        st->host_exe[0] == '\0' || st->fake_ids[0] == '\0' ||
        (st->already_filtered != 0 && st->already_filtered != 1) ||
        field_has_pipe(st->rootfs) || field_has_pipe(st->guest_exe) ||
        field_has_pipe(st->host_exe) || field_has_pipe(st->fake_ids)) {
        errno = EINVAL; /* '|' cannot be escaped in v1: refuse to emit */
        return -1;
    }
    size_t pos = 0;
    out[0] = '\0';
    if (append_field(out, cap, &pos, st->rootfs) != 0) return -1;
    if (append_field(out, cap, &pos, "|") != 0) return -1;
    if (append_field(out, cap, &pos, st->guest_exe) != 0) return -1;
    if (append_field(out, cap, &pos, "|") != 0) return -1;
    if (append_field(out, cap, &pos, st->host_exe) != 0) return -1;
    if (append_field(out, cap, &pos, "|") != 0) return -1;
    if (append_field(out, cap, &pos, st->fake_ids) != 0) return -1;
    if (append_field(out, cap, &pos, "|") != 0) return -1;
    if (append_field(out, cap, &pos, st->already_filtered ? "1" : "0") != 0) {
        return -1;
    }
    return (int)pos;
}

int arch_parse_state_value(const char *value, arch_guest_exec_state_t *out) {
    if (!value || !out) {
        errno = EINVAL;
        return -1;
    }
    memset(out, 0, sizeof(*out));
    out->trap_log_fd = -1;
    /* Exactly 4 separators -> 5 fields. Field 5 must be the whole
     * remainder and exactly "0" or "1" (v1; extensions would be
     * "|key=value" fields AFTER field 5, reserved). */
    const char *f[5];
    size_t fl[5];
    const char *p = value;
    for (int i = 0; i < 4; i++) {
        const char *bar = strchr(p, '|');
        if (!bar) {
            errno = EINVAL;
            return -1;
        }
        f[i] = p;
        fl[i] = (size_t)(bar - p);
        p = bar + 1;
    }
    f[4] = p;
    fl[4] = strlen(p);
    if (strchr(p, '|') != NULL) {
        errno = EINVAL; /* extra field in v1 */
        return -1;
    }
    char *dst[4] = {out->rootfs, out->guest_exe, out->host_exe, out->fake_ids};
    size_t caps[4] = {sizeof(out->rootfs), sizeof(out->guest_exe),
                      sizeof(out->host_exe), sizeof(out->fake_ids)};
    for (int i = 0; i < 4; i++) {
        if (fl[i] == 0 || fl[i] >= caps[i]) {
            errno = EINVAL;
            return -1;
        }
        memcpy(dst[i], f[i], fl[i]);
        dst[i][fl[i]] = '\0';
    }
    if (fl[4] == 1 && f[4][0] == '0') {
        out->already_filtered = 0;
    } else if (fl[4] == 1 && f[4][0] == '1') {
        out->already_filtered = 1;
    } else {
        errno = EINVAL;
        return -1;
    }
    return 0;
}

/* ------------------------------------------------------------------ */
/* Lexical guest-path normalization (mirrors m1-resolver)            */
/* ------------------------------------------------------------------ */

int arch_guest_path_normalize(const char *in, char *out, size_t cap) {
    if (!in || !out || cap < 2) {
        errno = EINVAL;
        return -1;
    }
    if (in[0] != '/') {
        errno = EINVAL;
        return -1;
    }
    size_t pos = 0;
    out[pos++] = '/';
    out[pos] = '\0';
    const char *p = in;
    while (*p) {
        while (*p == '/') p++;
        if (!*p) break;
        const char *comp = p;
        while (*p && *p != '/') p++;
        size_t clen = (size_t)(p - comp);
        if (clen == 1 && comp[0] == '.') {
            continue;
        }
        if (clen == 2 && comp[0] == '.' && comp[1] == '.') {
            if (pos <= 1) { /* ".." at the guest root would escape */
                errno = EACCES;
                return -1;
            }
            /* Pop the last component: truncate before its '/'. */
            size_t i = pos - 1;
            while (i > 0 && out[i - 1] != '/') i--;
            /* out = out[0..i-1]; keep at least "/" */
            pos = (i == 0) ? 1 : i - 1 + 1;
            if (pos > 1) {
                pos--; /* drop the '/' we just kept position of */
                if (pos < 1) pos = 1;
            }
            out[pos] = '\0';
            if (pos > 1 && out[pos - 1] != '/') {
                /* unreachable by construction; kept defensive */
            }
            continue;
        }
        if (pos > 1) {
            if (buf_append(out, cap, &pos, "/", 1) != 0) {
                errno = ENAMETOOLONG;
                return -1;
            }
        }
        if (buf_append(out, cap, &pos, comp, clen) != 0) {
            errno = ENAMETOOLONG;
            return -1;
        }
    }
    return 0;
}

/* ------------------------------------------------------------------ */
/* Confinement: guest path -> canonical host path under rootfs       */
/* ------------------------------------------------------------------ */

#if defined(__linux__)
/* Component-wise manual confinement (fallback when openat2 is
 * unavailable/blocked). Guest-style symlink handling: absolute
 * targets are re-rooted under rootfs, relative targets resolve
 * against the components resolved so far. Restarts from the root
 * on every expansion, bounded by ARCH_MAX_SYMLINK_EXPANSIONS. */
static int manual_confine(const char *rootfs, const char *guest_norm,
                          char *out_host, size_t cap) {
    char cur[PATH_MAX];
    if (copy_bounded(cur, sizeof(cur), guest_norm) != 0) {
        return -1;
    }
    int expansions = 0;
    for (;;) {
        char host[PATH_MAX];
        size_t hpos = 0;
        host[0] = '\0';
        int at_root = (rootfs[0] == '/' && rootfs[1] == '\0');
        if (!at_root && buf_append_str(host, sizeof(host), &hpos, rootfs) != 0) {
            errno = ENAMETOOLONG;
            return -1;
        }
        char done[PATH_MAX]; /* guest components resolved so far */
        done[0] = '\0';
        const char *p = cur;
        int restarted = 0;
        while (*p) {
            while (*p == '/') p++;
            if (!*p) break;
            const char *comp = p;
            while (*p && *p != '/') p++;
            size_t clen = (size_t)(p - comp);
            if (clen == 0) continue;
            /* host prefix with this component */
            char prefix[PATH_MAX];
            if (copy_bounded(prefix, sizeof(prefix), host) != 0) return -1;
            size_t ppos = strlen(prefix);
            if (buf_append(prefix, sizeof(prefix), &ppos, "/", 1) != 0 ||
                buf_append(prefix, sizeof(prefix), &ppos, comp, clen) != 0) {
                errno = ENAMETOOLONG;
                return -1;
            }
            struct stat lst;
            if (lstat(prefix, &lst) != 0) {
                return -1; /* ENOENT etc propagated */
            }
            if (S_ISLNK(lst.st_mode)) {
                char target[PATH_MAX];
                ssize_t tn = readlink(prefix, target, sizeof(target) - 1);
                if (tn < 0) {
                    return -1;
                }
                if ((size_t)tn >= sizeof(target) - 1) {
                    errno = ENAMETOOLONG;
                    return -1;
                }
                target[tn] = '\0';
                if (++expansions > ARCH_MAX_SYMLINK_EXPANSIONS) {
                    errno = ELOOP;
                    return -1;
                }
                char next[PATH_MAX * 2];
                next[0] = '\0';
                size_t npos = 0;
                if (target[0] == '/') {
                    if (buf_append_str(next, sizeof(next), &npos, target) != 0) {
                        errno = ENAMETOOLONG;
                        return -1;
                    }
                    if (buf_append_str(next, sizeof(next), &npos, p) != 0) {
                        errno = ENAMETOOLONG;
                        return -1;
                    }
                } else {
                    if (done[0] != '\0' &&
                        buf_append_str(next, sizeof(next), &npos, done) != 0) {
                        errno = ENAMETOOLONG;
                        return -1;
                    }
                    if (buf_append(next, sizeof(next), &npos, "/", 1) != 0 ||
                        buf_append_str(next, sizeof(next), &npos, target) != 0 ||
                        buf_append_str(next, sizeof(next), &npos, p) != 0) {
                        errno = ENAMETOOLONG;
                        return -1;
                    }
                }
                char norm[PATH_MAX];
                if (arch_guest_path_normalize(next, norm, sizeof(norm)) != 0) {
                    return -1; /* EACCES on escape */
                }
                if (copy_bounded(cur, sizeof(cur), norm) != 0) {
                    return -1;
                }
                restarted = 1;
                break;
            }
            int is_last = (*p == '\0');
            if (!is_last && !S_ISDIR(lst.st_mode)) {
                errno = ENOTDIR;
                return -1;
            }
            if (buf_append(host, sizeof(host), &hpos, "/", 1) != 0 ||
                buf_append(host, sizeof(host), &hpos, comp, clen) != 0) {
                errno = ENAMETOOLONG;
                return -1;
            }
            /* Append comp to done with its own length. */
            {
                size_t dpos = strlen(done);
                if (buf_append(done, sizeof(done), &dpos, "/", 1) != 0 ||
                    buf_append(done, sizeof(done), &dpos, comp, clen) != 0) {
                    errno = ENAMETOOLONG;
                    return -1;
                }
            }
            (void)is_last;
        }
        if (restarted) {
            continue;
        }
        if (hpos == 0) { /* guest "/" with rootfs "/" */
            if (cap < 2) { errno = ENAMETOOLONG; return -1; }
            out_host[0] = '/';
            out_host[1] = '\0';
            return 0;
        }
        if (copy_bounded(out_host, cap, host) != 0) {
            return -1;
        }
        return 0;
    }
}

static int confine_guest(const char *rootfs, const char *guest_norm,
                         char *out_host, size_t cap) {
#if defined(__aarch64__)
    /* Primary: openat2(RESOLVE_IN_ROOT|RESOLVE_NO_MAGICLINKS)
     * against a rootfs dirfd. The kernel does the confinement and
     * symlink resolution atomically with the dirfd as root --
     * absolute targets re-root under it (chroot semantics) -- and
     * readlink(/proc/self/fd/N) then yields the canonical host path.
     * This matches the manual fallback below. */
    {
        int rootfd = open(rootfs, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        if (rootfd >= 0) {
            struct arch_openat2_how how;
            memset(&how, 0, sizeof(how));
            how.flags = (uint64_t)(O_RDONLY | O_CLOEXEC);
            how.resolve = ARCH_RESOLVE_IN_ROOT | ARCH_RESOLVE_NO_MAGICLINKS;
            const char *rel = guest_norm[0] == '/' ? guest_norm + 1 : guest_norm;
            if (rel[0] == '\0') {
                rel = ".";
            }
            long fd = arch_reexec_raw_syscall6(
                __NR_openat2, (long)rootfd, (long)(uintptr_t)rel,
                (long)(uintptr_t)&how, 0, 0, 0);
            if (fd >= 0) {
                char linkpath[64];
                if (format_proc_fd_path((int)fd, linkpath, sizeof(linkpath)) == 0) {
                    ssize_t n = readlink(linkpath, out_host, cap - 1);
                    close((int)fd);
                    close(rootfd);
                    if (n < 0) {
                        return -1;
                    }
                    if ((size_t)n >= cap - 1) {
                        errno = ENAMETOOLONG;
                        return -1;
                    }
                    out_host[n] = '\0';
                    /* Defense in depth: RESOLVE_IN_ROOT already
                     * guarantees this; keep the invariant visible. */
                    if (!path_is_or_under(out_host, rootfs)) {
                        errno = EACCES;
                        return -1;
                    }
                    return 0;
                }
                close((int)fd);
            } else {
                int e = (int)-fd;
                close(rootfd);
                if (e != ENOSYS && e != EINVAL && e != EPERM) {
                    errno = e; /* ENOENT (overlay's cue), ELOOP, ... */
                    return -1;
                }
                /* ENOSYS/EINVAL/EPERM: kernel/seccomp without openat2
                 * (Android app seccomp commonly EPERMs it) -> manual. */
            }
        }
    }
#endif
    return manual_confine(rootfs, guest_norm, out_host, cap);
}

/* Primary candidate, then the m1-resolver pkg overlay. */
static int resolve_candidate(const char *rootfs, const char *guest_norm,
                             char *out_host, size_t cap) {
    if (confine_guest(rootfs, guest_norm, out_host, cap) == 0) {
        return 0;
    }
    if (errno != ENOENT) {
        return -1;
    }
    char overlay[PATH_MAX];
    static const char kOverlay[] = "/home/archbox/.local/pkg";
    size_t pos = 0;
    overlay[0] = '\0';
    if (buf_append_str(overlay, sizeof(overlay), &pos, kOverlay) != 0 ||
        buf_append_str(overlay, sizeof(overlay), &pos, guest_norm) != 0) {
        errno = ENAMETOOLONG;
        return -1;
    }
    char norm[PATH_MAX];
    if (arch_guest_path_normalize(overlay, norm, sizeof(norm)) != 0) {
        return -1;
    }
    return confine_guest(rootfs, norm, out_host, cap);
}
#endif /* __linux__ */

/* ------------------------------------------------------------------ */
/* Shebang / ELF classification                                      */
/* ------------------------------------------------------------------ */

/* Parse the first line of prefix[0..len). Kernel binfmt_script rules:
 * after "#!", skip blanks, interpreter token, then the REST of the
 * line trimmed of surrounding blanks is ONE optional argument
 * ("#!/bin/sh -e -x" -> single arg "-e -x"). Line is capped at the
 * kernel's 256-byte binprm buffer; trailing CR and a NUL byte end it.
 * Returns 1 script, 0 not-a-script, -1 bad shebang (ENOEXEC). */
static int parse_shebang(const unsigned char *prefix, size_t len,
                         char *interp, size_t interp_cap,
                         char *arg, size_t arg_cap, int *has_arg) {
    *has_arg = 0;
    arg[0] = '\0';
    if (len < 2 || prefix[0] != '#' || prefix[1] != '!') {
        return 0;
    }
    size_t linelen = 0;
    while (linelen < len && linelen < 256 && prefix[linelen] != '\n' &&
           prefix[linelen] != '\0') {
        linelen++;
    }
    while (linelen > 2 && prefix[linelen - 1] == '\r') {
        linelen--;
    }
    size_t i = 2;
    while (i < linelen && (prefix[i] == ' ' || prefix[i] == '\t')) {
        i++;
    }
    if (i >= linelen) {
        errno = ENOEXEC;
        return -1;
    }
    size_t start = i;
    while (i < linelen && prefix[i] != ' ' && prefix[i] != '\t') {
        i++;
    }
    size_t ilen = i - start;
    if (ilen == 0 || ilen >= interp_cap) {
        errno = ENOEXEC;
        return -1;
    }
    memcpy(interp, prefix + start, ilen);
    interp[ilen] = '\0';
    while (i < linelen && (prefix[i] == ' ' || prefix[i] == '\t')) {
        i++;
    }
    size_t aend = linelen;
    while (aend > i && (prefix[aend - 1] == ' ' || prefix[aend - 1] == '\t')) {
        aend--;
    }
    if (aend > i) {
        size_t alen = aend - i;
        if (alen >= arg_cap) {
            errno = ENOEXEC;
            return -1;
        }
        memcpy(arg, prefix + i, alen);
        arg[alen] = '\0';
        *has_arg = 1;
    }
    return 1;
}

static int elf_is_aarch64_executable(const unsigned char *p, size_t len) {
    if (len < 20 || p[0] != 0x7F || p[1] != 'E' || p[2] != 'L' || p[3] != 'F') {
        return 0;
    }
    unsigned int type = (unsigned int)p[16] | ((unsigned int)p[17] << 8);
    if (p[5] == 2) { /* ELFDATA2MSB */
        type = ((unsigned int)p[16] << 8) | (unsigned int)p[17];
    }
    if (type != 2 && type != 3) { /* ET_EXEC / ET_DYN only */
        return 0;
    }
    unsigned int machine;
    if (p[5] == 2) {
        machine = ((unsigned int)p[18] << 8) | (unsigned int)p[19];
    } else {
        machine = (unsigned int)p[18] | ((unsigned int)p[19] << 8);
    }
    return machine == ARCH_EM_AARCH64;
}

struct shebang_level {
    char script_host[PATH_MAX];
    char guest[PATH_MAX];
    char arg[256];
    int has_arg;
};

int arch_resolve_guest_program(const arch_guest_exec_state_t *st,
                               const char *guest_abs,
                               arch_resolved_program_t *out) {
#if !defined(__linux__)
    (void)st; (void)guest_abs; (void)out;
    errno = ENOSYS;
    return -1;
#else
    if (!st || !guest_abs || !out || st->rootfs[0] == '\0') {
        errno = EINVAL;
        return -1;
    }
    memset(out, 0, sizeof(*out));

    char cur[PATH_MAX];
    char norm0[PATH_MAX];
    if (arch_guest_path_normalize(guest_abs, norm0, sizeof(norm0)) != 0) {
        return -1;
    }
    if (copy_bounded(cur, sizeof(cur), norm0) != 0) {
        return -1;
    }
    if (copy_bounded(out->guest_path, sizeof(out->guest_path), norm0) != 0) {
        return -1;
    }

    struct shebang_level levels[ARCH_MAX_SHEBANG_LEVELS];
    int nlevels = 0;
    char host_canon[PATH_MAX];

    for (;;) {
        /* Loop detection on normalized guest paths (m1-resolver). */
        for (int i = 0; i < nlevels; i++) {
            if (strcmp(levels[i].guest, cur) == 0) {
                errno = ELOOP;
                return -1;
            }
        }
        if (resolve_candidate(st->rootfs, cur, host_canon,
                              sizeof(host_canon)) != 0) {
            return -1;
        }
        int fd = open(host_canon, O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            return -1;
        }
        struct stat sb;
        if (fstat(fd, &sb) != 0) {
            int e = errno;
            close(fd);
            errno = e;
            return -1;
        }
        if (S_ISDIR(sb.st_mode) || (sb.st_mode & 0111) == 0) {
            close(fd);
            errno = EACCES; /* kernel execve: dir or no-exec -> EACCES */
            return -1;
        }
        unsigned char prefix[8192];
        ssize_t got = pread(fd, prefix, sizeof(prefix), 0);
        int saved = errno;
        close(fd);
        if (got < 0) {
            errno = saved;
            return -1;
        }
        char interp[PATH_MAX];
        char sarg[256];
        int has_arg = 0;
        int is_script = parse_shebang(prefix, (size_t)got, interp,
                                      sizeof(interp), sarg, sizeof(sarg),
                                      &has_arg);
        if (is_script < 0) {
            return -1; /* ENOEXEC from parse_shebang */
        }
        if (is_script) {
            if (nlevels >= ARCH_MAX_SHEBANG_LEVELS) {
                errno = ELOOP;
                return -1;
            }
            if (interp[0] != '/') {
                errno = ENOENT; /* kernel: relative interp is not found */
                return -1;
            }
            struct shebang_level *lv = &levels[nlevels];
            if (copy_bounded(lv->script_host, sizeof(lv->script_host),
                             host_canon) != 0 ||
                copy_bounded(lv->guest, sizeof(lv->guest), cur) != 0 ||
                copy_bounded(lv->arg, sizeof(lv->arg), sarg) != 0) {
                return -1;
            }
            lv->has_arg = has_arg;
            nlevels++;
            if (arch_guest_path_normalize(interp, cur, sizeof(cur)) != 0) {
                return -1;
            }
            continue;
        }
        /* Plain ELF (or junk -> ENOEXEC). */
        if (!elf_is_aarch64_executable(prefix, (size_t)got)) {
            errno = ENOEXEC; /* shell-level /bin/sh fallback is the guest's job */
            return -1;
        }
        if (copy_bounded(out->host_exe, sizeof(out->host_exe),
                         host_canon) != 0) {
            return -1;
        }
        out->is_script = nlevels > 0;
        if (nlevels > 0 &&
            copy_bounded(out->script_host, sizeof(out->script_host),
                         levels[0].script_host) != 0) {
            return -1;
        }
        /* Flatten kernel-style, innermost script first:
         * L2: arg2, L2host, L1: arg1, L1host, L0: arg0
         * (L0host is appended by the caller as script_host). */
        out->n_pre = 0;
        for (int i = nlevels - 1; i >= 0; i--) {
            if (levels[i].has_arg) {
                if (out->n_pre >= ARCH_PREAMBLE_ARG_MAX) {
                    errno = E2BIG;
                    return -1;
                }
                if (copy_bounded(out->pre_storage[out->n_pre],
                                 sizeof(out->pre_storage[out->n_pre]),
                                 levels[i].arg) != 0) {
                    return -1;
                }
                out->pre_argv[out->n_pre] = out->pre_storage[out->n_pre];
                out->n_pre++;
            }
            if (i >= 1) {
                if (out->n_pre >= ARCH_PREAMBLE_ARG_MAX) {
                    errno = E2BIG;
                    return -1;
                }
                if (copy_bounded(out->pre_storage[out->n_pre],
                                 sizeof(out->pre_storage[out->n_pre]),
                                 levels[i].script_host) != 0) {
                    return -1;
                }
                out->pre_argv[out->n_pre] = out->pre_storage[out->n_pre];
                out->n_pre++;
            }
        }
        out->pre_argv[out->n_pre] = NULL;
        return 0;
    }
#endif
}

/* ------------------------------------------------------------------ */
/* execve / execveat re-entry core                                   */
/* ------------------------------------------------------------------ */

/* Materialize (dirfd, path, flags) to a guest-absolute path string
 * (not yet normalized; the resolver normalizes). */
static int materialize_guest_path(const arch_guest_exec_state_t *st,
                                  int dirfd, const char *path, int flags,
                                  int is_execveat, char *out, size_t cap) {
#if !defined(__linux__)
    (void)st; (void)dirfd; (void)path; (void)flags; (void)is_execveat;
    (void)out; (void)cap;
    errno = ENOSYS;
    return -1;
#else
    int empty_path = is_execveat && (flags & AT_EMPTY_PATH) &&
                     (path == NULL || path[0] == '\0');
    if (empty_path) {
        if (dirfd < 0) {
            errno = EINVAL;
            return -1;
        }
        char host[PATH_MAX];
        if (readlink_dir_base(dirfd, host, sizeof(host)) != 0) {
            return -1; /* ENOENT for deleted; socket/pipe readlinks
                          (e.g. "pipe:[123]") fail the prefix test below */
        }
        if (!path_is_or_under(host, st->rootfs)) {
            errno = ENOEXEC; /* e.g. memfd: TODO map via fd, see README */
            return -1;
        }
        const char *rel = st->rootfs[0] == '/' && st->rootfs[1] == '\0'
                              ? host
                              : host + strlen(st->rootfs);
        if (rel[0] == '\0') {
            rel = "/";
        }
        return copy_bounded(out, cap, rel);
    }
    if (!path || path[0] == '\0') {
        errno = ENOENT;
        return -1;
    }
    if (path[0] == '/') {
        return copy_bounded(out, cap, path);
    }
    /* Relative: materialize the base directory (dirfd or cwd). */
    int basefd = is_execveat ? dirfd : AT_FDCWD;
    char host[PATH_MAX];
    if (readlink_dir_base(basefd, host, sizeof(host)) != 0) {
        return -1;
    }
    if (!path_is_or_under(host, st->rootfs)) {
        /* Guest cwd/fd outside the rootfs (host app dirs): guest
         * relative exec cannot be confined. Documented divergence;
         * kernel would exec the host file. See README "cwd". */
        errno = ENOENT;
        return -1;
    }
    const char *rel = st->rootfs[0] == '/' && st->rootfs[1] == '\0'
                          ? host
                          : host + strlen(st->rootfs);
    size_t pos = 0;
    out[0] = '\0';
    if (rel[0] != '\0' && buf_append_str(out, cap, &pos, rel) != 0) {
        errno = ENAMETOOLONG;
        return -1;
    }
    if (buf_append(out, cap, &pos, "/", 1) != 0 ||
        buf_append_str(out, cap, &pos, path) != 0) {
        errno = ENAMETOOLONG;
        return -1;
    }
    return 0;
#endif
}

/* Count a NULL-terminated string vector, enforcing handler caps. */
static int count_capped(char *const v[], size_t *total_bytes) {
    size_t n = 0;
    size_t bytes = 0;
    if (!v) {
        *total_bytes = 0;
        return 0;
    }
    for (; v[n] != NULL; n++) {
        if (n >= ARCH_REEXEC_MAX_ENTRIES) {
            errno = E2BIG;
            return -1;
        }
        bytes += strlen(v[n]) + 1;
        if (bytes > ARCH_REEXEC_MAX_BYTES) {
            errno = E2BIG;
            return -1;
        }
    }
    *total_bytes = bytes;
    return (int)n;
}

static int reenter_core(const arch_guest_exec_state_t *st_in, int dirfd,
                        const char *path, char *const argv[],
                        char *const envp[], int flags, int is_execveat) {
#if !defined(__linux__) || !defined(__aarch64__)
    (void)st_in; (void)dirfd; (void)path; (void)argv; (void)envp;
    (void)flags; (void)is_execveat;
    errno = ENOSYS;
    return -1;
#else
    if (!st_in || st_in->rootfs[0] == '\0') {
        errno = EINVAL;
        return -1;
    }
    if (is_execveat &&
        (flags & ~(AT_SYMLINK_NOFOLLOW | AT_EMPTY_PATH)) != 0) {
        errno = EINVAL;
        return -1;
    }
    arch_guest_exec_state_t st = *st_in; /* mutable local copy */
    if (st.loader_bin[0] == '\0') {
        ssize_t n = readlink("/proc/self/exe", st.loader_bin,
                             sizeof(st.loader_bin) - 1);
        if (n <= 0) {
            errno = ENOENT;
            return -1;
        }
        st.loader_bin[n] = '\0';
    }

    /* Fake-id snapshot: trap.c's handler-cached string wins over the
     * state copy (guest setuid-family calls mutate only the cache). */
    if (&arch_trap_current_ids_string != NULL) {
        char ids[sizeof(st.fake_ids)];
        if (arch_trap_current_ids_string(ids, sizeof(ids)) == 0 &&
            ids[0] != '\0') {
            memcpy(st.fake_ids, ids, strlen(ids) + 1);
        }
    }
    if (st.fake_ids[0] == '\0') {
        static const char kDefault[] = "0,0,0,0,0,0";
        memcpy(st.fake_ids, kDefault, sizeof(kDefault));
    }

    char guest_abs[PATH_MAX];
    if (materialize_guest_path(&st, dirfd, path, flags, is_execveat,
                               guest_abs, sizeof(guest_abs)) != 0) {
        return -1;
    }

    if (is_execveat && (flags & AT_SYMLINK_NOFOLLOW)) {
        /* Pre-check on the lexical primary candidate; the resolver's
         * overlay candidate is not re-checked (skeleton limit). */
        char host_lex[PATH_MAX];
        char norm[PATH_MAX];
        if (arch_guest_path_normalize(guest_abs, norm, sizeof(norm)) == 0) {
            size_t pos = 0;
            host_lex[0] = '\0';
            int ok = !(st.rootfs[0] == '/' && st.rootfs[1] == '\0');
            if ((!ok || buf_append_str(host_lex, sizeof(host_lex), &pos,
                                       st.rootfs) == 0) &&
                buf_append_str(host_lex, sizeof(host_lex), &pos, norm) == 0) {
                struct stat lst;
                if (lstat(host_lex, &lst) == 0 && S_ISLNK(lst.st_mode)) {
                    errno = ELOOP;
                    return -1;
                }
            }
        }
    }

    arch_resolved_program_t resolved;
    if (arch_resolve_guest_program(&st, guest_abs, &resolved) != 0) {
        return -1;
    }

    /* Loop guard: a guest execve of the loader binary itself must
     * not re-enter this path forever. */
    if (strcmp(resolved.host_exe, st.loader_bin) == 0) {
        errno = EACCES;
        return -1;
    }

    size_t argv_bytes = 0, env_bytes = 0;
    int argc = count_capped(argv, &argv_bytes);
    if (argc < 0) {
        return -1;
    }
    int envc = count_capped(envp, &env_bytes);
    if (envc < 0) {
        return -1;
    }
    if (argv_bytes + env_bytes > ARCH_REEXEC_MAX_BYTES) {
        errno = E2BIG;
        return -1;
    }

    /* State for the new image: guestExe/hostExe describe the NEW
     * program; fakeIds is the snapshot above; alreadyFiltered is
     * forced from the live state (1 whenever we were reached via the
     * trap, which is the only way the filter can be installed). */
    arch_guest_exec_state_t new_st = st;
    if (copy_bounded(new_st.guest_exe, sizeof(new_st.guest_exe),
                     resolved.guest_path) != 0 ||
        copy_bounded(new_st.host_exe, sizeof(new_st.host_exe),
                     resolved.host_exe) != 0) {
        return -1;
    }
    new_st.already_filtered = st.already_filtered ? 1 : 0;

    size_t state_cap = sizeof(new_st.rootfs) + sizeof(new_st.guest_exe) +
                       sizeof(new_st.host_exe) + sizeof(new_st.fake_ids) + 8;
    char *state_value = (char *)alloca(state_cap);
    if (arch_format_state_value(&new_st, state_value, state_cap) < 0) {
        return -1;
    }
    char *state_entry = (char *)alloca(state_cap + 32);
    size_t spos = 0;
    state_entry[0] = '\0';
    if (buf_append_str(state_entry, state_cap + 32, &spos,
                       ARCHBOX_STATE_PREFIX) != 0 ||
        buf_append_str(state_entry, state_cap + 32, &spos, state_value) != 0) {
        errno = ENAMETOOLONG;
        return -1;
    }

    char *ids_entry = (char *)alloca(96);
    size_t ipos = 0;
    ids_entry[0] = '\0';
    if (buf_append_str(ids_entry, 96, &ipos, ARCHBOX_IDS_PREFIX) != 0 ||
        buf_append_str(ids_entry, 96, &ipos, st.fake_ids) != 0) {
        errno = ENAMETOOLONG;
        return -1;
    }

    char *root_entry = (char *)alloca(PATH_MAX + 32);
    size_t rpos = 0;
    root_entry[0] = '\0';
    if (buf_append_str(root_entry, PATH_MAX + 32, &rpos,
                       ARCHBOX_ROOT_PREFIX) != 0 ||
        buf_append_str(root_entry, PATH_MAX + 32, &rpos, st.rootfs) != 0) {
        errno = ENAMETOOLONG;
        return -1;
    }

    int tail = resolved.n_pre + (resolved.is_script ? 1 : 0) +
               (argc > 0 ? argc - 1 : 0);
    char **loader_argv = (char **)alloca(sizeof(char *) * (size_t)(tail + 5));
    char **loader_envp = (char **)alloca(sizeof(char *) * (size_t)(envc + 5));
    if (!loader_argv || !loader_envp) {
        errno = ENOMEM;
        return -1;
    }
    int li = 0;
    loader_argv[li++] = st.loader_bin;
    loader_argv[li++] = (char *)ARCHBOX_REEXEC_MARKER;
    /* Guest argv[0] verbatim ("" when argc==0: documented edge). */
    loader_argv[li++] = argc > 0 ? argv[0] : (char *)"";
    loader_argv[li++] = (char *)ARCHBOX_GUEST_SEP;
    for (int i = 0; i < resolved.n_pre; i++) {
        loader_argv[li++] = resolved.pre_argv[i];
    }
    if (resolved.is_script) {
        loader_argv[li++] = resolved.script_host;
    }
    for (int i = 1; i < argc; i++) {
        loader_argv[li++] = argv[i];
    }
    loader_argv[li] = NULL;

    /* Env: ARCHBOX_STATE FIRST (phase2 finds it without scanning,
     * and guest-supplied duplicates are dropped), then the forced
     * IDS/ROOT snapshots, then the guest env verbatim. */
    int ei = 0;
    loader_envp[ei++] = state_entry;
    loader_envp[ei++] = ids_entry;
    loader_envp[ei++] = root_entry;
    for (int i = 0; i < envc; i++) {
        const char *e = envp[i];
        if (has_prefix(e, ARCHBOX_STATE_PREFIX) ||
            has_prefix(e, ARCHBOX_IDS_PREFIX) ||
            has_prefix(e, ARCHBOX_ROOT_PREFIX)) {
            continue;
        }
        loader_envp[ei++] = (char *)e;
    }
    loader_envp[ei] = NULL;

    /* Signal mask across the re-exec: the kernel preserves the mask
     * across execve, but our handler runs with SIGSYS (and sa_mask)
     * blocked. Restore the guest's pre-trap mask -- from the trapped
     * ucontext when the hook supplied it, else the current mask --
     * with the SIGSYS bit stripped, so the new image starts with
     * exactly the guest's intended mask minus SIGSYS. Other caught
     * handlers reset to SIG_DFL by the kernel execve, as POSIX
     * requires; SIG_IGN dispositions survive and phase2 snapshots
     * them for the mapper. */
    uint64_t want_mask;
    if (st.saved_sigmask_valid) {
        want_mask = st.saved_sigmask;
    } else if (arch_reexec_query_sigmask(&want_mask) != 0) {
        want_mask = 0;
    }
    uint64_t cleaned = arch_execve_sanitize_sigmask(want_mask);
    int mask_changed = (cleaned != want_mask);
    uint64_t previous = want_mask;
    if (arch_reexec_set_sigmask(cleaned) != 0 && !st.saved_sigmask_valid) {
        /* Query-path failure is non-fatal: the kernel preserves the
         * current mask, and phase2 strips SIGSYS again. The
         * saved-mask path failing is likewise tolerated here. */
        mask_changed = 0;
    } else {
        mask_changed = 1;
    }

    long r = arch_loader_raw_execve(st.loader_bin, loader_argv, loader_envp);
    int e = (r < 0) ? (int)-r : EIO;
    if (mask_changed) {
        (void)arch_reexec_set_sigmask(previous);
    }
    errno = e;
    return -1;
#endif
}

int arch_guest_execve_reenter(const arch_guest_exec_state_t *st,
                              const char *guest_path,
                              char *const argv[], char *const envp[]) {
    return reenter_core(st, AT_FDCWD, guest_path, argv, envp, 0, 0);
}

int arch_guest_execveat_reenter(const arch_guest_exec_state_t *st,
                                int dirfd, const char *guest_path,
                                char *const argv[], char *const envp[],
                                int flags) {
    return reenter_core(st, dirfd, guest_path, argv, envp, flags, 1);
}
