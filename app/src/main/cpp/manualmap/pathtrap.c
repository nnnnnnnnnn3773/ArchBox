/*
 * pathtrap.c -- syscall-level guest->host path translation for the
 * manual-map handler. See pathtrap.h for the contract and README.md
 * for the rule table. Pure string code: strlen/memcpy only, no
 * malloc, no globals, no errno -- safe from a SIGSYS handler.
 *
 * Strategy: copy the guest/host string into the caller's `out`,
 * normalise it in place (collapse "//", "."; pop ".." but never
 * above a caller-supplied minimum length -- the guest "/" for
 * translate, the stand-in prefix for standin-retry, the matched
 * rootfs prefix for dirfd joins), then rewrite the prefix in place
 * with byte-shift helpers. Prefix rewrites therefore need no second
 * buffer and no memmove.
 */

#include "pathtrap.h"

#include <string.h>

/* ------------------------------------------------------------------ */
/* Small pure helpers.                                                */
/* ------------------------------------------------------------------ */

/* Length with trailing '/' trimmed (root "/" keeps length 1). */
static size_t pt_trim_len(const char *s) {
    size_t n = strlen(s);
    while (n > 1 && s[n - 1] == '/') {
        n--;
    }
    return n;
}

static int pt_prefix_eq(const char *s, const char *prefix, size_t plen) {
    size_t i;
    for (i = 0; i < plen; i++) {
        if (s[i] != prefix[i]) {
            return 0;
        }
    }
    return 1;
}

static int pt_streq_len(const char *a, size_t alen, const char *b,
                        size_t blen) {
    return alen == blen && pt_prefix_eq(a, b, alen);
}

/* s[start..start+len) equals the NUL-terminated literal `lit`. */
static int pt_eq_range(const char *s, size_t start, size_t len,
                       const char *lit) {
    size_t ll = strlen(lit);
    if (len != ll) {
        return 0;
    }
    return pt_prefix_eq(s + start, lit, ll);
}

/* Is `prefix[0..plen)` a prefix of path[0..len) at a '/' boundary?
 * Prefix "/" matches every absolute path. */
static int pt_is_under_len(const char *path, size_t len, const char *prefix,
                           size_t plen) {
    if (plen == 0 || len < plen) {
        return 0;
    }
    if (plen == 1 && prefix[0] == '/') {
        return path[0] == '/';
    }
    if (!pt_prefix_eq(path, prefix, plen)) {
        return 0;
    }
    return len == plen || path[plen] == '/';
}

static int pt_is_under(const char *path, size_t len, const char *lit) {
    return pt_is_under_len(path, len, lit, strlen(lit));
}

/* ------------------------------------------------------------------ */
/* Root matching, including the /data/data <-> /data/user/0 alias.    */
/* ------------------------------------------------------------------ */

/* Candidate spelling `from` (e.g. "/data/data") swapped to `to`
 * ("/data/user/0") matches path: return the matched prefix length
 * measured in *path* bytes, or 0. */
static size_t pt_alias_match(const char *path, size_t len, const char *cand,
                             size_t clen, const char *from, size_t flen,
                             const char *to, size_t tlen) {
    size_t alt_len;
    if (clen < flen || !pt_prefix_eq(cand, from, flen)) {
        return 0;
    }
    if (clen != flen && cand[flen] != '/') {
        return 0;
    }
    alt_len = tlen + (clen - flen);
    if (len < alt_len || !pt_prefix_eq(path, to, tlen)) {
        return 0;
    }
    if (!pt_prefix_eq(path + tlen, cand + flen, clen - flen)) {
        return 0;
    }
    return (len == alt_len || path[alt_len] == '/') ? alt_len : 0;
}

static size_t pt_match_one(const char *path, size_t len, const char *cand) {
    static const char kDataData[] = "/data/data";
    static const char kDataUser0[] = "/data/user/0";
    size_t clen;
    size_t m;
    if (!cand || cand[0] != '/') {
        return 0;
    }
    clen = pt_trim_len(cand);
    if (pt_is_under_len(path, len, cand, clen)) {
        return clen;
    }
    m = pt_alias_match(path, len, cand, clen, kDataData,
                       sizeof(kDataData) - 1, kDataUser0,
                       sizeof(kDataUser0) - 1);
    if (m) {
        return m;
    }
    return pt_alias_match(path, len, cand, clen, kDataUser0,
                          sizeof(kDataUser0) - 1, kDataData,
                          sizeof(kDataData) - 1);
}

/* Length of the rootfs/canonical prefix of `path`, or 0 if neither
 * (nor an alias spelling of either) prefixes it at a boundary. */
static size_t pt_root_match_len(const char *path, size_t len,
                                const struct arch_guest_path_cfg *cfg) {
    size_t m;
    if (!cfg) {
        return 0;
    }
    m = pt_match_one(path, len, cfg->rootfs);
    if (m) {
        return m;
    }
    return pt_match_one(path, len, cfg->canonical_root);
}

static size_t pt_cfg_root_len(const struct arch_guest_path_cfg *cfg) {
    if (!cfg || !cfg->rootfs || cfg->rootfs[0] != '/') {
        return 0;
    }
    return pt_trim_len(cfg->rootfs);
}

/* Bytes of rootfs to copy: root "/" contributes nothing (the guest
 * path already starts with '/'). */
static size_t pt_root_part(size_t root_len) {
    return (root_len == 1) ? 0 : root_len;
}

static int pt_is_exempt(const char *path, size_t len, const char *list) {
    const char *p;
    if (!list) {
        return 0;
    }
    p = list;
    while (*p) {
        const char *colon = p;
        size_t seg_len;
        while (*colon && *colon != ':') {
            colon++;
        }
        seg_len = (size_t)(colon - p);
        while (seg_len > 1 && p[seg_len - 1] == '/') {
            seg_len--;
        }
        if (seg_len > 0 && pt_is_under_len(path, len, p, seg_len)) {
            return 1;
        }
        if (!*colon) {
            break;
        }
        p = colon + 1;
    }
    return 0;
}

/* ------------------------------------------------------------------ */
/* Lexical normalisation + in-place prefix surgery.                   */
/* ------------------------------------------------------------------ */

/*
 * Normalise the absolute string in `s` (input length `len`, buffer
 * capacity > len) in place: collapse repeated '/', drop "." and
 * pop ".." components, never popping the result to
 * <= min_len bytes. Output is `s` shortened (w <= r throughout, so
 * the forward component copy never overwrites unread input).
 * Result is "/" when everything pops away. Trailing '/' is dropped
 * (callers re-append it when the original had one).
 */
static void pt_normalize_inplace(char *s, size_t len, size_t min_len,
                                 size_t *out_len) {
    size_t r = 0;
    size_t w = 0;
    if (min_len < 1) {
        min_len = 1;
    }
    s[w++] = '/';
    for (;;) {
        size_t start;
        size_t clen;
        size_t i;
        while (r < len && s[r] == '/') {
            r++;
        }
        if (r >= len) {
            break;
        }
        start = r;
        while (r < len && s[r] != '/') {
            r++;
        }
        clen = r - start;
        if (clen == 1 && s[start] == '.') {
            continue;
        }
        if (clen == 2 && s[start] == '.' && s[start + 1] == '.') {
            if (w > min_len) {
                /* Pop the last component and its preceding '/'. */
                while (w > min_len && s[w - 1] != '/') {
                    w--;
                }
                if (w > min_len) {
                    w--;
                }
            }
            continue; /* excess ".." clips at min_len */
        }
        if (w > 1) {
            s[w++] = '/';
        }
        for (i = 0; i < clen; i++) {
            s[w++] = s[start + i];
        }
    }
    s[w] = '\0';
    *out_len = w;
}

static int pt_copy_in(char *out, size_t cap, const char *src, size_t *len) {
    size_t n = strlen(src);
    if (n + 1 > cap) {
        return ARCH_PT_ENOSPC;
    }
    memcpy(out, src, n + 1);
    *len = n;
    return ARCH_PT_OK;
}

static int pt_append_trailing(char *s, size_t cap, size_t *len) {
    if (*len <= 1) {
        return ARCH_PT_OK;
    }
    if (*len + 2 > cap) {
        return ARCH_PT_ENOSPC;
    }
    s[*len] = '/';
    (*len)++;
    s[*len] = '\0';
    return ARCH_PT_OK;
}

/* Insert `n` bytes at `pos`, shifting the tail right (backwards). */
static int pt_insert_at(char *s, size_t cap, size_t *len, size_t pos,
                        const char *bytes, size_t n) {
    size_t i;
    if (pos > *len) {
        return ARCH_PT_EINVAL;
    }
    if (*len + n + 1 > cap) {
        return ARCH_PT_ENOSPC;
    }
    for (i = *len; i > pos; i--) {
        s[i - 1 + n] = s[i - 1];
    }
    if (n) {
        memcpy(s + pos, bytes, n);
    }
    *len += n;
    s[*len] = '\0';
    return ARCH_PT_OK;
}

/* Replace the first `old_len` bytes with `newp[0..new_len)`. */
static int pt_replace_prefix(char *s, size_t cap, size_t *len,
                             size_t old_len, const char *newp,
                             size_t new_len) {
    size_t suffix_len;
    size_t i;
    if (old_len > *len) {
        return ARCH_PT_EINVAL;
    }
    suffix_len = *len - old_len;
    if (suffix_len + new_len + 1 > cap) {
        return ARCH_PT_ENOSPC;
    }
    if (new_len > old_len) {
        for (i = suffix_len; i > 0; i--) {
            s[new_len + i - 1] = s[old_len + i - 1];
        }
    } else if (new_len < old_len) {
        for (i = 0; i < suffix_len; i++) {
            s[new_len + i] = s[old_len + i];
        }
    }
    if (new_len) {
        memcpy(s, newp, new_len);
    }
    *len = suffix_len + new_len;
    s[*len] = '\0';
    return ARCH_PT_OK;
}

/* ------------------------------------------------------------------ */
/* Rule helpers.                                                      */
/* ------------------------------------------------------------------ */

static int pt_dev_allowlisted(const char *p, size_t len) {
    static const char *const kNames[] = {
        "/dev/null",   "/dev/zero",     "/dev/full",
        "/dev/random", "/dev/urandom",  "/dev/tty",
        "/dev/ptmx",   "/dev/kgsl-3d0", "/dev/ion",
        "/dev/ashmem", NULL,
    };
    size_t i;
    for (i = 0; kNames[i]; i++) {
        if (pt_is_under(p, len, kNames[i])) {
            return 1;
        }
    }
    if (pt_is_under(p, len, "/dev/pts")) { /* /dev/pts[/...] */
        return 1;
    }
    return pt_is_under(p, len, "/dev/dma_heap"); /* dir + children */
}

/*
 * Parse /proc/<self|thread-self|<pid>>/{exe,root...}.
 * On a hit: *is_exe=1 and *old_len=len (exact "/exe"), or *is_exe=0
 * and *old_len covers ".../root" (suffix after it is kept).
 * /proc/1 is deliberately NOT reported here (the /proc/1 persona
 * rule runs first). Returns 1 on hit, 0 otherwise.
 */
static int pt_proc_special(const char *p, size_t len, long own_pid,
                           size_t *old_len, int *is_exe) {
    size_t seg = 6; /* just after "/proc/" */
    size_t end;
    size_t slen;
    const char *rest;
    size_t rlen;
    if (!pt_is_under(p, len, "/proc") || len <= seg) {
        return 0;
    }
    end = seg;
    while (end < len && p[end] != '/') {
        end++;
    }
    slen = end - seg;
    rest = p + end;
    rlen = len - end;
    if (pt_eq_range(p, seg, slen, "self") ||
        pt_eq_range(p, seg, slen, "thread-self")) {
        if (pt_eq_range(rest, 0, rlen, "/exe")) {
            *is_exe = 1;
            *old_len = len;
            return 1;
        }
        if (pt_is_under(rest, rlen, "/root")) {
            *is_exe = 0;
            *old_len = end + 5; /* "/root" */
            return 1;
        }
        return 0;
    }
    /* Numeric pid segment (bounded so the accumulation below cannot
     * overflow a 32-bit long). */
    {
        long v = 0;
        size_t i;
        if (slen == 0 || slen > 10) {
            return 0;
        }
        for (i = 0; i < slen; i++) {
            char c = p[seg + i];
            if (c < '0' || c > '9') {
                return 0;
            }
            if (v > 200000000L) {
                return 0; /* not a plausible pid: generic /proc */
            }
            v = v * 10 + (c - '0');
        }
        if (v == 1) {
            return 0; /* /proc/1 rule owns pid 1 */
        }
        if (own_pid > 0 && v == own_pid &&
            pt_eq_range(rest, 0, rlen, "/exe")) {
            *is_exe = 1;
            *old_len = len;
            return 1;
        }
        if (pt_is_under(rest, rlen, "/root")) {
            *is_exe = 0;
            *old_len = end + 5;
            return 1;
        }
    }
    return 0;
}

static int pt_first_segment_is_guest_dir(const char *p, size_t len) {
    static const char *const kSegs[] = {
        "etc", "usr", "var",  "home", "tmp", "bin",  "lib",
        "lib64", "sbin", "opt", "root", "boot", "run", NULL,
    };
    size_t end = 1;
    size_t i;
    while (end < len && p[end] != '/') {
        end++;
    }
    for (i = 0; kSegs[i]; i++) {
        if (pt_eq_range(p, 1, end - 1, kSegs[i])) {
            return 1;
        }
    }
    return 0;
}

/* ------------------------------------------------------------------ */
/* Public: guest -> host translation.                                 */
/* ------------------------------------------------------------------ */

int arch_guest_translate_path(const char *guest_abs,
                              const struct arch_guest_path_cfg *cfg,
                              char *out, size_t cap) {
    static const char kDevFd[] = "/dev/fd";
    static const char kProcSelfFd[] = "/proc/self/fd";
    static const char kProc1[] = "/proc/1";
    static const char kProc1Suffix[] = "/proc/1";
    static const char kCgroup[] = "/sys/fs/cgroup";
    static const char kCgroupMid[] = "/run/archbox/cgroup";
    static const char kAndroidStorage[] = "/android/storage";
    static const char kStorage[] = "/storage/emulated/0";
    size_t len = 0;
    size_t root_len;
    size_t root_part;
    size_t sp_old = 0;
    int sp_exe = 0;
    int sp_hit;
    int trailing;
    int rc;

    if (!guest_abs || guest_abs[0] != '/' || !out || cap == 0) {
        return ARCH_PT_EINVAL;
    }
    rc = pt_copy_in(out, cap, guest_abs, &len);
    if (rc != ARCH_PT_OK) {
        return rc;
    }
    trailing = (len > 1 && guest_abs[len - 1] == '/');
    pt_normalize_inplace(out, len, 1, &len);
    if (len == 0) { /* cannot happen: normalise yields at least "/" */
        return ARCH_PT_EINVAL;
    }

    root_len = pt_cfg_root_len(cfg);
    root_part = pt_root_part(root_len);
    sp_hit = pt_proc_special(out, len, cfg ? cfg->own_pid : 0, &sp_old,
                             &sp_exe);

    if (pt_is_exempt(out, len, cfg ? cfg->exempt_prefixes : NULL) ||
        pt_root_match_len(out, len, cfg) > 0) {
        /* Already a host path the caller vouched for: passthrough. */
    } else if (pt_is_under(out, len, kDevFd)) {
        rc = pt_replace_prefix(out, cap, &len, sizeof(kDevFd) - 1,
                               kProcSelfFd, sizeof(kProcSelfFd) - 1);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
    } else if (pt_dev_allowlisted(out, len)) {
        /* Host device, shared intentionally: passthrough. */
    } else if (root_len > 0 && pt_is_under(out, len, kProc1)) {
        /* pid 1 persona: the rootfs's own proc/1 stand-in dir.
         * Handler retries the archbox-standin tree on ENOENT/EACCES. */
        rc = pt_replace_prefix(out, cap, &len, sizeof(kProc1) - 1,
                               cfg->rootfs, root_part);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
        rc = pt_insert_at(out, cap, &len, root_part, kProc1Suffix,
                          sizeof(kProc1Suffix) - 1);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
    } else if (sp_hit && sp_exe && cfg && cfg->host_exe &&
               cfg->host_exe[0] == '/') {
        rc = pt_replace_prefix(out, cap, &len, sp_old, cfg->host_exe,
                               pt_trim_len(cfg->host_exe));
        if (rc != ARCH_PT_OK) {
            return rc;
        }
    } else if (sp_hit && !sp_exe && root_len > 0) {
        rc = pt_replace_prefix(out, cap, &len, sp_old, cfg->rootfs,
                               root_part);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
    } else if (root_len > 0 && pt_is_under(out, len, kCgroup)) {
        rc = pt_replace_prefix(out, cap, &len, sizeof(kCgroup) - 1,
                               cfg->rootfs, root_part);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
        rc = pt_insert_at(out, cap, &len, root_part, kCgroupMid,
                          sizeof(kCgroupMid) - 1);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
    } else if (pt_is_under(out, len, kAndroidStorage)) {
        rc = pt_replace_prefix(out, cap, &len,
                               sizeof(kAndroidStorage) - 1, kStorage,
                               sizeof(kStorage) - 1);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
    } else if (root_len > 0 && pt_is_under(out, len, "/dev/shm")) {
        /* POSIX shm (glibc shm_open -> /dev/shm/...) must land in the
         * guest's own /dev/shm inside the rootfs. The generic /dev
         * passthrough below sends it to the Android /dev/shm, which does
         * not exist (wlroots: "Failed to allocate shm file for keymap"). */
        rc = pt_insert_at(out, cap, &len, 0, cfg->rootfs, root_part);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
    } else if (pt_is_under(out, len, "/proc") ||
               pt_is_under(out, len, "/sys")) {
        /* PRIMARY /proc,/sys mapping: host passthrough. Exists on
         * Android and is the live kernel view; stand-in fallback is
         * the handler's ENOENT/EACCES retry (see README). */
    } else if (root_len > 0 && len == 1) {
        /* Guest "/" is the rootfs directory itself. */
        if (root_part > 0) {
            rc = pt_replace_prefix(out, cap, &len, 1, cfg->rootfs,
                                   root_part);
            if (rc != ARCH_PT_OK) {
                return rc;
            }
        }
    } else if (root_len > 0 && pt_first_segment_is_guest_dir(out, len)) {
        rc = pt_insert_at(out, cap, &len, 0, cfg->rootfs, root_part);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
    } else {
        /* Unknown first segment (/data/..., /storage/..., /mnt/...,
         * non-allowlisted /dev/...): fail-open passthrough, parity
         * with pathshim.c. */
    }

    if (trailing) {
        rc = pt_append_trailing(out, cap, &len);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
    }
    return ARCH_PT_OK;
}

int arch_guest_translate_path_root(const char *guest_abs,
                                   const char *rootfs,
                                   const char *canonical_root,
                                   const char *host_exe, long own_pid,
                                   char *out, size_t cap) {
    struct arch_guest_path_cfg cfg;
    cfg.rootfs = rootfs;
    cfg.canonical_root = canonical_root;
    cfg.host_exe = host_exe;
    cfg.own_pid = own_pid;
    cfg.exempt_prefixes = NULL;
    return arch_guest_translate_path(guest_abs, &cfg, out, cap);
}

/* ------------------------------------------------------------------ */
/* Public: host -> guest (un)translation for getcwd/readlink results. */
/* ------------------------------------------------------------------ */

int arch_guest_untranslate_path(const char *host,
                                const struct arch_guest_path_cfg *cfg,
                                char *out, size_t cap) {
    static const char kStorage[] = "/storage/emulated/0";
    static const char kAndroidStorage[] = "/android/storage";
    static const char kSelfExe[] = "/proc/self/exe";
    size_t len = 0;
    size_t match;
    int trailing;
    int rc;

    if (!host || host[0] != '/' || !out || cap == 0) {
        return ARCH_PT_EINVAL;
    }
    rc = pt_copy_in(out, cap, host, &len);
    if (rc != ARCH_PT_OK) {
        return rc;
    }
    trailing = (len > 1 && host[len - 1] == '/');
    pt_normalize_inplace(out, len, 1, &len);

    if (cfg && cfg->host_exe && cfg->host_exe[0] == '/' &&
        pt_streq_len(out, len, cfg->host_exe,
                     pt_trim_len(cfg->host_exe))) {
        rc = pt_replace_prefix(out, cap, &len, len, kSelfExe,
                               sizeof(kSelfExe) - 1);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
    } else if ((match = pt_root_match_len(out, len, cfg)) > 0) {
        rc = pt_replace_prefix(out, cap, &len, match, "/", 0);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
        if (len == 0) {
            out[0] = '/';
            out[1] = '\0';
            len = 1;
        }
    } else if (pt_is_under(out, len, kStorage)) {
        rc = pt_replace_prefix(out, cap, &len, sizeof(kStorage) - 1,
                               kAndroidStorage,
                               sizeof(kAndroidStorage) - 1);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
    }
    /* else: host path outside every mapping -- passthrough. */

    if (trailing) {
        rc = pt_append_trailing(out, cap, &len);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
    }
    return ARCH_PT_OK;
}

/* ------------------------------------------------------------------ */
/* Public: stand-in retry.                                            */
/* ------------------------------------------------------------------ */

int arch_guest_standin_retry_path(const char *rootfs,
                                  const char *guest_path, char *out,
                                  size_t cap) {
    static const char kMid[] = "/usr/lib/archbox-standin";
    size_t glen;
    size_t root_len;
    size_t root_part;
    size_t prefix_len;
    size_t total;
    size_t len;

    if (!rootfs || rootfs[0] != '/' || !guest_path || guest_path[0] != '/' ||
        !out || cap == 0) {
        return ARCH_PT_EINVAL;
    }
    glen = strlen(guest_path);
    if (!pt_is_under(guest_path, glen, "/proc") &&
        !pt_is_under(guest_path, glen, "/sys")) {
        return ARCH_PT_EINVAL;
    }
    root_len = pt_trim_len(rootfs);
    root_part = pt_root_part(root_len);
    prefix_len = root_part + (sizeof(kMid) - 1);
    total = prefix_len + glen;
    if (total + 1 > cap) {
        return ARCH_PT_ENOSPC;
    }
    memcpy(out, rootfs, root_part);
    memcpy(out + root_part, kMid, sizeof(kMid) - 1);
    memcpy(out + prefix_len, guest_path, glen + 1);
    /* Clip any ".." in the guest part at the stand-in prefix so the
     * retry cannot traverse above the rootfs; identical to
     * arch_trap_standin_path() for clean guest paths. */
    pt_normalize_inplace(out, total, prefix_len, &len);
    return ARCH_PT_OK;
}

int arch_guest_standin_retry_wanted(const char *guest_path, long raw_err) {
    size_t len;
    if (raw_err != -ARCH_PT_RAW_ENOENT && raw_err != -ARCH_PT_RAW_EACCES) {
        return 0;
    }
    if (!guest_path || guest_path[0] != '/') {
        return 0;
    }
    len = strlen(guest_path);
    return pt_is_under(guest_path, len, "/proc") ||
           pt_is_under(guest_path, len, "/sys");
}

/* ------------------------------------------------------------------ */
/* Public: dirfd-relative resolution with confinement.                */
/* ------------------------------------------------------------------ */

static int pt_join_normalize_len(const char *abs_dir, const char *rel,
                                 size_t min_len, char *out, size_t cap) {
    size_t dlen;
    size_t rlen;
    size_t sep;
    size_t total;
    size_t len;
    int trailing;
    int rc;

    if (!abs_dir || abs_dir[0] != '/' || !rel || !out || cap == 0) {
        return ARCH_PT_EINVAL;
    }
    dlen = strlen(abs_dir);
    rlen = strlen(rel);
    sep = (dlen > 0 && abs_dir[dlen - 1] == '/') ? 0 : 1;
    total = dlen + sep + rlen;
    if (total + 1 > cap) {
        return ARCH_PT_ENOSPC;
    }
    trailing = (rlen > 0 && rel[rlen - 1] == '/');
    memcpy(out, abs_dir, dlen);
    if (sep) {
        out[dlen] = '/';
    }
    memcpy(out + dlen + sep, rel, rlen + 1);
    pt_normalize_inplace(out, total, min_len, &len);
    if (trailing) {
        rc = pt_append_trailing(out, cap, &len);
        if (rc != ARCH_PT_OK) {
            return rc;
        }
    }
    return ARCH_PT_OK;
}

int arch_path_join_normalize(const char *abs_dir, const char *rel,
                             const char *boundary, char *out,
                             size_t cap) {
    size_t blen = 1;
    if (!abs_dir || abs_dir[0] != '/' || !rel || !out || cap == 0) {
        return ARCH_PT_EINVAL;
    }
    if (boundary) {
        if (boundary[0] != '/' ||
            !pt_is_under_len(abs_dir, strlen(abs_dir), boundary,
                             blen = pt_trim_len(boundary))) {
            return ARCH_PT_EINVAL;
        }
    }
    return pt_join_normalize_len(abs_dir, rel, blen, out, cap);
}

/* Format "/proc/self/fd/<dirfd>" by hand (no printf in handler). */
static int pt_format_dirfd_linkpath(int dirfd, char *out, size_t cap) {
    static const char kPre[] = "/proc/self/fd/";
    static const char kCwd[] = "/proc/self/cwd";
    size_t pos = 0;
    size_t i;
    unsigned int v;
    char tmp[12];
    size_t t = 0;
    if (dirfd == ARCH_PT_AT_FDCWD) {
        size_t n = sizeof(kCwd);
        if (n > cap) {
            return ARCH_PT_ENOSPC;
        }
        memcpy(out, kCwd, n);
        return ARCH_PT_OK;
    }
    if (dirfd < 0) {
        return ARCH_PT_EINVAL;
    }
    for (i = 0; i < sizeof(kPre) - 1; i++) {
        if (pos + 1 >= cap) {
            return ARCH_PT_ENOSPC;
        }
        out[pos++] = kPre[i];
    }
    v = (unsigned int)dirfd;
    if (v == 0) {
        tmp[t++] = '0';
    }
    while (v != 0) {
        tmp[t++] = (char)('0' + (v % 10u));
        v /= 10u;
    }
    while (t > 0 && pos + 1 < cap) {
        out[pos++] = tmp[--t];
    }
    if (t > 0) {
        return ARCH_PT_ENOSPC;
    }
    out[pos] = '\0';
    return ARCH_PT_OK;
}

int arch_path_openat_resolve(int dirfd, const char *guest_path,
                             const struct arch_guest_path_cfg *cfg,
                             arch_path_readlink_fn readlink_fn,
                             void *readlink_ctx, char *out, size_t cap,
                             char *dirbuf, size_t dirbuf_cap) {
    static const char kDeleted[] = " (deleted)";
    char linkpath[32];
    long n;
    size_t len;
    size_t matched;
    size_t flen;
    int rc;

    if (!guest_path || !out || cap == 0) {
        return ARCH_PT_EINVAL;
    }
    if (guest_path[0] == '/') {
        /* Kernel semantics: dirfd is ignored for absolute paths. */
        return arch_guest_translate_path(guest_path, cfg, out, cap);
    }
    if (guest_path[0] == '\0') {
        return ARCH_PT_EINVAL; /* AT_EMPTY_PATH is the caller's call */
    }
    if (!readlink_fn || !dirbuf || dirbuf_cap == 0) {
        return ARCH_PT_EUNRESOLVED;
    }
    rc = pt_format_dirfd_linkpath(dirfd, linkpath, sizeof(linkpath));
    if (rc != ARCH_PT_OK) {
        return ARCH_PT_EUNRESOLVED;
    }
    n = readlink_fn(readlink_ctx, linkpath, dirbuf, dirbuf_cap);
    if (n < 0 || (size_t)n >= dirbuf_cap) {
        return ARCH_PT_EUNRESOLVED; /* failed, or truncated target */
    }
    dirbuf[n] = '\0';
    if (dirbuf[0] != '/') {
        return ARCH_PT_EUNRESOLVED; /* socket:/pipe:/anon fd target */
    }
    len = (size_t)n;
    if (len > sizeof(kDeleted) - 1 &&
        pt_streq_len(dirbuf + len - (sizeof(kDeleted) - 1),
                     sizeof(kDeleted) - 1, kDeleted,
                     sizeof(kDeleted) - 1)) {
        return ARCH_PT_EUNRESOLVED; /* deleted dir: dirfd pin is live */
    }

    /* Confinement boundary: the matched rootfs prefix for guest-space
     * directories, "/" (host space) otherwise. */
    matched = pt_root_match_len(dirbuf, len, cfg);
    rc = pt_join_normalize_len(dirbuf, guest_path, matched ? matched : 1,
                               out, cap);
    if (rc != ARCH_PT_OK) {
        return rc;
    }

    /* One translate pass over the joined host path: idempotent when
     * already under the rootfs, and it gives inherited host-"/" fds
     * the same "/etc/..." -> "<rootfs>/etc/..." treatment the libc
     * shim's resolve_link_side() gives materialised paths. dirbuf is
     * free now; a too-small scratch degrades to the kernel fallback
     * rather than a wrong success. */
    rc = arch_guest_translate_path(out, cfg, dirbuf, dirbuf_cap);
    if (rc != ARCH_PT_OK) {
        return ARCH_PT_EUNRESOLVED;
    }
    flen = strlen(dirbuf);
    if (flen + 1 > cap) {
        return ARCH_PT_ENOSPC;
    }
    memcpy(out, dirbuf, flen + 1);
    return ARCH_PT_OK;
}
