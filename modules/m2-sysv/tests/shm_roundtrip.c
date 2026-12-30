/*
 * Guest device test: SysV shmget/shmat/shmctl/shmdt round-trip.
 *
 * Built for the GUEST (aarch64 glibc/musl), never for the host app.
 * Expects the emulation to be active one of two ways:
 *   LD_PRELOAD=libarchsysvshim.so ./shm_roundtrip [keyfile]
 * or the Tier-0 trap with sysvshm.c linked in (INTEGRATION.md).
 * ARCHBOX_ROOT must point at the guest root in both cases.
 *
 * Covers:
 *   1. IPC_PRIVATE create/write/fork-child-attach/read-back/detach.
 *   2. Keyed create (IPC_CREAT|IPC_EXCL), same-key lookup, -EEXIST
 *      on a second EXCL create, IPC_STAT fields.
 *   3. IPC_RMID while attached: mapping stays usable, a child can
 *      still attach by id, and the last detach unlinks the segment
 *      (subsequent IPC_STAT fails with EINVAL).
 * Exit status 0 = all checks passed; each check prints PASS/FAIL.
 */
#define _GNU_SOURCE 1

#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ipc.h>
#include <sys/mman.h>
#include <sys/shm.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

static int g_failures;

#define CHECK(cond, ...)                                                  \
    do {                                                                  \
        if (cond) {                                                       \
            printf("PASS: ");                                             \
            printf(__VA_ARGS__);                                          \
            putchar('\n');                                                \
        } else {                                                          \
            printf("FAIL: ");                                             \
            printf(__VA_ARGS__);                                          \
            printf(" (errno=%d %s) line %d\n", errno, strerror(errno),    \
                   __LINE__);                                             \
            g_failures++;                                                 \
        }                                                                 \
    } while (0)

/* Child: attach, verify "parent-wrote", overwrite, detach, _exit.
 * Uses _exit so inherited stdio buffers are not flushed twice. */
static void child_roundtrip(int shmid, const char *expect) {
    char *p = (char *)shmat(shmid, NULL, 0);
    if (p == MAP_FAILED) _exit(10);
    if (strcmp(p, expect) != 0) _exit(11);
    strcpy(p, "child-wrote");
    if (shmdt(p) != 0) _exit(12);
    _exit(0);
}

int main(int argc, char **argv) {
    /* ---- 1. IPC_PRIVATE round-trip across fork ---- */
    int id = shmget(IPC_PRIVATE, 4096, IPC_CREAT | 0600);
    CHECK(id >= 0, "shmget(IPC_PRIVATE) id=%d", id);
    if (id < 0) return 1;

    char *p = (char *)shmat(id, NULL, 0);
    CHECK(p != MAP_FAILED, "shmat(private) p=%p", (void *)p);
    if (p == MAP_FAILED) return 1;
    strcpy(p, "parent-wrote");

    pid_t pid = fork();
    CHECK(pid >= 0, "fork pid=%d", (int)pid);
    if (pid == 0) child_roundtrip(id, "parent-wrote"); /* never returns */
    int status = 0;
    CHECK(waitpid(pid, &status, 0) == pid, "waitpid");
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0,
          "child attach/read/write/detach status=0x%x", status);
    CHECK(strcmp(p, "child-wrote") == 0, "parent sees child write: %s", p);

    struct shmid_ds ds;
    memset(&ds, 0, sizeof(ds));
    CHECK(shmctl(id, IPC_STAT, &ds) == 0, "IPC_STAT(private)");
    CHECK(ds.shm_segsz == 4096, "shm_segsz=%zu (want 4096)", ds.shm_segsz);
    CHECK((ds.shm_perm.mode & 0777) == 0600, "mode=%03o (want 600)",
          (unsigned)(ds.shm_perm.mode & 0777));
    CHECK(ds.shm_nattch >= 1, "shm_nattch=%lu (want >=1)", ds.shm_nattch);
    CHECK(ds.shm_perm.uid == (uid_t)geteuid(), "stat uid matches geteuid");

    CHECK(shmdt(p) == 0, "shmdt(private)");
    CHECK(shmctl(id, IPC_RMID, NULL) == 0, "IPC_RMID(private, detached)");
    memset(&ds, 0, sizeof(ds));
    errno = 0;
    CHECK(shmctl(id, IPC_STAT, &ds) == -1 && errno == EINVAL,
          "IPC_STAT after final RMID+detach fails EINVAL");

    /* ---- 2. Keyed segment ---- */
    char keypath[256];
    const char *kp = "/tmp/archbox-shm-key";
    if (argc > 1) kp = argv[1];
    snprintf(keypath, sizeof(keypath), "%s", kp);
    int kfd = open(keypath, O_CREAT | O_RDWR, 0600);
    CHECK(kfd >= 0, "open keyfile %s", keypath);
    key_t key = (kfd >= 0) ? ftok(keypath, 'A') : IPC_PRIVATE;
    CHECK(key != IPC_PRIVATE && key != (key_t)-1, "ftok key=0x%x", key);
    if (kfd >= 0) close(kfd);
    if (key == IPC_PRIVATE || key == (key_t)-1) return 1;

    /* A fresh key with no IPC_CREAT must miss with ENOENT. */
    key_t fresh = ftok(keypath, 'B');
    errno = 0;
    CHECK(fresh != (key_t)-1 && shmget(fresh, 4096, 0600) == -1 &&
              errno == ENOENT,
          "no-create lookup of fresh key fails ENOENT");

    /* Clear any segment leaked by a previous aborted run. */
    int stale = shmget(key, 4096, 0600);
    if (stale >= 0) (void)shmctl(stale, IPC_RMID, NULL);

    int kid = shmget(key, 8192, IPC_CREAT | IPC_EXCL | 0600);
    CHECK(kid >= 0, "shmget(key, IPC_CREAT|IPC_EXCL) id=%d", kid);
    if (kid < 0) return 1;
    errno = 0;
    CHECK(shmget(key, 8192, IPC_CREAT | IPC_EXCL | 0600) == -1 &&
              errno == EEXIST,
          "second EXCL create fails EEXIST");
    CHECK(shmget(key, 8192, 0600) == kid, "plain lookup returns same id");
    errno = 0;
    CHECK(shmget(key, 16384, 0600) == -1 && errno == EINVAL,
          "oversized lookup fails EINVAL");

    char *kp_mem = (char *)shmat(kid, NULL, 0);
    CHECK(kp_mem != MAP_FAILED, "shmat(keyed)");
    if (kp_mem == MAP_FAILED) return 1;
    strcpy(kp_mem, "keyed-data");

    /* ---- 3. RMID while attached ---- */
    CHECK(shmctl(kid, IPC_RMID, NULL) == 0, "IPC_RMID while attached");
    CHECK(strcmp(kp_mem, "keyed-data") == 0,
          "mapping usable after RMID: %s", kp_mem);

    pid = fork();
    CHECK(pid >= 0, "fork2 pid=%d", (int)pid);
    if (pid == 0) child_roundtrip(kid, "keyed-data"); /* attach-by-id post-RMID */
    status = 0;
    CHECK(waitpid(pid, &status, 0) == pid, "waitpid2");
    CHECK(WIFEXITED(status) && WEXITSTATUS(status) == 0,
          "child attach after RMID status=0x%x", status);

    int nid = shmget(key, 8192, IPC_CREAT | IPC_EXCL | 0600);
    CHECK(nid >= 0 && nid != kid,
          "key reusable after RMID: new id=%d old=%d", nid, kid);
    if (nid >= 0) {
        CHECK(shmctl(nid, IPC_RMID, NULL) == 0, "cleanup new keyed segment");
    }

    CHECK(shmdt(kp_mem) == 0, "final shmdt(keyed)");
    memset(&ds, 0, sizeof(ds));
    errno = 0;
    CHECK(shmctl(kid, IPC_STAT, &ds) == -1 && errno == EINVAL,
          "last detach after RMID unlinks segment (EINVAL)");

    printf("%s: %d failure(s)\n", g_failures ? "FAIL" : "PASS", g_failures);
    return g_failures ? 1 : 0;
}
