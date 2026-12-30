#ifndef ARCHBOX_PATHTRAP_H
#define ARCHBOX_PATHTRAP_H

#include <stddef.h>

/*
 * pathtrap.h -- syscall-level guest->host path translation for the
 * manual-map handler (modules/m3-pathtrap).
 *
 * Why this exists: the integrated trap.c installs a seccomp SIGSYS
 * filter that traps NO path syscalls (open/openat/stat/... run straight
 * to the kernel), and pathshim.c only rewrites paths at libc level
 * (dlsym(RTLD_NEXT) interposition). A statically linked guest binary
 * never calls the shim's libc wrappers -- it issues raw syscalls -- so
 * under the planned manual-map loader (guest ELF mapped by the handler,
 * no execve, trap handler survives) the handler itself must translate
 * path arguments before replaying each syscall. This file is that
 * translation layer: pure string code, no malloc, no getenv, no libc
 * beyond strlen/memcpy, so it is safe to call from a SIGSYS handler
 * (async-signal-safe-ish: no locks, no allocation, no errno writes;
 * the only non-trivial cost is O(n^2) worst-case byte shifting on
 * PATH_MAX-sized strings).
 *
 * Differences vs pathshim.c are tabulated in README.md. In short:
 * pathshim stays as defence-in-depth for dynamically linked guests;
 * pathtrap is authoritative for static guests and for dirfd-relative
 * confinement (pathshim passes relative paths to the kernel untouched).
 *
 * Return codes (all functions): ARCH_PT_OK (0) on success with `out`
 * NUL-terminated; ARCH_PT_EINVAL (-1) for NULL/empty/non-absolute
 * input or a mismatched confinement boundary; ARCH_PT_ENOSPC (-2)
 * when `out` (or the scratch buffer) is too small -- map to
 * -ENAMETOOLONG in the handler; ARCH_PT_EUNRESOLVED (-3) from
 * arch_path_openat_resolve() when a dirfd cannot be materialised --
 * the handler must then fall back to the original (dirfd, path) pair.
 * On error `out` may hold a partially built, still NUL-terminated
 * string; never use it.
 */

#define ARCH_PT_OK 0
#define ARCH_PT_EINVAL -1
#define ARCH_PT_ENOSPC -2
#define ARCH_PT_EUNRESOLVED -3

/* AT_FDCWD value (asm-generic). arch_path_openat_resolve() accepts it. */
#define ARCH_PT_AT_FDCWD (-100)

/* Raw kernel errno values (asm-generic/aarch64) used by the stand-in
 * retry gate, spelled out so this header needs no <errno.h>. */
#define ARCH_PT_RAW_ENOENT 2
#define ARCH_PT_RAW_EACCES 13
#define ARCH_PT_RAW_ENAMETOOLONG 36

#ifdef __cplusplus
extern "C" {
#endif

/*
 * Cached translation context. The handler fills this ONCE at install
 * time (normal context: getenv/readlink/getpid allowed there) and
 * passes the same struct to every call from signal context. Nothing
 * here is re-read from the environment per syscall.
 *
 *   rootfs          Host path of the guest rootfs, e.g.
 *                   "/data/data/<pkg>/files/rootfs" ($ARCHBOX_ROOT).
 *                   Trailing '/' is trimmed. NULL/empty/non-absolute
 *                   disables the root-relative rules (fail-open
 *                   passthrough, like pathshim with no ARCHBOX_ROOT).
 *   canonical_root  The same directory under its canonical spelling,
 *                   e.g. "/data/user/0/<pkg>/files/rootfs" when rootfs
 *                   uses the "/data/data/..." alias. Either spelling
 *                   (on either field, in either direction) counts as
 *                   already-under-root; see README. NULL => rootfs.
 *   host_exe        Host path the guest should see as its own
 *                   executable for /proc/self/exe, /proc/thread-self/exe
 *                   and /proc/<own_pid>/exe (manual-map: normally the
 *                   guest binary's host path inside the rootfs).
 *                   NULL/non-absolute => those paths pass through to
 *                   the host /proc (kernel resolves them to the loader
 *                   binary, which is wrong-persona but opens fine).
 *   own_pid         getpid() cached at install. <=0 = unknown: the
 *                   <pid> forms then never match (self/thread-self
 *                   still do).
 *   exempt_prefixes Colon-separated host prefixes that must never be
 *                   rewritten (the ARCHBOX_EXEMPT_PREFIX mechanism
 *                   from pathshim.c). Checked first, after lexical
 *                   normalisation. NULL => none.
 */
struct arch_guest_path_cfg {
    const char *rootfs;
    const char *canonical_root;
    const char *host_exe;
    long own_pid;
    const char *exempt_prefixes;
};

/*
 * Translate an absolute GUEST path to the HOST path the handler should
 * hand to the real openat/stat/... syscall. `guest_abs` must start
 * with '/'; relative paths are rejected (use arch_path_openat_resolve).
 *
 * The input is first normalised lexically in `out` (repeated '/',
 * "." and ".." components collapsed, ".." clipped at the guest "/")
 * -- this is what stops "/usr/../../etc/passwd" escaping the rootfs
 * at kernel level, something the libc shim cannot do. Symlink
 * components are NOT resolved, so a ".." behind a symlink component
 * can differ from kernel semantics (documented divergence, README).
 *
 * Rules, in order (see README.md rule table for the full version):
 *   0. exempt_prefixes / already under rootfs or canonical_root
 *      (incl. /data/data <-> /data/user/0 alias) -> passthrough.
 *   1. /dev/fd[/...] -> /proc/self/fd[...]; the /dev allowlist
 *      (null,zero,full,random,urandom,tty,ptmx,pts/...,kgsl-3d0,
 *      dma_heap/...,ion,ashmem) -> passthrough.
 *   2. /proc/1[/...] -> <rootfs>/proc/1[...].
 *   3. /proc/self/exe, /proc/thread-self/exe, /proc/<own_pid>/exe
 *      -> host_exe; /proc/self/root, /proc/thread-self/root,
 *      /proc/<pid>/root[/...] -> <rootfs>[...].
 *   4. /sys/fs/cgroup[/...] -> <rootfs>/run/archbox/cgroup[...].
 *   5. /android/storage[/...] -> /storage/emulated/0[...].
 *   6. Other /proc/..., /sys/... -> passthrough (PRIMARY mapping; the
 *      stand-in retry on ENOENT/EACCES is the handler's job, see
 *      arch_guest_standin_retry_path()).
 *   7. First segment in {etc,usr,var,home,tmp,bin,lib,lib64,sbin,
 *      opt,root,boot,run} (and "/" itself) -> <rootfs> + guest.
 *   8. Anything else -> passthrough (fail-open, pathshim parity:
 *      /data/..., /storage/..., /mnt/... host paths stay host paths).
 */
int arch_guest_translate_path(const char *guest_abs,
                              const struct arch_guest_path_cfg *cfg,
                              char *out, size_t cap);

/* Convenience wrapper building the cfg on the stack (normal context
 * or handler: four pointer/long copies, no allocation). */
int arch_guest_translate_path_root(const char *guest_abs,
                                   const char *rootfs,
                                   const char *canonical_root,
                                   const char *host_exe, long own_pid,
                                   char *out, size_t cap);

/*
 * Reverse translation for results the kernel hands back as HOST paths
 * (getcwd(), readlink("/proc/self/cwd"), readlink on a dirfd, ...):
 *   - exactly host_exe            -> "/proc/self/exe"
 *   - under rootfs/canonical_root -> strip the matched prefix
 *     ("" remainder becomes "/"); the /data/data <-> /data/user/0
 *     alias spellings strip too.
 *   - /storage/emulated/0[/...]   -> /android/storage[...].
 *   - anything else               -> passthrough unchanged.
 * Lossy by design: <rootfs>/run/archbox/cgroup strips to
 * "/run/archbox/cgroup/...", NOT back to "/sys/fs/cgroup/..." --
 * both guest paths map to that one host directory (README).
 * `host` must be absolute; relative input is ARCH_PT_EINVAL.
 */
int arch_guest_untranslate_path(const char *host,
                                const struct arch_guest_path_cfg *cfg,
                                char *out, size_t cap);

/*
 * Stand-in retry path: "<rootfs>/usr/lib/archbox-standin" + guest,
 * for /proc//sys guest paths only. Byte-identical to trap.c's
 * arch_trap_standin_path() for already-clean guest paths (the handler
 * may call either; this copy exists so the manual-map handler links
 * without trap.c's Tier-1 symbol). Deviation: the guest part is
 * normalised and clipped at the stand-in prefix first, so a guest
 * "/proc/../../etc/passwd" cannot traverse above the rootfs; clean
 * paths (every real /proc,/sys entry) are unaffected.
 * Returns ARCH_PT_OK / ARCH_PT_EINVAL / ARCH_PT_ENOSPC.
 */
int arch_guest_standin_retry_path(const char *rootfs,
                                  const char *guest_path, char *out,
                                  size_t cap);

/*
 * Stand-in retry gate: raw_err is a raw kernel return value
 * (-ARCH_PT_RAW_ENOENT / -ARCH_PT_RAW_EACCES) and guest_path is the
 * ORIGINAL guest string from the trapped syscall (absolute, first
 * segment "proc" or "sys"). Mirrors pathshim's standin_retry_wanted()
 * minus the exempt/root checks (the handler applies those: never
 * retry an exempt or already-under-root host path). Returns 1/0.
 */
int arch_guest_standin_retry_wanted(const char *guest_path, long raw_err);

/*
 * readlink callback for arch_path_openat_resolve(), supplied by the
 * handler. Contract: like raw readlink(2) -- write up to `cap` bytes
 * (no NUL guarantee) into `buf`, return the byte count, or a negative
 * raw kernel errno on failure. In the manual-map handler this is a
 * 6-instruction raw svc wrapper (README has the snippet); the path
 * used is "/proc/self/fd/<dirfd>" (or "/proc/self/cwd"), which the
 * openat trap does not itself trap, so no sentinel is needed unless
 * the platform filter above the handler traps readlink too.
 */
typedef long (*arch_path_readlink_fn)(void *ctx, const char *linkpath,
                                      char *buf, size_t cap);

/*
 * Handler-side openat() path resolution: turn (dirfd, guest_path)
 * into one absolute HOST path in `out`, or say why not.
 *
 *   - guest_path absolute: dirfd ignored (kernel semantics),
 *     result = arch_guest_translate_path(). readlink_fn/dirbuf may
 *     be NULL in this case.
 *   - guest_path relative: readlink("/proc/self/fd/<dirfd>") via the
 *     callback ("/proc/self/cwd" for ARCH_PT_AT_FDCWD; dirbuf is the
 *     scratch receiving the target, PATH_MAX recommended), then
 *     join + lexically normalise against the resolved directory with
 *     CONFINEMENT: ".." components are clipped at the boundary --
 *     the matched rootfs/canonical prefix when the directory is
 *     inside the rootfs (excess ".." is silently dropped, NixBox
 *     style: "../../etc/passwd" from <root>/home lands on
 *     <root>/etc/passwd, never on host /etc), or "/" for host-space
 *     directories (/dev, /proc, /sys, /storage, exempt prefixes,
 *     inherited host fds -- trusted space, kernel-identical result).
 *     The joined host path is then run through
 *     arch_guest_translate_path() once (idempotent for under-root
 *     results; rewrites the inherited-host-"/" fd case the same way
 *     pathshim's resolve_link_side() does).
 *   - ARCH_PT_EUNRESOLVED: dirfd cannot be materialised (callback
 *     NULL/failing/truncated, target not absolute -- socket/pipe/
 *     anon fd -- or " (deleted)" suffix). The handler MUST fall back
 *     to replaying the original (dirfd, guest_path) pair; confinement
 *     is then only the kernel's dirfd pin itself.
 *   - Empty guest_path: ARCH_PT_EINVAL (the kernel's AT_EMPTY_PATH
 *     dance is the handler's business, not this helper's).
 * `dirbuf` is scratch: contents on return are unspecified.
 */
int arch_path_openat_resolve(int dirfd, const char *guest_path,
                             const struct arch_guest_path_cfg *cfg,
                             arch_path_readlink_fn readlink_fn,
                             void *readlink_ctx, char *out, size_t cap,
                             char *dirbuf, size_t dirbuf_cap);

/*
 * Pure join used by the resolver (exposed for tests): append `rel`
 * to absolute `abs_dir`, normalise lexically, clip ".." at
 * `boundary` (NULL => "/"; boundary must be a prefix of abs_dir at
 * a '/' boundary, else ARCH_PT_EINVAL). Both inputs should be clean
 * (readlink results are); `rel` may be empty (returns the
 * normalised directory) and may contain leading '/' (collapses).
 */
int arch_path_join_normalize(const char *abs_dir, const char *rel,
                             const char *boundary, char *out,
                             size_t cap);

/*
 * Test vectors (cfg: rootfs = /data/data/com.archbox/rootfs,
 * canonical_root = /data/user/0/com.archbox/rootfs,
 * host_exe = /data/data/com.example/files/guestbin, own_pid = 4242;
 * R = /data/data/com.archbox/rootfs). 20 cases, verified by the
 * staging test harness (README.md has the same table):
 *   #  guest                              host
 *   1  /dev/null                           /dev/null
 *   2  /dev/fd/3                           /proc/self/fd/3
 *   3  /dev/pts/2                          /dev/pts/2
 *   4  /proc/self/exe                      host_exe
 *   5  /proc/thread-self/exe               host_exe
 *   6  /proc/4242/exe                      host_exe
 *   7  /proc/9999/exe                      /proc/9999/exe
 *   8  /proc/self/root/etc/hosts           R/etc/hosts
 *   9  /proc/4242/root                     R
 *  10  /proc/1/cpuinfo                     R/proc/1/cpuinfo
 *  11  /sys/fs/cgroup/system.slice/x       R/run/archbox/cgroup/system.slice/x
 *  12  /android/storage/DCIM/a.jpg         /storage/emulated/0/DCIM/a.jpg
 *  13  /data/user/0/com.archbox/rootfs/etc/hosts   unchanged
 *  14  /data/data/com.archbox/rootfs/etc/hosts     unchanged
 *  15  /etc/hosts                          R/etc/hosts
 *  16  /usr/lib/libc.so                    R/usr/lib/libc.so
 *  17  /run/archbox/cgroup                 R/run/archbox/cgroup
 *  18  /proc/version                       /proc/version
 *  19  /sys/kernel/debug                   /sys/kernel/debug
 *  20  /usr/bin/../lib/x                   R/usr/lib/x
 */

#ifdef __cplusplus
}
#endif

#endif /* ARCHBOX_PATHTRAP_H */
