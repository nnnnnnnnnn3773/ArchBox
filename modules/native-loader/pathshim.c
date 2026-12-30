#define _GNU_SOURCE 1

#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <unistd.h>

#include "trap.h"

/*
 * libarchshim: LD_PRELOAD-style interposer for a guest process.
 *
 * Rewrites absolute paths under /etc, /usr, /var, /home, /tmp to
 * $ARCHBOX_ROOT/etc, ... for open/openat/stat/access, resolving the real
 * functions with dlsym(RTLD_NEXT, ...). Relative paths pass through.
 *
 * Exempt (never rewritten), checked before the prefix list:
 *   - paths starting with ARCHBOX_EXEMPT_PREFIX (colon-separated list;
 *     e.g. the host Wayland socket dir ".../.wayland-rt" or a literal
 *     "/tmp/.wayland-rt" that must reach the host socket untouched);
 *   - ARCHBOX_ROOT itself and everything under it.
 *
 * Known gaps (TODO, deliberately out of this minimal skeleton):
 * statx, fstatat and other dirfd variants, openat2, execve (nested guest
 * exec still uses the host PT_INTERP path), dlopen()d guest plugins.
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

static open_fn real_open_p;
static openat_fn real_openat_p;
static stat_fn real_stat_p;
static access_fn real_access_p;

static pthread_once_t g_resolve_once = PTHREAD_ONCE_INIT;

static void resolve_real_symbols(void) {
    real_open_p = (open_fn)dlsym(RTLD_NEXT, "open");
    real_openat_p = (openat_fn)dlsym(RTLD_NEXT, "openat");
    real_stat_p = (stat_fn)dlsym(RTLD_NEXT, "stat");
    real_access_p = (access_fn)dlsym(RTLD_NEXT, "access");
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

/* Call through `real`, then free the rewritten path keeping errno. */
#define CALL_REAL(real, rewritten, expr)        \
    do {                                        \
        int rc_ = (expr);                       \
        int e_ = errno;                         \
        free(rewritten);                        \
        errno = e_;                             \
        return rc_;                             \
    } while (0)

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
    CALL_REAL(real_openat_p, rewritten, real_openat_p(dirfd, use, flags, mode));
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
    CALL_REAL(real_open_p, rewritten, real_open_p(use, flags, mode));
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
    CALL_REAL(real_stat_p, rewritten, real_stat_p(use, buf));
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
    CALL_REAL(real_access_p, rewritten, real_access_p(use, mode));
}

#undef CALL_REAL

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
