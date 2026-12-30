#define _GNU_SOURCE 1

#include "sysvshm.h"

#include <errno.h>
#include <pthread.h>
#include <sys/ipc.h>
#include <sys/mman.h>
#include <sys/shm.h>

/*
 * LD_PRELOAD SysV shim for dynamically linked glibc guests.
 *
 * Interposes shmget/shmat/shmctl/shmdt and forwards them straight
 * to the file-backed core in sysvshm.c (linked into the same .so).
 *
 * There is deliberately NO dlsym(RTLD_NEXT, ...) fall-through and
 * no bypass to the kernel's SysV implementation: on the target
 * Android kernels SysV IPC does not exist (CONFIG_SYSVIPC off), so
 * the "real" symbol would only ever answer -1/ENOSYS. Every guest
 * call is emulated. The price: this .so must only be preloaded
 * inside an ArchBox guest (ARCHBOX_ROOT set); on a host Linux box
 * with a working kernel SysV it would shadow it. If ARCHBOX_ROOT
 * is unset at install time the core returns -ENOSYS and these
 * wrappers surface it as -1/ENOSYS (MAP_FAILED for shmat) -- the
 * honest answer, not a silent pass to a kernel that lacks SysV.
 *
 * This is the simpler deployment for dynamic guests: no seccomp,
 * no SIGSYS handler, no struct-ABI translation question (we are
 * compiled against the guest libc's own <sys/shm.h>, so
 * struct shmid_ds layout matches the caller's by construction).
 * The trap.c path (INTEGRATION.md) exists for the cases a preload
 * cannot cover: statically linked guests and setuid-ish guests
 * whose loader ignores LD_PRELOAD. Both paths share sysvshm.c, so
 * a trap-covered process and a shim-covered process attached to
 * the same segment interoperate through the same on-disk files.
 *
 * Recursion: none of the core's internal operations call the libc
 * shm* functions (it uses open/mmap/flock directly), so these
 * interposers cannot recurse into themselves.
 */

static void sysv_shim_install_once(void) {
    /* Failures are not fatal here: each wrapper retries through
     * ensure_installed() and surfaces -ENOSYS if ARCHBOX_ROOT
     * never appears. */
    (void)arch_sysv_install();
}

static pthread_once_t g_install_once = PTHREAD_ONCE_INIT;

static void ensure_installed(void) {
    (void)pthread_once(&g_install_once, sysv_shim_install_once);
    /* pthread_once has fired (normally from the constructor below,
     * before guest threads exist). If it fired while ARCHBOX_ROOT
     * was unset, retry the plain install: concurrent retries only
     * race on writing identical cached values plus mkdir EEXIST,
     * which is benign. */
    if (!arch_sysv_is_installed())
        (void)arch_sysv_install();
}

__attribute__((constructor)) static void arch_sysv_shim_init(void) {
    /* Install eagerly (normal context, pre-main) so the root path
     * and id cache are frozen before any guest thread can race a
     * lazy first shmget(), and before trap.c's filter would make
     * getuid() return fake ids if both are linked together. */
    ensure_installed();
}

/* Translate the core's kernel-style -errno returns to libc style. */
static int libc_ret(int core_rc) {
    if (core_rc < 0) {
        errno = -core_rc;
        return -1;
    }
    return core_rc;
}

int shmget(key_t key, size_t size, int shmflg) {
    ensure_installed();
    return libc_ret(arch_sysv_shmget(key, size, shmflg));
}

void *shmat(int shmid, const void *shmaddr, int shmflg) {
    ensure_installed();
    return arch_sysv_shmat(shmid, shmaddr, shmflg); /* already libc-shaped */
}

int shmctl(int shmid, int cmd, struct shmid_ds *buf) {
    ensure_installed();
    return libc_ret(arch_sysv_shmctl(shmid, cmd, (void *)buf));
}

int shmdt(const void *shmaddr) {
    ensure_installed();
    return libc_ret(arch_sysv_shmdt(shmaddr));
}
