#define _GNU_SOURCE 1

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <sys/stat.h>
#include <unistd.h>

#ifndef PATH_MAX
#define PATH_MAX 4096
#endif
#ifndef AT_SYMLINK_NOFOLLOW
#define AT_SYMLINK_NOFOLLOW 0x100
#endif
#ifndef AT_SYMLINK_FOLLOW
#define AT_SYMLINK_FOLLOW 0x400
#endif
#ifndef AT_EMPTY_PATH
#define AT_EMPTY_PATH 0x1000
#endif

#include "trap.h"

/*
 * libarchshim: LD_PRELOAD-style interposer for a guest process.
 *
 * Rewrites absolute paths under /etc, /usr, /var, /home, /tmp to
 * $ARCHBOX_ROOT/etc, ... for open/openat/stat/lstat/fstatat/access
 * (plus link/linkat resolution, Tier-1), resolving the real
 * functions with dlsym(RTLD_NEXT, ...). Relative paths pass through
 * to the kernel (dirfd-relative forms are kept; see linkat).
 *
 * Exempt (never rewritten), checked before the prefix list:
 *   - paths starting with ARCHBOX_EXEMPT_PREFIX (colon-separated list;
 *     e.g. the host Wayland socket dir ".../.wayland-rt" or a literal
 *     "/tmp/.wayland-rt" that must reach the host socket untouched);
 *   - ARCHBOX_ROOT itself and everything under it.
 *
 * Tier-1 additions:
 *   - link/linkat copy-fallback: Android forbids hard links for apps,
 *     so a symlink source is recreated as a symlink at the destination
 *     and a regular-file source is copied (bytes + mode + atime/mtime
 *     via utimensat) instead of linked. See linkat() below.
 *   - /proc+/sys stand-in retry: when an absolute /proc/... or
 *     /sys/... open/openat/stat/lstat/fstatat/access fails ENOENT or
 *     EACCES on the host, retry once under
 *     $ARCHBOX_ROOT/usr/lib/archbox-standin + guest path (pure helper
 *     arch_trap_standin_path() in trap.c). This lives here, not in the
 *     trap handler, because Tier-0 trap.c traps no path syscalls and
 *     does no path translation (see trap_tier1.c patch-notes).
 *
 * Known gaps (TODO, deliberately out of scope):
 * statx, faccessat, openat2, execve (nested guest exec still uses the
 * host PT_INTERP path), dlopen()d guest plugins, xattr/ACL copying and
 * sparse-file preservation in the linkat copy fallback.
 *
 * Its constructor also reinstalls the trap.c seccomp filter + SIGSYS
 * handler: signal handlers reset on execve, so the loader's pre-exec
 * install in libarchloader does not survive into the guest (trap.h).
 * The trap is only installed when ARCHBOX_ROOT is set, i.e. only inside
 * a guest started by the loader, never in the host app process.
 */

typedef int (*open_fn)(const char *path, int flags, ...);
typedef int (*openat_fn)(int dirfd, const char *path, int flags, ...);
typedef int (*stat_fn)(const char *path, struct stat *buf);
typedef int (*access_fn)(const char *path, int mode);
typedef int (*fstatat_fn)(int dirfd, const char *path, struct stat *buf,
                          int flags);
typedef int (*linkat_fn)(int olddirfd, const char *oldpath, int newdirfd,
                         const char *newpath, int flags);
typedef int (*symlinkat_fn)(const char *target, int newdirfd,
                            const char *linkpath);
typedef ssize_t (*readlinkat_fn)(int dirfd, const char *path, char *buf,
                                 size_t bufsiz);
typedef int (*utimensat_fn)(int dirfd, const char *path,
                            const struct timespec times[2], int flags);
typedef int (*unlinkat_fn)(int dirfd, const char *path, int flags);

static open_fn real_open_p;
static openat_fn real_openat_p;
static stat_fn real_stat_p;
static access_fn real_access_p;
static fstatat_fn real_fstatat_p;
static stat_fn real_lstat_p;
static linkat_fn real_linkat_p;
static symlinkat_fn real_symlinkat_p;
static readlinkat_fn real_readlinkat_p;
static utimensat_fn real_utimensat_p;
static unlinkat_fn real_unlinkat_p;

static pthread_once_t g_resolve_once = PTHREAD_ONCE_INIT;

static void resolve_real_symbols(void) {
    real_open_p = (open_fn)dlsym(RTLD_NEXT, "open");
    real_openat_p = (openat_fn)dlsym(RTLD_NEXT, "openat");
    real_stat_p = (stat_fn)dlsym(RTLD_NEXT, "stat");
    real_access_p = (access_fn)dlsym(RTLD_NEXT, "access");
    real_fstatat_p = (fstatat_fn)dlsym(RTLD_NEXT, "fstatat");
    real_lstat_p = (stat_fn)dlsym(RTLD_NEXT, "lstat");
    real_linkat_p = (linkat_fn)dlsym(RTLD_NEXT, "linkat");
    real_symlinkat_p = (symlinkat_fn)dlsym(RTLD_NEXT, "symlinkat");
    real_readlinkat_p = (readlinkat_fn)dlsym(RTLD_NEXT, "readlinkat");
    real_utimensat_p = (utimensat_fn)dlsym(RTLD_NEXT, "utimensat");
    real_unlinkat_p = (unlinkat_fn)dlsym(RTLD_NEXT, "unlinkat");
}

static void resolve_once(void) {
    (void)pthread_once(&g_resolve_once, resolve_real_symbols);
}

/* Does `path` start with `prefix` at a path boundary? */
static int has_prefix_at_boundary(const char *path, const char *prefix,
                                  size_t plen) {
    if (plen == 0 || strncmp(path, prefix, plen) != 0) {
        return 0;
    }
    char c = path[plen];
    return c == '\0' || c == '/' || prefix[plen - 1] == '/';
}

static int is_exempt(const char *path, const char *root_norm, size_t root_len) {
    /* Rootfs itself: already a host path, rewriting would double it. */
    if (has_prefix_at_boundary(path, root_norm, root_len)) {
        return 1;
    }
    /* Caller exemptions: colon-separated ARCHBOX_EXEMPT_PREFIX list. */
    const char *list = getenv("ARCHBOX_EXEMPT_PREFIX");
    if (list) {
        const char *p = list;
        while (*p) {
            const char *colon = strchr(p, ':');
            size_t len = colon ? (size_t)(colon - p) : strlen(p);
            while (len > 1 && p[len - 1] == '/') {
                len--;
            }
            if (len > 0 && has_prefix_at_boundary(path, p, len)) {
                return 1;
            }
            if (!colon) {
                break;
            }
            p = colon + 1;
        }
    }
    return 0;
}

/*
 * Returns a malloc'd rewritten path, or NULL to use `path` unchanged.
 * Caller frees. NULL also covers OOM: fall back to the original path
 * rather than failing the guest syscall outright.
 */
static char *rewrite_path(const char *path) {
    const char *root = getenv("ARCHBOX_ROOT");
    if (!path || path[0] != '/' || !root || !*root) {
        return NULL;
    }

    /* Normalised root length (no trailing '/' unless root is "/"). */
    size_t root_len = strlen(root);
    while (root_len > 1 && root[root_len - 1] == '/') {
        root_len--;
    }

    if (is_exempt(path, root, root_len)) {
        return NULL;
    }

    static const char *const prefixes[] = {
        "/etc", "/usr", "/var", "/home", "/tmp", NULL,
    };
    int matched = 0;
    for (size_t i = 0; prefixes[i]; i++) {
        if (has_prefix_at_boundary(path, prefixes[i], strlen(prefixes[i]))) {
            matched = 1;
            break;
        }
    }
    if (!matched) {
        return NULL;
    }

    size_t copy_len = (root_len == 1 && root[0] == '/') ? 0 : root_len;
    char *out = malloc(copy_len + strlen(path) + 1);
    if (!out) {
        return NULL;
    }
    memcpy(out, root, copy_len);
    strcpy(out + copy_len, path);
    return out;
}

/* ------------------------------------------------------------------ */
/* Tier-1 helpers (normal context: getenv/malloc/readlink allowed).   */
/* ------------------------------------------------------------------ */

/* Build "<root>/usr/lib/archbox-standin<guest_path>" via the pure    */
/* trap.c helper. Returns 0 on success, -1 when not eligible.        */
static int make_standin_path(const char *guest_path, char *out,
                             size_t out_cap) {
    const char *root = getenv("ARCHBOX_ROOT");
    if (!root || !*root) {
        return -1;
    }
    return arch_trap_standin_path(root, guest_path, out, out_cap);
}

/*
 * Stand-in retry gate: absolute guest /proc|/sys path, host failed
 * with ENOENT/EACCES, path not exempt (host paths the caller marked
 * ARCHBOX_EXEMPT_PREFIX must never silently fall back to a guest
 * stand-in), ARCHBOX_ROOT set, and the stand-in path fits.
 */
static int standin_retry_wanted(const char *guest_path, int err) {
    if (err != ENOENT && err != EACCES) {
        return 0;
    }
    if (!guest_path || guest_path[0] != '/') {
        return 0;
    }
    const char *root = getenv("ARCHBOX_ROOT");
    if (!root || !*root) {
        return 0;
    }
    size_t root_len = strlen(root);
    while (root_len > 1 && root[root_len - 1] == '/') {
        root_len--;
    }
    if (is_exempt(guest_path, root, root_len)) {
        return 0;
    }
    char scratch[PATH_MAX];
    return arch_trap_standin_path(root, guest_path, scratch,
                                  sizeof(scratch)) == 0;
}

/*
 * Materialise a dirfd-relative path to an absolute HOST path by
 * readlink("/proc/self/fd/<dirfd>") ("/proc/self/cwd" for AT_FDCWD)
 * and joining. Returns a malloc'd string or NULL to keep the
 * dirfd+relative form for the kernel.
 *
 * Limits (why failure falls back to the dirfd form, never an error):
 * fd is a socket/pipe/memfd/anon fd (readlink target is not a plain
 * absolute path); the directory is deleted ("... (deleted)" suffix:
 * the dirfd is still usable, a materialised path would be stale and
 * would ENOENT); the fd was closed/reused between readlink and the
 * following syscall (a narrow race all /proc/self/fd resolution has);
 * the joined path exceeds PATH_MAX. "." / ".." components in
 * `relpath` are NOT lexically collapsed -- the kernel resolves the
 * joined string, which gives the same answer without a normaliser.
 * readlink() here is the plain libc call (not interposed by us).
 */
static char *resolve_dirfd_abs(int dirfd, const char *relpath) {
    char linkpath[64];
    if (dirfd == AT_FDCWD) {
        snprintf(linkpath, sizeof(linkpath), "/proc/self/cwd");
    } else {
        snprintf(linkpath, sizeof(linkpath), "/proc/self/fd/%d", dirfd);
    }
    char buf[PATH_MAX];
    ssize_t n = readlink(linkpath, buf, sizeof(buf) - 1);
    if (n < 0) {
        return NULL;
    }
    buf[n] = '\0';
    static const char kDeleted[] = " (deleted)";
    size_t blen = (size_t)n;
    size_t dlen = sizeof(kDeleted) - 1;
    if (blen > dlen && strcmp(buf + blen - dlen, kDeleted) == 0) {
        return NULL;
    }
    if (buf[0] != '/') {
        return NULL;
    }
    size_t need = (blen == 1) ? (1 + strlen(relpath) + 1)
                              : (blen + 1 + strlen(relpath) + 1);
    char *out = malloc(need);
    if (!out) {
        return NULL;
    }
    if (blen == 1) { /* dir is "/" */
        out[0] = '/';
        strcpy(out + 1, relpath);
    } else {
        memcpy(out, buf, blen);
        out[blen] = '/';
        strcpy(out + blen + 1, relpath);
    }
    return out;
}

/* One side of linkat after resolution: either the original
 * (dirfd, path) pair untouched, or an owned rewritten absolute path
 * with AT_FDCWD. */
struct link_side {
    int dirfd;
    const char *path;
    char *owned;
};

static void resolve_link_side(int dirfd, const char *path,
                              struct link_side *side) {
    side->dirfd = dirfd;
    side->path = path;
    side->owned = NULL;
    if (!path || path[0] == '\0') {
        return; /* empty path: kernel answers (ENOENT / AT_EMPTY_PATH) */
    }
    if (path[0] == '/') {
        char *rw = rewrite_path(path);
        if (rw) {
            side->dirfd = AT_FDCWD;
            side->path = rw;
            side->owned = rw;
        }
        return;
    }
    /* Relative: try to materialise via /proc/self/fd/<dirfd> (or
     * /proc/self/cwd for AT_FDCWD) and run the result through the
     * existing rewriter. This only changes the form when the
     * materialised path is a guest-prefix path outside the root
     * (e.g. dirfd == an fd on host "/", relative "etc/x"); a dirfd
     * already inside $ARCHBOX_ROOT or a genuine host dir rewrites to
     * NULL (exempt) and the race-free dirfd+relative form is kept. */
    char *abs_path = resolve_dirfd_abs(dirfd, path);
    if (!abs_path) {
        return;
    }
    char *rw = rewrite_path(abs_path);
    free(abs_path);
    if (rw) {
        side->dirfd = AT_FDCWD;
        side->path = rw;
        side->owned = rw;
    }
}

/*
 * Copy a regular file instead of hard-linking it. Bytes, permission
 * bits (fchmod after create, since open's mode is umask-masked) and
 * atime/mtime (utimensat; captured by the caller BEFORE the source
 * is opened, so our own read does not leak into the copy) are
 * preserved. Hard-link identity is NOT: the destination is a fresh
 * inode with nlink==1, no shared writes with the source, and no
 * xattrs/ACLs/ownership (an app cannot chown anyway). Sparse layout
 * collapses to dense. On any failure the partial destination is
 * unlinkat()ed so a failed copy leaves nothing, like a failed link.
 * read/write/close/fchmod are plain libc calls (not interposed).
 */
static int copy_regular_file(const struct link_side *src, int follow,
                             const struct link_side *dst,
                             const struct stat *src_st) {
    int oflags = O_RDONLY | O_CLOEXEC;
    if (!follow) {
        oflags |= O_NOFOLLOW; /* lstat->open TOCTOU: never follow a swap */
    }
    int sfd = real_openat_p(src->dirfd, src->path, oflags, 0);
    if (sfd < 0) {
        return -1;
    }
    mode_t perm = src_st->st_mode & 07777;
    int dfd = real_openat_p(dst->dirfd, dst->path,
                            O_WRONLY | O_CREAT | O_EXCL | O_CLOEXEC, perm);
    if (dfd < 0) {
        int e = errno;
        close(sfd);
        errno = e;
        return -1;
    }
    char buf[8192];
    int saved = 0;
    for (;;) {
        ssize_t r = read(sfd, buf, sizeof(buf));
        if (r < 0) {
            if (errno == EINTR) {
                continue;
            }
            saved = errno;
            break;
        }
        if (r == 0) {
            break;
        }
        ssize_t off = 0;
        while (off < r) {
            ssize_t w = write(dfd, buf + off, (size_t)(r - off));
            if (w < 0) {
                if (errno == EINTR) {
                    continue;
                }
                saved = errno;
                break;
            }
            off += w;
        }
        if (saved) {
            break;
        }
    }
    if (!saved) {
        /* Best-effort mode/times fixups: a failure (e.g. setid bits
         * the host fs strips) must not fail an otherwise good copy. */
        (void)fchmod(dfd, perm);
        struct timespec times[2];
        times[0] = src_st->st_atim;
        times[1] = src_st->st_mtim;
        (void)real_utimensat_p(dst->dirfd, dst->path, times, 0);
    }
    (void)close(sfd);
    if (close(dfd) != 0 && !saved) {
        saved = errno;
    }
    if (saved) {
        (void)real_unlinkat_p(dst->dirfd, dst->path, 0);
        errno = saved;
        return -1;
    }
    return 0;
}

/*
 * Recreate a symlink at the destination with the source's exact
 * target string (readlinkat -> symlinkat), plus best-effort
 * lutimes via utimensat(AT_SYMLINK_NOFOLLOW). The target is copied
 * verbatim: a relative target keeps working relative to the new
 * location only if the guest layout mirrors; an absolute guest
 * target ("/usr/lib/...") is stored as-is and the host kernel --
 * not this shim -- resolves it later, so it will miss the rootfs.
 * Translating symlink targets is out of scope (see README risks).
 */
static int recreate_symlink(const struct link_side *src,
                            const struct link_side *dst,
                            const struct stat *src_st) {
    char target[PATH_MAX];
    ssize_t n = real_readlinkat_p(src->dirfd, src->path, target,
                                  sizeof(target));
    if (n < 0) {
        return -1;
    }
    if ((size_t)n >= sizeof(target)) {
        errno = ENAMETOOLONG;
        return -1;
    }
    target[n] = '\0';
    if (real_symlinkat_p(target, dst->dirfd, dst->path) != 0) {
        return -1;
    }
    struct timespec times[2];
    times[0] = src_st->st_atim;
    times[1] = src_st->st_mtim;
    (void)real_utimensat_p(dst->dirfd, dst->path, times,
                           AT_SYMLINK_NOFOLLOW);
    return 0;
}

/*
 * Stand-in retry shape (all path interposers below): run the real
 * call on the (possibly rewritten) path; on ENOENT/EACCES for an
 * absolute /proc|/sys guest path, retry once under the stand-in
 * tree. If the retry also fails, the ORIGINAL errno is restored --
 * the stand-in is a fallback, and a missing stand-in file must not
 * mask the host's EACCES. Note host /proc entries that exist and
 * are readable (e.g. /proc/version on Android) still win on the
 * first try and shadow any stand-in; see README risks.
 */

int openat(int dirfd, const char *pathname, int flags, ...) {
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    if (!pathname) {
        errno = EFAULT;
        return -1;
    }
    resolve_once();
    if (!real_openat_p) {
        errno = ENOSYS;
        return -1;
    }
    char *rewritten = NULL;
    const char *use = pathname;
    if (dirfd == AT_FDCWD || pathname[0] == '/') {
        rewritten = rewrite_path(pathname);
        if (rewritten) {
            use = rewritten;
        }
    }
    int fd = real_openat_p(dirfd, use, flags, mode);
    if (fd < 0) {
        int first_err = errno;
        if (standin_retry_wanted(pathname, first_err)) {
            char standin[PATH_MAX];
            if (make_standin_path(pathname, standin, sizeof(standin)) == 0) {
                int fd2 = real_openat_p(AT_FDCWD, standin, flags, mode);
                if (fd2 >= 0) {
                    free(rewritten);
                    return fd2;
                }
            }
        }
        free(rewritten);
        errno = first_err;
        return -1;
    }
    free(rewritten);
    return fd;
}

int open(const char *pathname, int flags, ...) {
    mode_t mode = 0;
    if (flags & (O_CREAT | O_TMPFILE)) {
        va_list ap;
        va_start(ap, flags);
        mode = (mode_t)va_arg(ap, int);
        va_end(ap);
    }
    if (!pathname) {
        errno = EFAULT;
        return -1;
    }
    resolve_once();
    if (!real_open_p) {
        errno = ENOSYS;
        return -1;
    }
    char *rewritten = rewrite_path(pathname);
    const char *use = rewritten ? rewritten : pathname;
    int fd = real_open_p(use, flags, mode);
    if (fd < 0) {
        int first_err = errno;
        if (standin_retry_wanted(pathname, first_err)) {
            char standin[PATH_MAX];
            if (make_standin_path(pathname, standin, sizeof(standin)) == 0) {
                int fd2 = real_open_p(standin, flags, mode);
                if (fd2 >= 0) {
                    free(rewritten);
                    return fd2;
                }
            }
        }
        free(rewritten);
        errno = first_err;
        return -1;
    }
    free(rewritten);
    return fd;
}

int stat(const char *pathname, struct stat *buf) {
    if (!pathname || !buf) {
        errno = EFAULT;
        return -1;
    }
    resolve_once();
    if (!real_stat_p) {
        errno = ENOSYS;
        return -1;
    }
    char *rewritten = rewrite_path(pathname);
    const char *use = rewritten ? rewritten : pathname;
    int rc = real_stat_p(use, buf);
    if (rc != 0) {
        int first_err = errno;
        if (standin_retry_wanted(pathname, first_err)) {
            char standin[PATH_MAX];
            if (make_standin_path(pathname, standin, sizeof(standin)) == 0 &&
                real_stat_p(standin, buf) == 0) {
                free(rewritten);
                return 0;
            }
        }
        free(rewritten);
        errno = first_err;
        return -1;
    }
    free(rewritten);
    return 0;
}

int lstat(const char *pathname, struct stat *buf) {
    if (!pathname || !buf) {
        errno = EFAULT;
        return -1;
    }
    resolve_once();
    if (!real_lstat_p) {
        errno = ENOSYS;
        return -1;
    }
    char *rewritten = rewrite_path(pathname);
    const char *use = rewritten ? rewritten : pathname;
    int rc = real_lstat_p(use, buf);
    if (rc != 0) {
        int first_err = errno;
        if (standin_retry_wanted(pathname, first_err)) {
            char standin[PATH_MAX];
            if (make_standin_path(pathname, standin, sizeof(standin)) == 0 &&
                real_lstat_p(standin, buf) == 0) {
                free(rewritten);
                return 0;
            }
        }
        free(rewritten);
        errno = first_err;
        return -1;
    }
    free(rewritten);
    return 0;
}

int fstatat(int dirfd, const char *pathname, struct stat *buf, int flags) {
    if (!pathname || !buf) {
        errno = EFAULT;
        return -1;
    }
    resolve_once();
    if (!real_fstatat_p) {
        errno = ENOSYS;
        return -1;
    }
    char *rewritten = NULL;
    const char *use = pathname;
    int use_dirfd = dirfd;
    if (dirfd == AT_FDCWD || pathname[0] == '/') {
        rewritten = rewrite_path(pathname);
        if (rewritten) {
            use = rewritten;
            use_dirfd = AT_FDCWD;
        }
    }
    int rc = real_fstatat_p(use_dirfd, use, buf, flags);
    if (rc != 0) {
        int first_err = errno;
        if (standin_retry_wanted(pathname, first_err)) {
            char standin[PATH_MAX];
            if (make_standin_path(pathname, standin, sizeof(standin)) == 0 &&
                real_fstatat_p(AT_FDCWD, standin, buf, flags) == 0) {
                free(rewritten);
                return 0;
            }
        }
        free(rewritten);
        errno = first_err;
        return -1;
    }
    free(rewritten);
    return 0;
}

int access(const char *pathname, int mode) {
    if (!pathname) {
        errno = EFAULT;
        return -1;
    }
    resolve_once();
    if (!real_access_p) {
        errno = ENOSYS;
        return -1;
    }
    char *rewritten = rewrite_path(pathname);
    const char *use = rewritten ? rewritten : pathname;
    int rc = real_access_p(use, mode);
    if (rc != 0) {
        int first_err = errno;
        if (standin_retry_wanted(pathname, first_err)) {
            char standin[PATH_MAX];
            if (make_standin_path(pathname, standin, sizeof(standin)) == 0 &&
                real_access_p(standin, mode) == 0) {
                free(rewritten);
                return 0;
            }
        }
        free(rewritten);
        errno = first_err;
        return -1;
    }
    free(rewritten);
    return 0;
}

/*
 * linkat copy-fallback (Tier-1).
 *
 * Android's app seccomp/SELinux policy forbids link()/linkat() for
 * untrusted apps, so a real hard link is never attempted for the
 * file types guests actually link:
 *   - symlink source (without AT_SYMLINK_FOLLOW): recreate the
 *     symlink at the destination with the same target;
 *   - regular-file source (or symlink source WITH
 *     AT_SYMLINK_FOLLOW whose target is regular): copy bytes +
 *     mode + atime/mtime (utimensat) into a fresh O_EXCL file.
 * Anything else (directory, fifo, device, socket) is passed to the
 * real linkat with the resolved sides, so kernel answers (EPERM
 * for dirs and, on Android, everything else) propagate faithfully.
 * Unknown flag bits are -EINVAL like the kernel; AT_EMPTY_PATH
 * (fd-itself form) passes through unresolved, documented limit.
 * Error semantics match linkat otherwise: missing source ENOENT
 * from the fstatat probe, existing destination EEXIST from
 * O_EXCL/symlinkat, dangling symlink without FOLLOW links fine,
 * with FOLLOW fails ENOENT from the follow probe.
 */
int linkat(int olddirfd, const char *oldpath, int newdirfd,
           const char *newpath, int flags) {
    if (!oldpath || !newpath) {
        errno = EFAULT;
        return -1;
    }
    resolve_once();
    if (!real_linkat_p || !real_fstatat_p) {
        errno = ENOSYS;
        return -1;
    }
    if (flags & AT_EMPTY_PATH) {
        return real_linkat_p(olddirfd, oldpath, newdirfd, newpath, flags);
    }
    if (flags & ~(unsigned int)AT_SYMLINK_FOLLOW) {
        errno = EINVAL;
        return -1;
    }
    struct link_side src;
    struct link_side dst;
    resolve_link_side(olddirfd, oldpath, &src);
    resolve_link_side(newdirfd, newpath, &dst);

    int follow = (flags & AT_SYMLINK_FOLLOW) != 0;
    int rc = -1;
    int saved = 0;
    struct stat lst;
    if (real_fstatat_p(src.dirfd, src.path, &lst,
                       AT_SYMLINK_NOFOLLOW) != 0) {
        saved = errno;
        goto out;
    }
    {
        int is_link = S_ISLNK(lst.st_mode);
        struct stat effective = lst;
        if (is_link && follow &&
            real_fstatat_p(src.dirfd, src.path, &effective, 0) != 0) {
            saved = errno; /* dangling symlink + FOLLOW: ENOENT */
            goto out;
        }
        if (is_link && !follow) {
            if (!real_readlinkat_p || !real_symlinkat_p) {
                errno = ENOSYS;
                saved = errno;
                goto out;
            }
            if (recreate_symlink(&src, &dst, &lst) != 0) {
                saved = errno;
                goto out;
            }
            rc = 0;
        } else if (S_ISREG(effective.st_mode)) {
            if (!real_openat_p || !real_utimensat_p || !real_unlinkat_p) {
                errno = ENOSYS;
                saved = errno;
                goto out;
            }
            if (copy_regular_file(&src, follow, &dst, &effective) != 0) {
                saved = errno;
                goto out;
            }
            rc = 0;
        } else {
            if (real_linkat_p(src.dirfd, src.path, dst.dirfd, dst.path,
                              flags) != 0) {
                saved = errno;
                goto out;
            }
            rc = 0;
        }
    }
out:
    free(src.owned);
    free(dst.owned);
    if (rc != 0) {
        errno = saved ? saved : EIO;
    }
    return rc;
}

int link(const char *oldpath, const char *newpath) {
    if (!oldpath || !newpath) {
        errno = EFAULT;
        return -1;
    }
    return linkat(AT_FDCWD, oldpath, AT_FDCWD, newpath, 0);
}

__attribute__((constructor)) static void archshim_init(void) {
    const char *root = getenv("ARCHBOX_ROOT");
    if (!root || !*root) {
        return; /* not a guest process: stay a pure path rewriter */
    }
    resolve_once();

    int log_fd = STDERR_FILENO;
    const char *v = getenv("ARCHBOX_TRAP_LOG_FD");
    if (v && *v) {
        char *end = NULL;
        long n = strtol(v, &end, 10);
        if (end != v && *end == '\0' && n >= 0 && n <= 65535) {
            log_fd = (int)n;
        }
    }
    (void)arch_trap_install(log_fd);
}
