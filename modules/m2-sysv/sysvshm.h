#ifndef ARCHBOX_SYSVSHM_H
#define ARCHBOX_SYSVSHM_H

/*
 * File-backed SysV shared memory emulation (clean-room, from SysV IPC
 * semantics as documented in shmget(2)/shmat(2)/shmctl(2)/shmdt(2)).
 *
 * Android kernels are built without CONFIG_SYSVIPC, so a guest X11
 * client using MIT-SHM (XShmAttach) dies with ENOSYS on its first
 * shmget(). This module emulates the four SysV calls on top of plain
 * files under $ARCHBOX_ROOT/dev/shm/:
 *
 *   .sysv-<id>            segment data (ftruncate()d to segment size)
 *   .sysv-<id>.meta       key/uid/gid/mode/maker/last/removed/created
 *   .sysv-<id>.pid        maker pid (duplicate of .meta maker=, for
 *                         tooling that only wants the pid)
 *   .sysv-<id>.ref        attachment refcount, updated under flock()
 *   .sysv-k<8 hex digits> key -> id index, claimed with O_EXCL
 *   .sysv-seq             next-id counter, updated under flock()
 *
 * Two front-ends share this one core:
 *   - sysv_shim.c (LD_PRELOAD): normal-context libc-shaped wrappers.
 *   - trap.c integration (see INTEGRATION.md): the Tier-0 seccomp
 *     SIGSYS handler calls the arch_sysv_* entry points below.
 *
 * Return convention of the core (arch_sysv_*) is the KERNEL one, not
 * the libc one: success value (>= 0) or -errno. That is exactly what
 * trap.c plants in x0 for a trapped syscall, so the dispatcher needs
 * no translation. The two exceptions are documented per-function:
 * arch_sysv_shmat() is libc-shaped (MAP_FAILED + errno) because the
 * task/API contract asks for void*, and arch_sysv_shmat_raw() is its
 * kernel-shaped twin for the trap dispatcher.
 *
 * Handler-context contract: arch_sysv_shmget/shmat/shmctl/shmdt are
 * written to be callable from trap.c's SIGSYS handler. They use no
 * malloc, no stdio, no getenv, no locks held across calls, and no
 * snprintf (hand-rolled decimal/hex formatting, like trap.c). They
 * DO issue real syscalls (open/mmap/munmap/flock/ftruncate/unlink/
 * stat) -- none of those numbers is in trap.c's kTrapNrs[], so they
 * pass straight through the filter to the kernel and cannot re-trap.
 * That deliberately stretches Tier-0's "pure integer work" handler
 * rule; see README.md "Handler-context safety" for the full argument.
 * arch_sysv_install*() and arch_sysv_sweep_dead_makers() are NORMAL
 * context only (getenv/mkdir/opendir/kill) and must never run in the
 * handler.
 */

#include <stddef.h>
#include <sys/types.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Creation mode used when the caller passes no permission bits in
 * shmflg (and reported by IPC_STAT for such segments). */
#define ARCH_SYSV_DEFAULT_MODE 0600

/* Per-process attach-table size (shmdt() lookup table). */
#define ARCH_SYSV_MAX_ATTACH 64

/* Largest creatable segment. The backing file is sparse until
 * touched, so this is a sanity cap, not a storage reservation. */
#define ARCH_SYSV_MAX_SEGSZ (256u * 1024u * 1024u)

/* Allocation bound for the monotonic id space; the persisted seq
 * counter wraps (and rescans for a free O_EXCL slot) past this. */
#define ARCH_SYSV_ID_MAX 2000000000

/*
 * Weak Tier-0 providers. trap.c as integrated today keeps its fake
 * ids in file-static variables (g_ruid/g_euid/...) with NO exported
 * getter -- verified against E:\linux arm\app\src\main\cpp\loader\
 * trap.c. INTEGRATION.md patch 4 adds strong definitions:
 *   uid_t arch_trap_fake_euid(void) { return (uid_t)g_euid; }
 *   uid_t arch_trap_fake_egid(void) { return (uid_t)g_egid; }
 * Until that lands these stay weak-undefined and the core falls back
 * to the uid/gid cached by arch_sysv_install() (getuid()/getgid()
 * taken in normal context, before the seccomp filter is installed),
 * and only as a last resort to a fresh getuid()/getgid() call which
 * must never be reached from the trap handler when installed
 * properly (getuid IS a trapped nr; see README).
 */
#if defined(__GNUC__) && defined(__ELF__)
uid_t arch_trap_fake_euid(void) __attribute__((weak));
uid_t arch_trap_fake_egid(void) __attribute__((weak));
#endif

/* ---- normal-context setup (NOT handler-safe) ---- */

/*
 * Cache $ARCHBOX_ROOT and create $ARCHBOX_ROOT/dev/shm (0700).
 * Idempotent: a second call after success is a no-op returning 0,
 * so the shim constructor, the trap install path, and lazy first
 * use in sysv_shim.c can all call it in any order.
 * Returns 0 on success, -1 with errno set (ENOENT if ARCHBOX_ROOT
 * is unset/empty) otherwise. Must be called before trap.c installs
 * its seccomp filter for the getuid()/getgid() cache to capture the
 * real host ids; the weak fake-id getters win over the cache at
 * runtime regardless of order once trap.c provides them.
 */
int arch_sysv_install(void);

/* Same, with an explicit root (host tests, device-test harness). */
int arch_sysv_install_with_root(const char *root);

/* Non-zero once install succeeded (root path is cached and may be
 * read from handler context). */
int arch_sysv_is_installed(void);

/*
 * Reclaim segments whose maker process is dead AND whose refcount
 * is zero (orphan data files with no .meta are reclaimed too).
 * NORMAL CONTEXT ONLY (opendir/readdir/kill). Returns the number
 * of segments removed, or -1 with errno set. Maker-death alone is
 * NOT enough: a live attachment by another process (e.g. the X
 * server) keeps the segment -- matching SysV, where segments
 * outlive their creator until IPC_RMID + last detach.
 */
int arch_sysv_sweep_dead_makers(void);

/* ---- core emulation (handler-safe per header contract) ---- */

/*
 * int -entry: segment id >= 0 on success, -errno otherwise.
 * key == IPC_PRIVATE (0) always creates. For other keys the
 * .sysv-k<key> index is authoritative: found+live returns the
 * existing id (-EEXIST if IPC_CREAT|IPC_EXCL, -EINVAL if size
 * exceeds the segment, -EACCES on permission); not found creates
 * only with IPC_CREAT (-ENOENT without). A segment marked
 * IPC_RMID-removed is invisible to key lookup and a fresh segment
 * is created in its place.
 */
int arch_sysv_shmget(key_t key, size_t size, int shmflg);

/*
 * void* entry: attached address on success, MAP_FAILED with errno
 * set on failure (libc convention, for sysv_shim.c and direct
 * callers). shmaddr handling: NULL = kernel choice; non-NULL
 * without SHM_RND must be page-aligned (4096 granularity assumed)
 * and attaches exactly there (MAP_FIXED); with SHM_RND it is a
 * hint. SHM_REMAP is rejected -EINVAL (documented divergence);
 * SHM_EXEC is accepted and ignored. Attach increments the
 * on-disk refcount before mmap and rolls back on failure.
 */
void *arch_sysv_shmat(int shmid, const void *shmaddr, int shmflg);

/*
 * long entry: (long)attached-address on success, -errno on
 * failure. This is the form trap.c's dispatcher must call (the
 * value is planted verbatim into x0); addresses are < 2^47 on
 * aarch64 user space so the sign convention cannot alias -errno.
 */
long arch_sysv_shmat_raw(int shmid, const void *shmaddr, int shmflg);

/*
 * 0 on success, -errno otherwise.
 *   IPC_STAT: fills struct shmid_ds (mode/uid/gid from .meta,
 *             shm_segsz from fstat, nattch from .ref, cpid=maker,
 *             lpid=last attach/detach pid, atime/ctime from fstat,
 *             dtime=mtime iff removed else 0).
 *   IPC_SET:  validated no-op (exists check + owner/root check,
 *             changes nothing -- documented divergence).
 *   IPC_RMID: sets removed=1 in .meta, unlinks the key index,
 *             and unlinks data/.meta/.ref only when the refcount
 *             is already 0; otherwise the last shmdt() unlinks.
 *   IPC_INFO/SHM_INFO/SHM_STAT/SHM_LOCK/SHM_UNLOCK: -ENOSYS.
 *   anything else: -EINVAL. Missing id: -EINVAL (kernel: the id
 *   is invalid, distinct from shmget's -ENOENT key miss).
 */
int arch_sysv_shmctl(int shmid, int cmd, void *buf);

/*
 * 0 on success, -errno otherwise. Looks the address up in the
 * per-process attach table, munmaps it, decrements the on-disk
 * refcount, and performs the deferred unlink if this was the
 * last detach of a removed segment. Unknown address: -EINVAL.
 */
int arch_sysv_shmdt(const void *shmaddr);

#ifdef __cplusplus
}
#endif

#endif /* ARCHBOX_SYSVSHM_H */
