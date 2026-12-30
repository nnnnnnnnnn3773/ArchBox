#define _GNU_SOURCE 1

#include "sysvshm.h"

#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/ipc.h>
#include <sys/mman.h>
#include <sys/shm.h>
#include <sys/stat.h>
#include <time.h>
#include <unistd.h>
#include <sched.h> /* sched_yield: async-signal-safe, index read retry */

#if !defined(IPC_PRIVATE)
#define IPC_PRIVATE 0
#endif
#if !defined(IPC_CREAT)
#define IPC_CREAT 0001000
#endif
#if !defined(IPC_EXCL)
#define IPC_EXCL 0002000
#endif
#if !defined(SHM_RDONLY)
#define SHM_RDONLY 010000
#endif
#if !defined(SHM_RND)
#define SHM_RND 020000
#endif
#if !defined(SHM_REMAP)
#define SHM_REMAP 040000
#endif

/* Normal-context-only cleanup (opendir). Kept out of the handler
 * path: sweep is called from the shim/loader, never from trap.c. */
#include <dirent.h>
#include <limits.h>

/* ------------------------------------------------------------------ */
/* State. g_root is written once by arch_sysv_install() (normal       */
/* context) BEFORE the seccomp filter exists, then read-only from     */
/* handler context. g_installed is published last, mirroring          */
/* trap.c's "filter lands, then flag" ordering in reverse.            */
/* ------------------------------------------------------------------ */
#define ARCH_SYSV_ROOT_MAX 1024
#define ARCH_SYSV_MIN_SEGSZ 4096 /* assumed page granularity (README) */

static char g_root[ARCH_SYSV_ROOT_MAX];
static volatile sig_atomic_t g_installed;
static volatile sig_atomic_t g_cached_ids_valid;
static uid_t g_cached_uid;
static gid_t g_cached_gid;

/* Per-process attach table for shmdt(addr) lookup. Fixed-size, no
 * malloc. Slot claim/release use atomic CAS so a signal handler
 * interrupting normal-context code in this same process cannot
 * corrupt the scan; two threads racing shmdt(same addr) is caller
 * misuse (kernel behaviour there is likewise unspecified). */
struct arch_sysv_attach {
    int in_use; /* 0/1, only touched with __atomic builtins */
    int shmid;
    void *addr;
    size_t len;
};
static struct arch_sysv_attach g_attach[ARCH_SYSV_MAX_ATTACH];
static unsigned int g_attach_hint;

int arch_sysv_is_installed(void) { return (int)g_installed; }

/* ------------------------------------------------------------------ */
/* Hand-rolled formatting/parsing (trap.c style). No snprintf/stdio:  */
/* those are not async-signal-safe, these are pure buffer work.       */
/* ------------------------------------------------------------------ */
static int buf_putn(char *buf, size_t cap, size_t *pos, const char *s,
                    size_t n) {
    if (*pos + n >= cap) return -ENAMETOOLONG; /* keep room for NUL */
    memcpy(buf + *pos, s, n);
    *pos += n;
    buf[*pos] = '\0';
    return 0;
}
static int buf_puts(char *buf, size_t cap, size_t *pos, const char *s) {
    return buf_putn(buf, cap, pos, s, strlen(s));
}
static int buf_putu(char *buf, size_t cap, size_t *pos,
                    unsigned long long v) {
    char tmp[24];
    size_t t = 0;
    if (v == 0) tmp[t++] = '0';
    while (v != 0) {
        tmp[t++] = (char)('0' + (v % 10u));
        v /= 10u;
    }
    while (t > 0) {
        t--;
        if (buf_putn(buf, cap, pos, &tmp[t], 1) < 0) return -ENAMETOOLONG;
    }
    return 0;
}
static int buf_putll(char *buf, size_t cap, size_t *pos, long long v) {
    if (v < 0) {
        if (buf_putn(buf, cap, pos, "-", 1) < 0) return -ENAMETOOLONG;
        return buf_putu(buf, cap, pos,
                        (unsigned long long)(-(v + 1)) + 1u);
    }
    return buf_putu(buf, cap, pos, (unsigned long long)v);
}
static int buf_puthex32(char *buf, size_t cap, size_t *pos, uint32_t v) {
    static const char digits[] = "0123456789abcdef";
    for (int shift = 28; shift >= 0; shift -= 4) {
        if (buf_putn(buf, cap, pos, &digits[(v >> shift) & 0xfu], 1) < 0)
            return -ENAMETOOLONG;
    }
    return 0;
}

/* Parse a signed decimal at *p. Returns 1 and advances *p past the
 * digits on success, 0 if there are no digits. */
static int parse_ll(const char **p, long long *out) {
    const char *s = *p;
    int neg = 0;
    long long v = 0;
    int ndigits = 0;
    if (*s == '-') { neg = 1; s++; }
    while (*s >= '0' && *s <= '9') {
        v = v * 10 + (*s - '0');
        s++;
        ndigits++;
    }
    if (ndigits == 0) return 0;
    *out = neg ? -v : v;
    *p = s;
    return 1;
}

/* Find "<name>=" at a token boundary (start, space, tab, newline)
 * and parse its decimal value. Returns 1 if found. */
static int meta_find_ll(const char *buf, size_t len, const char *name,
                        long long *out) {
    size_t nlen = strlen(name);
    for (size_t i = 0; i + nlen < len; i++) {
        if (i != 0 && buf[i - 1] != ' ' && buf[i - 1] != '\t' &&
            buf[i - 1] != '\n')
            continue;
        if (memcmp(buf + i, name, nlen) != 0) continue;
        const char *p = buf + i + nlen;
        const char *end = buf + len;
        const char *q = p;
        (void)end;
        if (parse_ll(&q, out)) return 1;
    }
    return 0;
}

/* ------------------------------------------------------------------ */
/* Path construction. All paths live under <root>/dev/shm/.           */
/* ------------------------------------------------------------------ */
static int path_join(char *out, size_t cap, const char *suffix) {
    size_t pos = 0;
    if (cap == 0) return -ENAMETOOLONG;
    out[0] = '\0';
    size_t rlen = strlen(g_root);
    /* Root "/" contributes no prefix ("//dev" would also work). */
    if (!(rlen == 1 && g_root[0] == '/')) {
        if (buf_putn(out, cap, &pos, g_root, rlen) < 0) return -ENAMETOOLONG;
    }
    if (buf_puts(out, cap, &pos, "/dev/shm") < 0) return -ENAMETOOLONG;
    if (suffix && suffix[0] != '\0') {
        if (buf_puts(out, cap, &pos, "/") < 0) return -ENAMETOOLONG;
        if (buf_puts(out, cap, &pos, suffix) < 0) return -ENAMETOOLONG;
    }
    return 0;
}

enum sysv_name_kind { NAME_DATA, NAME_META, NAME_REF, NAME_PID };

static int path_for_id(char *out, size_t cap, int id,
                       enum sysv_name_kind kind) {
    char name[64];
    size_t pos = 0;
    name[0] = '\0';
    const char *suffix = kind == NAME_META ? ".meta"
                         : kind == NAME_REF ? ".ref"
                         : kind == NAME_PID ? ".pid" : "";
    if (buf_puts(name, sizeof(name), &pos, ".sysv-") < 0 ||
        buf_putll(name, sizeof(name), &pos, (long long)id) < 0 ||
        (kind != NAME_DATA &&
         buf_puts(name, sizeof(name), &pos, suffix) < 0))
        return -ENAMETOOLONG;
    return path_join(out, cap, name);
}

static int path_for_key(char *out, size_t cap, key_t key) {
    char name[64];
    size_t pos = 0;
    name[0] = '\0';
    if (buf_puts(name, sizeof(name), &pos, ".sysv-k") < 0 ||
        buf_puthex32(name, sizeof(name), &pos, (uint32_t)key) < 0)
        return -ENAMETOOLONG;
    return path_join(out, cap, name);
}

static int path_seq(char *out, size_t cap) {
    return path_join(out, cap, ".sysv-seq");
}

/* ------------------------------------------------------------------ */
/* Current fake identity. Weak trap getters win; then the install-    */
/* time cache; then (unreachable when installed before the filter)   */
/* a live getuid()/getgid(). The last branch is documented-unsafe    */
/* from handler context -- getuid is a trapped nr -- so install      */
/* ordering matters; see header.                                      */
/* ------------------------------------------------------------------ */
static uid_t sysv_current_uid(void) {
#if defined(__GNUC__) && defined(__ELF__)
    if (&arch_trap_fake_euid) return arch_trap_fake_euid();
#endif
    if (g_cached_ids_valid) return g_cached_uid;
    return getuid();
}
static gid_t sysv_current_gid(void) {
#if defined(__GNUC__) && defined(__ELF__)
    if (&arch_trap_fake_egid) return arch_trap_fake_egid();
#endif
    if (g_cached_ids_valid) return g_cached_gid;
    return getgid();
}

/* ------------------------------------------------------------------ */
/* Small fd helpers (handler-intended).                               */
/* ------------------------------------------------------------------ */
static int write_all_fd(int fd, const char *buf, size_t len) {
    while (len > 0) {
        ssize_t w = write(fd, buf, len);
        if (w < 0) {
            if (errno == EINTR) continue;
            return -errno;
        }
        buf += (size_t)w;
        len -= (size_t)w;
    }
    return 0;
}
static int read_all_fd(int fd, char *buf, size_t cap, size_t *out_len) {
    size_t pos = 0;
    if (cap == 0) return -EINVAL;
    while (pos + 1 < cap) {
        ssize_t r = read(fd, buf + pos, cap - 1 - pos);
        if (r < 0) {
            if (errno == EINTR) continue;
            return -errno;
        }
        if (r == 0) break;
        pos += (size_t)r;
    }
    buf[pos] = '\0';
    if (out_len) *out_len = pos;
    return 0;
}
static int flock_ex(int fd) {
    while (flock(fd, LOCK_EX) != 0) {
        if (errno == EINTR) continue;
        return -errno;
    }
    return 0;
}
/* Write "<dec>\n" to fd from offset 0 (fd already locked). */
static int write_dec_fd(int fd, long long v) {
    char buf[32];
    size_t pos = 0;
    buf[0] = '\0';
    if (buf_putll(buf, sizeof(buf), &pos, v) < 0 ||
        buf_puts(buf, sizeof(buf), &pos, "\n") < 0)
        return -ENAMETOOLONG;
    if (ftruncate(fd, 0) != 0) return -errno;
    if (lseek(fd, 0, SEEK_SET) < 0) return -errno;
    return write_all_fd(fd, buf, pos);
}
static int read_dec_fd(int fd, long long *out) {
    char buf[64];
    size_t len = 0;
    const char *p = buf;
    if (lseek(fd, 0, SEEK_SET) < 0) return -errno;
    int rc = read_all_fd(fd, buf, sizeof(buf), &len);
    if (rc < 0) return rc;
    if (!parse_ll(&p, out)) return -EINVAL;
    return 0;
}

/* ------------------------------------------------------------------ */
/* .meta sidecar. Fixed single-line format:                           */
/*   key=<ll> uid=<ll> gid=<ll> mode=<ll> maker=<ll> last=<ll>        */
/*   removed=<ll> created=<ll>\n                                      */
/* mode is stored as a decimal integer of the 0777 permission bits    */
/* (0600 octal == 384 decimal). maker is the creator pid.             */
/* ------------------------------------------------------------------ */
struct sysv_meta {
    long long key;
    long long uid, gid, mode;
    long long maker, last, removed, created;
};

static int format_meta(char *buf, size_t cap, const struct sysv_meta *m) {
    size_t pos = 0;
    buf[0] = '\0';
    struct field { const char *name; long long v; };
    const struct field fields[] = {
        {"key=", m->key},       {"uid=", m->uid},   {"gid=", m->gid},
        {"mode=", m->mode},     {"maker=", m->maker},
        {"last=", m->last},     {"removed=", m->removed},
        {"created=", m->created},
    };
    for (size_t i = 0; i < sizeof(fields) / sizeof(fields[0]); i++) {
        if (i != 0 && buf_puts(buf, cap, &pos, " ") < 0) return -ENAMETOOLONG;
        if (buf_puts(buf, cap, &pos, fields[i].name) < 0 ||
            buf_putll(buf, cap, &pos, fields[i].v) < 0)
            return -ENAMETOOLONG;
    }
    if (buf_puts(buf, cap, &pos, "\n") < 0) return -ENAMETOOLONG;
    return (int)pos;
}

static void parse_meta_buf(const char *buf, size_t len,
                           struct sysv_meta *m) {
    m->key = 0; m->uid = -1; m->gid = -1; m->mode = -1;
    m->maker = 0; m->last = 0; m->removed = 0; m->created = 0;
    (void)meta_find_ll(buf, len, "key=", &m->key);
    (void)meta_find_ll(buf, len, "uid=", &m->uid);
    (void)meta_find_ll(buf, len, "gid=", &m->gid);
    (void)meta_find_ll(buf, len, "mode=", &m->mode);
    (void)meta_find_ll(buf, len, "maker=", &m->maker);
    (void)meta_find_ll(buf, len, "last=", &m->last);
    (void)meta_find_ll(buf, len, "removed=", &m->removed);
    (void)meta_find_ll(buf, len, "created=", &m->created);
    if (m->uid < 0) m->uid = (long long)sysv_current_uid();
    if (m->gid < 0) m->gid = (long long)sysv_current_gid();
    if (m->mode < 0) m->mode = ARCH_SYSV_DEFAULT_MODE;
}

static int meta_read(int id, struct sysv_meta *m) {
    char path[ARCH_SYSV_ROOT_MAX + 64];
    int rc = path_for_id(path, sizeof(path), id, NAME_META);
    if (rc < 0) return rc;
    int fd = open(path, O_RDONLY);
    if (fd < 0) return -errno;
    rc = flock_ex(fd);
    if (rc == 0) {
        char buf[512];
        size_t len = 0;
        rc = read_all_fd(fd, buf, sizeof(buf), &len);
        if (rc == 0) parse_meta_buf(buf, len, m);
    }
    close(fd); /* unlocks */
    return rc;
}

/* caller holds LOCK_EX on fd */
static int meta_write_locked(int fd, const struct sysv_meta *m) {
    char buf[512];
    int len = format_meta(buf, sizeof(buf), m);
    if (len < 0) return len;
    if (ftruncate(fd, 0) != 0) return -errno;
    if (lseek(fd, 0, SEEK_SET) < 0) return -errno;
    return write_all_fd(fd, buf, (size_t)len);
}

static int meta_create(int id, const struct sysv_meta *m) {
    char path[ARCH_SYSV_ROOT_MAX + 64];
    int rc = path_for_id(path, sizeof(path), id, NAME_META);
    if (rc < 0) return rc;
    int fd = open(path, O_WRONLY | O_CREAT | O_EXCL, 0600);
    if (fd < 0) return -errno;
    rc = flock_ex(fd);
    if (rc == 0) rc = meta_write_locked(fd, m);
    close(fd);
    return rc;
}

/* op 1: removed = arg. op 2: last = arg. Read-modify-write happens
 * entirely under the meta flock, so concurrent updates serialise. */
static int meta_update(int id, int op, long long arg) {
    char path[ARCH_SYSV_ROOT_MAX + 64];
    int rc = path_for_id(path, sizeof(path), id, NAME_META);
    if (rc < 0) return rc;
    int fd = open(path, O_RDWR);
    if (fd < 0) return -errno;
    rc = flock_ex(fd);
    if (rc == 0) {
        char buf[512];
        size_t len = 0;
        struct sysv_meta m;
        rc = read_all_fd(fd, buf, sizeof(buf), &len);
        if (rc == 0) {
            parse_meta_buf(buf, len, &m);
            if (op == 1) m.removed = arg;
            else if (op == 2) m.last = arg;
            if (rc == 0) rc = meta_write_locked(fd, &m);
        }
    }
    close(fd);
    return rc;
}

/* ------------------------------------------------------------------ */
/* .ref attachment counter.                                           */
/* ------------------------------------------------------------------ */
static int ref_add(int id, int delta, int *out_val) {
    char path[ARCH_SYSV_ROOT_MAX + 64];
    int rc = path_for_id(path, sizeof(path), id, NAME_REF);
    if (rc < 0) return rc;
    int fd = open(path, O_RDWR | O_CREAT, 0600);
    if (fd < 0) return -errno;
    rc = flock_ex(fd);
    if (rc == 0) {
        long long v = 0;
        rc = read_dec_fd(fd, &v);
        if (rc == -EINVAL) v = 0; /* empty/corrupt counts as zero */
        else if (rc == 0) v += delta;
        if (rc == 0 || rc == -EINVAL) {
            if (v < 0) v = 0;
            rc = write_dec_fd(fd, v);
            if (rc == 0 && out_val) *out_val = (int)v;
        }
    }
    close(fd);
    return rc;
}

static int ref_get(int id, int *out_val) {
    char path[ARCH_SYSV_ROOT_MAX + 64];
    int rc = path_for_id(path, sizeof(path), id, NAME_REF);
    if (rc < 0) return rc;
    int fd = open(path, O_RDONLY);
    if (fd < 0) {
        if (errno == ENOENT) { *out_val = 0; return 0; }
        return -errno;
    }
    rc = flock_ex(fd);
    if (rc == 0) {
        long long v = 0;
        rc = read_dec_fd(fd, &v);
        *out_val = (rc == 0 && v > 0) ? (int)v : 0;
        if (rc == -EINVAL) rc = 0; /* corrupt == zero, not an error */
    }
    close(fd);
    return rc;
}

/* Maker-pid sidecar (.sysv-<id>.pid): duplicates .meta maker= for
 * external tooling/sweep debugging. Created O_EXCL with the segment. */
static int pid_create(int id, long long maker) {
    char path[ARCH_SYSV_ROOT_MAX + 64];
    int rc = path_for_id(path, sizeof(path), id, NAME_PID);
    if (rc < 0) return rc;
    int fd = open(path, O_WRONLY | O_CREAT | O_EXCL, 0600);
    if (fd < 0) return -errno;
    char buf[32];
    size_t pos = 0;
    buf[0] = '\0';
    rc = buf_putll(buf, sizeof(buf), &pos, maker);
    if (rc == 0) rc = buf_puts(buf, sizeof(buf), &pos, "\n");
    if (rc == 0) rc = write_all_fd(fd, buf, pos);
    close(fd);
    return rc;
}

static int ref_create_zero(int id) {
    char path[ARCH_SYSV_ROOT_MAX + 64];
    int rc = path_for_id(path, sizeof(path), id, NAME_REF);
    if (rc < 0) return rc;
    int fd = open(path, O_RDWR | O_CREAT | O_EXCL, 0600);
    if (fd < 0) {
        if (errno == EEXIST) return ref_add(id, 0, NULL) == 0 ? 0 : -EIO;
        return -errno;
    }
    rc = flock_ex(fd);
    if (rc == 0) rc = write_dec_fd(fd, 0);
    close(fd);
    return rc;
}

/* ------------------------------------------------------------------ */
/* Key index (.sysv-k<key>) and segment teardown.                     */
/* ------------------------------------------------------------------ */
static int index_read(key_t key, int *out_id) {
    char path[ARCH_SYSV_ROOT_MAX + 64];
    int rc = path_for_key(path, sizeof(path), key);
    if (rc < 0) return rc;
    /* The index is claimed O_EXCL and only then written, so a peer
     * can briefly observe an existing-but-empty file. That is "not
     * published yet", never corruption: retry the read (yielding)
     * instead of unlinking the winner's index. Bounded: after the
     * retries we report -EAGAIN, which shmget surfaces verbatim. */
    for (int attempt = 0; attempt < 128; attempt++) {
        int fd = open(path, O_RDONLY);
        if (fd < 0) return -errno;
        long long v = 0;
        rc = read_dec_fd(fd, &v);
        close(fd);
        if (rc == 0) { *out_id = (int)v; return 0; }
        if (rc != -EINVAL) return rc;
        (void)sched_yield();
    }
    return -EAGAIN;
}

static void index_unlink_if_matches(key_t key, int id) {
    int cur = -1;
    if (key == IPC_PRIVATE) return;
    if (index_read(key, &cur) == 0 && cur == id) {
        char path[ARCH_SYSV_ROOT_MAX + 64];
        if (path_for_key(path, sizeof(path), key) == 0) (void)unlink(path);
    }
}

/* Unlink data/.meta/.ref unconditionally; the index only if it
 * still points at this id (a new segment may have reused the key
 * after IPC_RMID -- unlinking its index would orphan it). */
static void unlink_segment_files(int id, const struct sysv_meta *m) {
    char path[ARCH_SYSV_ROOT_MAX + 64];
    if (path_for_id(path, sizeof(path), id, NAME_DATA) == 0) (void)unlink(path);
    if (path_for_id(path, sizeof(path), id, NAME_META) == 0) (void)unlink(path);
    if (path_for_id(path, sizeof(path), id, NAME_REF) == 0) (void)unlink(path);
    if (path_for_id(path, sizeof(path), id, NAME_PID) == 0) (void)unlink(path);
    if (m && m->key != 0)
        index_unlink_if_matches((key_t)m->key, id);
}

/* Deferred unlink: removed && refcount==0 (rechecked once). */
static void cleanup_if_removed_and_zero(int id) {
    struct sysv_meta m;
    int refs = 0;
    if (meta_read(id, &m) < 0 || !m.removed) return;
    if (ref_get(id, &refs) < 0 || refs != 0) return;
    if (meta_read(id, &m) < 0 || !m.removed) return;
    if (ref_get(id, &refs) < 0 || refs != 0) return;
    unlink_segment_files(id, &m);
}

/* ------------------------------------------------------------------ */
/* Permission checks (simplified; see README divergences).            */
/* Class selection follows the usual owner/group/other split on the */
/* stored mode bits. Fake-root (current euid 0) always passes.        */
/* ------------------------------------------------------------------ */
static int perm_allows(const struct sysv_meta *m, int need_write) {
    uid_t uid = sysv_current_uid();
    gid_t gid = sysv_current_gid();
    int mode = (int)(m->mode & 0777);
    int bit;
    if ((long long)uid == m->uid)
        bit = need_write ? 0200 : 0400;
    else if ((long long)gid == m->gid)
        bit = need_write ? 0020 : 0040;
    else
        bit = need_write ? 0002 : 0004;
    if (uid == 0) return 1;
    return (mode & bit) != 0;
}
static int is_owner_or_root(const struct sysv_meta *m) {
    uid_t uid = sysv_current_uid();
    return uid == 0 || (long long)uid == m->uid;
}

/* ------------------------------------------------------------------ */
/* Id allocation: persisted monotonic counter under flock, with the  */
/* data file itself claimed O_EXCL (the real uniqueness guarantee).  */
/* Monotonic ids avoid the ABA hazard of immediate reuse: a stale    */
/* id held by a detached process cannot silently alias a brand-new   */
/* segment the way slot-scan reuse could. Counter wraps past         */
/* ARCH_SYSV_ID_MAX and rescans via the same O_EXCL claim.            */
/* ------------------------------------------------------------------ */
static int alloc_segment_id(int *out_id, int *out_data_fd) {
    char seqpath[ARCH_SYSV_ROOT_MAX + 64];
    int rc = path_seq(seqpath, sizeof(seqpath));
    if (rc < 0) return rc;
    int sfd = open(seqpath, O_RDWR | O_CREAT, 0600);
    if (sfd < 0) return -errno;
    rc = flock_ex(sfd);
    if (rc < 0) { close(sfd); return rc; }
    long long next = 0;
    rc = read_dec_fd(sfd, &next);
    if (rc == -EINVAL) next = 0;
    else if (rc < 0) { close(sfd); return rc; }
    if (next < 0) next = 0;

    int claimed_id = -1;
    int data_fd = -1;
    for (int attempt = 0; attempt < 4096; attempt++) {
        if (next > ARCH_SYSV_ID_MAX) next = 0;
        int cand = (int)next;
        next++;
        char path[ARCH_SYSV_ROOT_MAX + 64];
        rc = path_for_id(path, sizeof(path), cand, NAME_DATA);
        if (rc < 0) break;
        data_fd = open(path, O_RDWR | O_CREAT | O_EXCL, 0600);
        if (data_fd >= 0) { claimed_id = cand; break; }
        if (errno != EEXIST) { rc = -errno; break; }
        rc = 0;
    }
    if (claimed_id >= 0) {
        rc = write_dec_fd(sfd, next);
        if (rc == 0) { *out_id = claimed_id; *out_data_fd = data_fd; }
        else close(data_fd);
    } else if (rc == 0) {
        rc = -ENOSPC;
    }
    close(sfd); /* unlocks */
    return (claimed_id >= 0 && rc == 0) ? 0 : rc;
}

/* ------------------------------------------------------------------ */
/* install (NORMAL CONTEXT ONLY: getenv/mkdir/getuid).                */
/* ------------------------------------------------------------------ */
static int mkdir_one(const char *path) {
    if (mkdir(path, 0700) == 0) return 0;
    if (errno == EEXIST) return 0;
    return -errno;
}

int arch_sysv_install_with_root(const char *root) {
    if (g_installed) return 0;
    if (!root || root[0] == '\0') { errno = EINVAL; return -1; }
    size_t len = strlen(root);
    if (len >= sizeof(g_root)) { errno = ENAMETOOLONG; return -1; }
    memcpy(g_root, root, len + 1);
    while (len > 1 && g_root[len - 1] == '/') g_root[--len] = '\0';

    /* $ROOT/dev then $ROOT/dev/shm. Parents above $ROOT are the
     * rootfs's business (loader created them); EEXIST is success. */
    char dirpath[ARCH_SYSV_ROOT_MAX + 16];
    size_t pos = 0;
    dirpath[0] = '\0';
    int rc = 0;
    if (!(len == 1 && g_root[0] == '/'))
        rc = buf_putn(dirpath, sizeof(dirpath), &pos, g_root, len);
    if (rc == 0) rc = buf_puts(dirpath, sizeof(dirpath), &pos, "/dev");
    if (rc == 0) rc = mkdir_one(dirpath);
    if (rc == 0) {
        if (buf_puts(dirpath, sizeof(dirpath), &pos, "/shm") < 0) rc = -ENAMETOOLONG;
        else rc = mkdir_one(dirpath);
    }
    if (rc < 0) { errno = -rc; return -1; }

    /* Cache real ids now, in normal context. If the trap filter is
     * already installed this reads fake ids -- which is then the
     * correct fallback anyway; the weak getters take precedence
     * whenever trap.c provides them. */
    g_cached_uid = getuid();
    g_cached_gid = getgid();
    g_cached_ids_valid = 1;
    __atomic_store_n(&g_installed, 1, __ATOMIC_RELEASE);
    return 0;
}

int arch_sysv_install(void) {
    if (g_installed) return 0;
    const char *root = getenv("ARCHBOX_ROOT");
    if (!root || root[0] == '\0') { errno = ENOENT; return -1; }
    return arch_sysv_install_with_root(root);
}

static int sysv_ready(void) {
    return __atomic_load_n(&g_installed, __ATOMIC_ACQUIRE) ? 0 : -ENOSYS;
}

/* ------------------------------------------------------------------ */
/* shmget.                                                            */
/* ------------------------------------------------------------------ */
int arch_sysv_shmget(key_t key, size_t size, int shmflg) {
    int rc = sysv_ready();
    if (rc < 0) return rc;
    /* Kernel rejects oversized requests up front; for an existing
     * segment the tighter bound (actual file size) applies below. */
    if (size > (size_t)ARCH_SYSV_MAX_SEGSZ) return -EINVAL;
    int perm = shmflg & 0777;
    if (perm == 0) perm = ARCH_SYSV_DEFAULT_MODE;

    /* Attempt loop: only the O_EXCL index race restarts it (another
     * creator published the same key first; we then take the
     * existing-segment path, or -EEXIST under IPC_EXCL). */
    for (int attempt = 0; attempt < 8; attempt++) {
        if (key != IPC_PRIVATE) {
            int existing = -1;
            rc = index_read(key, &existing);
            if (rc == 0) {
                struct sysv_meta m;
                int mrc = meta_read(existing, &m);
                if (mrc == -ENOENT) {
                    /* Stale index (creator died mid-publish). */
                    index_unlink_if_matches(key, existing);
                } else if (mrc < 0) {
                    return mrc;
                } else if (m.removed) {
                    /* Crash raced IPC_RMID between meta marking and
                     * index unlink: clear the stale index ourselves
                     * so the O_EXCL publish below can succeed. */
                    index_unlink_if_matches(key, existing);
                } else if (!m.removed) {
                    if ((shmflg & IPC_CREAT) && (shmflg & IPC_EXCL))
                        return -EEXIST;
                    if (!perm_allows(&m, 0)) return -EACCES;
                    char path[ARCH_SYSV_ROOT_MAX + 64];
                    rc = path_for_id(path, sizeof(path), existing, NAME_DATA);
                    if (rc < 0) return rc;
                    int fd = open(path, O_RDONLY);
                    if (fd < 0) return errno == ENOENT ? -EINVAL : -errno;
                    struct stat st;
                    rc = (fstat(fd, &st) == 0) ? 0 : -errno;
                    close(fd);
                    if (rc < 0) return rc;
                    if (size > (size_t)st.st_size) return -EINVAL;
                    return existing;
                }
                /* removed: invisible to key lookup, fall through
                 * to creation (index is replaced under O_EXCL). */
            } else if (rc != -ENOENT) {
                /* Includes -EAGAIN (index mid-publish, see
                 * index_read) and any real I/O error. */
                return rc;
            }
            if (!(shmflg & IPC_CREAT)) return -ENOENT;
        }

        /* ---- create ---- */
        size_t effsize = size != 0 ? size : (size_t)ARCH_SYSV_MIN_SEGSZ;
        int id = -1, data_fd = -1;
        rc = alloc_segment_id(&id, &data_fd);
        if (rc < 0) return rc;
        if (ftruncate(data_fd, (off_t)effsize) != 0) {
            rc = -errno;
            close(data_fd);
            char path[ARCH_SYSV_ROOT_MAX + 64];
            if (path_for_id(path, sizeof(path), id, NAME_DATA) == 0)
                (void)unlink(path);
            return rc;
        }
        struct stat st;
        long long created = (fstat(data_fd, &st) == 0)
                                ? (long long)st.st_ctime : 0;
        struct sysv_meta m;
        memset(&m, 0, sizeof(m));
        m.key = (long long)key;
        m.uid = (long long)sysv_current_uid();
        m.gid = (long long)sysv_current_gid();
        m.mode = perm;
        m.maker = (long long)getpid();
        m.last = 0;
        m.removed = 0;
        m.created = created;
        /* Publish meta+ref BEFORE the key index, so a racer that
         * finds the index always finds a complete segment. */
        rc = meta_create(id, &m);
        if (rc == 0) rc = pid_create(id, m.maker);
        if (rc == 0) rc = ref_create_zero(id);
        if (rc < 0) {
            close(data_fd);
            unlink_segment_files(id, &m);
            return rc;
        }
        if (key != IPC_PRIVATE) {
            char path[ARCH_SYSV_ROOT_MAX + 64];
            rc = path_for_key(path, sizeof(path), key);
            if (rc < 0) {
                close(data_fd);
                unlink_segment_files(id, &m);
                return rc;
            }
            int ifd = open(path, O_WRONLY | O_CREAT | O_EXCL, 0600);
            if (ifd < 0) {
                int saved = errno;
                close(data_fd);
                unlink_segment_files(id, &m);
                if (saved == EEXIST) {
                    if (shmflg & IPC_EXCL) return -EEXIST;
                    continue; /* lost the race: take winner path */
                }
                return -saved;
            }
            char num[32];
            size_t pos = 0;
            num[0] = '\0';
            int wrc = buf_putll(num, sizeof(num), &pos, (long long)id);
            if (wrc == 0) wrc = buf_puts(num, sizeof(num), &pos, "\n");
            if (wrc == 0) wrc = write_all_fd(ifd, num, pos);
            close(ifd);
            if (wrc < 0) {
                close(data_fd);
                unlink_segment_files(id, &m);
                return wrc;
            }
        }
        close(data_fd);
        return id;
    }
    return -EAGAIN; /* index race lost repeatedly */
}

/* ------------------------------------------------------------------ */
/* Attach table.                                                      */
/* ------------------------------------------------------------------ */
static int attach_claim(int shmid, void *addr, size_t len) {
    unsigned int start = __atomic_fetch_add(&g_attach_hint, 1u,
                                            __ATOMIC_RELAXED) %
                         (unsigned int)ARCH_SYSV_MAX_ATTACH;
    for (int i = 0; i < ARCH_SYSV_MAX_ATTACH; i++) {
        unsigned int idx = (start + (unsigned int)i) %
                           (unsigned int)ARCH_SYSV_MAX_ATTACH;
        int expected = 0;
        if (__atomic_compare_exchange_n(&g_attach[idx].in_use, &expected, 1,
                                        0, __ATOMIC_ACQ_REL,
                                        __ATOMIC_RELAXED)) {
            g_attach[idx].shmid = shmid;
            g_attach[idx].addr = addr;
            g_attach[idx].len = len;
            return (int)idx;
        }
    }
    return -1;
}
static int attach_find(const void *addr) {
    for (int i = 0; i < ARCH_SYSV_MAX_ATTACH; i++) {
        if (__atomic_load_n(&g_attach[i].in_use, __ATOMIC_ACQUIRE) &&
            g_attach[i].addr == addr)
            return i;
    }
    return -1;
}

/* ------------------------------------------------------------------ */
/* shmat.                                                             */
/* ------------------------------------------------------------------ */
long arch_sysv_shmat_raw(int shmid, const void *shmaddr, int shmflg) {
    int rc = sysv_ready();
    if (rc < 0) return rc;
    if (shmid < 0) return -EINVAL;
    /* SHM_REMAP would need to replace an existing mapping of a
     * *different* segment with ours: rejected, documented. */
    if (shmflg & SHM_REMAP) return -EINVAL;
    int readonly = (shmflg & SHM_RDONLY) != 0;
    if (shmaddr != NULL && !(shmflg & SHM_RND) &&
        ((uintptr_t)shmaddr & (uintptr_t)(ARCH_SYSV_MIN_SEGSZ - 1)) != 0)
        return -EINVAL; /* kernel requires an aligned fixed address */

    struct sysv_meta m;
    rc = meta_read(shmid, &m);
    if (rc == -ENOENT) return -EINVAL; /* invalid id, kernel-style */
    if (rc < 0) return rc;
    if (!perm_allows(&m, !readonly)) return -EACCES;

    char path[ARCH_SYSV_ROOT_MAX + 64];
    rc = path_for_id(path, sizeof(path), shmid, NAME_DATA);
    if (rc < 0) return rc;
    int fd = open(path, readonly ? O_RDONLY : O_RDWR);
    if (fd < 0) return errno == ENOENT ? -EINVAL : -errno;
    struct stat st;
    if (fstat(fd, &st) != 0) {
        rc = -errno;
        close(fd);
        return rc;
    }
    size_t len = (size_t)st.st_size;
    if (len == 0) { close(fd); return -EINVAL; }

    rc = ref_add(shmid, +1, NULL);
    if (rc < 0) { close(fd); return rc; }

    int flags = MAP_SHARED;
    void *hint;
    if (shmaddr != NULL && !(shmflg & SHM_RND)) {
        hint = (void *)shmaddr;
        flags |= MAP_FIXED; /* attach exactly there (replaces) */
    } else {
        hint = (void *)shmaddr; /* NULL, or SHM_RND hint */
    }
    void *p = mmap(hint, len, readonly ? PROT_READ : (PROT_READ | PROT_WRITE),
                   flags, fd, 0);
    int saved = errno;
    close(fd);
    if (p == MAP_FAILED) {
        (void)ref_add(shmid, -1, NULL);
        return -(long)saved;
    }
    int slot = attach_claim(shmid, p, len);
    if (slot < 0) {
        (void)munmap(p, len);
        (void)ref_add(shmid, -1, NULL);
        return -ENOSPC;
    }
    (void)meta_update(shmid, 2, (long long)getpid()); /* lpid, best effort */
    return (long)(uintptr_t)p;
}

void *arch_sysv_shmat(int shmid, const void *shmaddr, int shmflg) {
    long r = arch_sysv_shmat_raw(shmid, shmaddr, shmflg);
    if (r < 0 && r >= -4095) {
        errno = (int)-r;
        return MAP_FAILED;
    }
    return (void *)(uintptr_t)r;
}

/* ------------------------------------------------------------------ */
/* shmdt.                                                             */
/* ------------------------------------------------------------------ */
int arch_sysv_shmdt(const void *shmaddr) {
    int rc = sysv_ready();
    if (rc < 0) return rc;
    if (shmaddr == NULL) return -EINVAL;
    int idx = attach_find(shmaddr);
    if (idx < 0) return -EINVAL;
    /* Claim the slot first so a double-detach cannot decrement the
     * on-disk refcount twice for one mapping. */
    int expected = 1;
    if (!__atomic_compare_exchange_n(&g_attach[idx].in_use, &expected, 0, 0,
                                     __ATOMIC_ACQ_REL, __ATOMIC_RELAXED))
        return -EINVAL;
    int shmid = g_attach[idx].shmid;
    size_t len = g_attach[idx].len;
    g_attach[idx].addr = NULL;
    g_attach[idx].shmid = -1;
    g_attach[idx].len = 0;

    if (munmap((void *)shmaddr, len) != 0) {
        int saved = errno;
        g_attach[idx].shmid = shmid;
        g_attach[idx].addr = (void *)shmaddr;
        g_attach[idx].len = len;
        __atomic_store_n(&g_attach[idx].in_use, 1, __ATOMIC_RELEASE);
        return -saved;
    }
    int refs = 0;
    rc = ref_add(shmid, -1, &refs);
    (void)meta_update(shmid, 2, (long long)getpid());
    if (rc == 0 && refs == 0) cleanup_if_removed_and_zero(shmid);
    return rc;
}

/* ------------------------------------------------------------------ */
/* shmctl.                                                            */
/* ------------------------------------------------------------------ */
int arch_sysv_shmctl(int shmid, int cmd, void *buf) {
    int rc = sysv_ready();
    if (rc < 0) return rc;
    if (shmid < 0) return -EINVAL;

    struct sysv_meta m;
    rc = meta_read(shmid, &m);
    if (rc == -ENOENT) return -EINVAL; /* invalid id, kernel-style */
    if (rc < 0) return rc;

    switch (cmd) {
    case IPC_RMID: {
        if (!is_owner_or_root(&m)) return -EACCES;
        if (m.removed) return -EINVAL; /* already destructing */
        rc = meta_update(shmid, 1, 1);
        if (rc < 0) return rc;
        if (m.key != 0) index_unlink_if_matches((key_t)m.key, shmid);
        cleanup_if_removed_and_zero(shmid);
        return 0;
    }
    case IPC_SET:
        /* Validated no-op (README divergence): existence and
         * ownership are checked, buf must be present, and nothing
         * is changed -- the guest sees immutable mode/uid/gid for
         * the segment's lifetime, which is all MIT-SHM needs. */
        if (buf == NULL) return -EFAULT;
        if (!is_owner_or_root(&m)) return -EACCES;
        return 0;
    case IPC_STAT: {
        struct shmid_ds *ds = (struct shmid_ds *)buf;
        if (ds == NULL) return -EFAULT;
        char path[ARCH_SYSV_ROOT_MAX + 64];
        rc = path_for_id(path, sizeof(path), shmid, NAME_DATA);
        if (rc < 0) return rc;
        int fd = open(path, O_RDONLY);
        if (fd < 0) return errno == ENOENT ? -EINVAL : -errno;
        struct stat st;
        rc = (fstat(fd, &st) == 0) ? 0 : -errno;
        close(fd);
        if (rc < 0) return rc;
        int refs = 0;
        (void)ref_get(shmid, &refs);
        memset(ds, 0, sizeof(*ds));
        ds->shm_perm.key = (key_t)m.key;
        ds->shm_perm.mode = (mode_t)(m.mode & 0777);
        ds->shm_perm.uid = (uid_t)m.uid;
        ds->shm_perm.gid = (uid_t)m.gid;
        ds->shm_perm.cuid = (uid_t)m.uid;
        ds->shm_perm.cgid = (uid_t)m.gid;
        ds->shm_segsz = (size_t)st.st_size;
        ds->shm_atime = (time_t)st.st_atime;
        ds->shm_dtime = m.removed ? (time_t)st.st_mtime : (time_t)0;
        ds->shm_ctime = (time_t)st.st_ctime;
        ds->shm_nattch = (unsigned long)refs;
        ds->shm_cpid = (pid_t)m.maker;
        ds->shm_lpid = (pid_t)m.last;
        return 0;
    }
#if defined(SHM_INFO)
    case SHM_INFO:
#endif
#if defined(SHM_STAT)
    case SHM_STAT:
#endif
#if defined(SHM_LOCK)
    case SHM_LOCK:
#endif
#if defined(SHM_UNLOCK)
    case SHM_UNLOCK:
#endif
#if defined(IPC_INFO)
    case IPC_INFO:
#endif
        /* Known commands this emulation does not model. */
        return -ENOSYS;
    default:
        return -EINVAL;
    }
}

/* ------------------------------------------------------------------ */
/* Dead-maker sweep (NORMAL CONTEXT ONLY).                            */
/* Pass 1: .sysv-<id>.meta whose maker pid is gone (kill(pid,0) ->   */
/* ESRCH) and whose refcount is 0. Pass 2: orphan data files with    */
/* no .meta and refcount 0 (creator died between alloc and publish). */
/* Segments with live attachments are never touched, maker or not.   */
/* ------------------------------------------------------------------ */
static int parse_sysv_name(const char *name, int *out_id, int *is_meta,
                           int *is_data) {
    static const char prefix[] = ".sysv-";
    size_t plen = sizeof(prefix) - 1;
    if (strncmp(name, prefix, plen) != 0) return 0;
    const char *p = name + plen;
    long long v = 0;
    int ndigits = 0;
    while (*p >= '0' && *p <= '9') {
        v = v * 10 + (*p - '0');
        p++;
        ndigits++;
    }
    if (ndigits == 0 || v > ARCH_SYSV_ID_MAX) return 0;
    *out_id = (int)v;
    *is_meta = (strcmp(p, ".meta") == 0);
    *is_data = (p[0] == '\0');
    return *is_meta || *is_data;
}

static int maker_is_dead(long long maker) {
    if (maker <= 0) return 0;
    if (kill((pid_t)maker, 0) == 0) return 0;
    return errno == ESRCH; /* EPERM means alive, wrong uid */
}

int arch_sysv_sweep_dead_makers(void) {
    if (!g_installed) { errno = ENOSYS; return -1; }
    char dirpath[ARCH_SYSV_ROOT_MAX + 64];
    if (path_join(dirpath, sizeof(dirpath), NULL) < 0) {
        errno = ENAMETOOLONG;
        return -1;
    }
    DIR *d = opendir(dirpath);
    if (!d) return -1;
    int removed = 0;

    struct dirent *de;
    while ((de = readdir(d)) != NULL) {
        int id, is_meta, is_data;
        if (!parse_sysv_name(de->d_name, &id, &is_meta, &is_data) || !is_meta)
            continue;
        struct sysv_meta m;
        if (meta_read(id, &m) < 0 || !maker_is_dead(m.maker)) continue;
        int refs = 0;
        if (ref_get(id, &refs) < 0 || refs != 0) continue;
        unlink_segment_files(id, &m);
        removed++;
    }
    rewinddir(d);
    while ((de = readdir(d)) != NULL) {
        int id, is_meta, is_data;
        if (!parse_sysv_name(de->d_name, &id, &is_meta, &is_data) || !is_data)
            continue;
        char metapath[ARCH_SYSV_ROOT_MAX + 64];
        if (path_for_id(metapath, sizeof(metapath), id, NAME_META) == 0 &&
            access(metapath, F_OK) == 0)
            continue; /* has meta: pass 1 owns its fate */
        int refs = 0;
        if (ref_get(id, &refs) < 0 || refs != 0) continue;
        struct sysv_meta dummy;
        memset(&dummy, 0, sizeof(dummy));
        unlink_segment_files(id, &dummy);
        removed++;
    }
    closedir(d);
    return removed;
}
