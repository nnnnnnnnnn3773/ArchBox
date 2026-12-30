/*
 * archptyguest - guest-mainline PTY exec: run a guest program under the
 * guest's own dynamic linker instead of exec'ing a host binary directly.
 *
 * Derived from modules/terminal/native/pty.c (same child setup, same
 * CLOEXEC error pipe, same log tag "archpty"). Deliberately additive:
 * this file contains ONLY the guest entry point plus its own static
 * helpers, so it can be linked as a standalone libarchptyguest.so OR
 * added to the existing libarchpty sources alongside pty.c without
 * duplicate JNI symbols. It does not replace pty.c's createPty /
 * readMaster / writeMaster / setWinsize etc. - the caller still uses
 * NativePty (libarchpty) for those.
 *
 * JNI class: com.archbox.terminal.GuestPtyLauncher (GuestPtyLauncher.kt).
 * Canonical symbol matches that object; a NativePty_-prefixed alias of
 * the same implementation is also exported (see bottom of file).
 *
 * Target: Android NDK 27, C11, aarch64-v8a. The guest ld-linux path is
 * aarch64-specific by construction; the host app must run aarch64 too.
 */
#define _GNU_SOURCE 1

#include <jni.h>

#include <errno.h>
#include <fcntl.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <unistd.h>

#include <android/log.h>

#define LOG_TAG "archpty"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* asm-generic/ioctls.h value (correct for aarch64/arm64 and arm). */
#ifndef TIOCSCTTY
#define TIOCSCTTY 0x540E
#endif

/*
 * Optional archloader trap hook. If a library linked into this .so (now
 * or later) defines guestTrapInstall(), it is called in the forked child
 * immediately before execve() - after setsid/TIOCSCTTY/dup2/fd cleanup/
 * chdir, so the child state is final. Undefined weak symbol => no-op:
 * linking works unchanged with no trap present.
 *
 * Contract for a future definition: post-fork, pre-exec context - keep
 * it to async-signal-safe work, do not use JNIEnv or allocate Java refs
 * (invalid/unsafe after fork in a multithreaded process).
 */
/* Integrated: loader/trap.c is linked into libarchpty, providing
 * arch_trap_install(log_fd). Weak so the lib still links standalone. */
__attribute__((weak)) int arch_trap_install(int log_fd);

/* ------------------------------------------------------------------ */
/* helpers (static copies of pty.c's, guest_-prefixed; file-scope, so  */
/* linking this file next to pty.c cannot clash)                       */
/* ------------------------------------------------------------------ */

/* Copy a jstring to a malloc'd char* (modified UTF-8; paths are ASCII
 * in practice). Returns NULL on failure. Free with free(). */
static char *guest_dup_jstring(JNIEnv *env, jstring s) {
    if (s == NULL) return NULL;
    const char *utf = (*env)->GetStringUTFChars(env, s, NULL);
    if (utf == NULL) return NULL;
    char *copy = strdup(utf);
    (*env)->ReleaseStringUTFChars(env, s, utf);
    return copy;
}

static void guest_free_charpp(char **arr, int len) {
    if (arr == NULL) return;
    for (int i = 0; i < len; i++) free(arr[i]);
    free(arr);
}

/* Convert a Java String[] to a NULL-terminated char** of strdup'd copies.
 * Returns NULL on failure (and frees partial work) or for a NULL/empty
 * array (len 0). Free with guest_free_charpp(). */
static char **guest_dup_string_array(JNIEnv *env, jobjectArray arr, int *out_len) {
    *out_len = 0;
    if (arr == NULL) return NULL;
    jsize n = (*env)->GetArrayLength(env, arr);
    if (n <= 0) return NULL;
    char **out = (char **)calloc((size_t)n + 1, sizeof(char *));
    if (out == NULL) return NULL;
    for (jsize i = 0; i < n; i++) {
        jobject el = (*env)->GetObjectArrayElement(env, arr, i);
        if (el == NULL) {
            guest_free_charpp(out, (int)i);
            return NULL;
        }
        out[i] = guest_dup_jstring(env, (jstring)el);
        (*env)->DeleteLocalRef(env, el);
        if (out[i] == NULL) {
            guest_free_charpp(out, (int)i);
            return NULL;
        }
    }
    *out_len = (int)n;
    return out;
}

/* Strip trailing '/'s in place, keeping at least "/" itself. */
static void guest_strip_trailing_slashes(char *p) {
    size_t n = strlen(p);
    while (n > 1 && p[n - 1] == '/') p[--n] = '\0';
}

/* Join a normalised rootfs path with an absolute suffix ("/lib/...").
 * Root "/" yields the suffix unchanged. Free with free(). */
static char *guest_join_rootfs(const char *root, const char *suffix_abs) {
    if (root[0] == '/' && root[1] == '\0') return strdup(suffix_abs);
    size_t need = strlen(root) + strlen(suffix_abs) + 1;
    char *out = (char *)malloc(need);
    if (out == NULL) return NULL;
    strcpy(out, root);
    strcat(out, suffix_abs);
    return out;
}

/* ------------------------------------------------------------------ */
/* JNI: forkExecGuestOnPty                                              */
/*   external fun forkExecGuestOnPty(masterFd: Int, slaveName: String,  */
/*       rootfsPath: String, guestProgramAbsPath: String,               */
/*       args: Array<String>, env: Array<String>,                       */
/*       cwdHostPath: String): Int                                      */
/*                                                                      */
/* Builds and execs, in the child:                                    */
/*   <rootfs>/lib/ld-linux-aarch64.so.1 --library-path                  */
/*       <rootfs>/usr/lib:<rootfs>/lib <rootfs><guestProgram> args...  */
/*                                                                      */
/* rootfsPath: absolute HOST path of the guest rootfs (trailing '/'s   */
/* are stripped). guestProgramAbsPath: absolute path INSIDE the guest */
/* (must start with '/', e.g. "/usr/bin/bash"); its guest argv[0] is   */
/* synthesised by ld-linux from that host path - args excludes it.     */
/*                                                                      */
/* Child setup is identical to pty.c's forkExecOnPty: close master,    */
/* setsid(), open slave, TIOCSCTTY, dup2 slave -> 0/1/2, close other   */
/* fds, chdir(cwdHostPath), guestTrapInstall() if linked, then        */
/* execve(ldLinux, argv, env). execve (not execvp): argv[0] is an      */
/* absolute host path, so no PATH search is wanted or performed.       */
/*                                                                      */
/* cwdHostPath is a HOST directory the child chdir()s into before exec;*/
/* empty/NULL inherits. There is no chroot/mount-namespace change     */
/* here - see README-INTEGRATION.md "Limitations".                    */
/*                                                                      */
/* env is "KEY=value" entries (empty/NULL = empty environment).        */
/* Parent returns pid (>0) once exec succeeded, or -1 if setup/exec    */
/* failed (child reaped first, no zombie) - same CLOEXEC pipe as pty.c.*/
/* ------------------------------------------------------------------ */
JNIEXPORT jint JNICALL
Java_com_archbox_terminal_GuestPtyLauncher_forkExecGuestOnPty(
        JNIEnv *env, jobject thiz, jint masterFd, jstring slaveName,
        jstring rootfsPath, jstring guestProgramAbsPath, jobjectArray args,
        jobjectArray envArr, jstring cwdHostPath) {
    (void)thiz;

    char *slavePath = NULL;
    char *cwdStr = NULL;
    char *rootfs = NULL;
    char *guestProg = NULL;
    char *ldPath = NULL;
    char *libraryPath = NULL;
    char *progHostPath = NULL;
    char *libraryPathOpt = NULL;
    char **guestArgv = NULL; /* owns no strings except via pointers below */
    int argc = 0;
    char **argsC = NULL;
    int envc = 0;
    char **envC = NULL;
    jint result = -1;

    slavePath = guest_dup_jstring(env, slaveName);
    cwdStr = guest_dup_jstring(env, cwdHostPath);
    rootfs = guest_dup_jstring(env, rootfsPath);
    guestProg = guest_dup_jstring(env, guestProgramAbsPath);

    if (args != NULL) {
        argsC = guest_dup_string_array(env, args, &argc);
        if (argsC == NULL && (*env)->GetArrayLength(env, args) > 0) goto done;
    }
    if (envArr != NULL) {
        envC = guest_dup_string_array(env, envArr, &envc);
        if (envC == NULL && (*env)->GetArrayLength(env, envArr) > 0) goto done;
    }
    if (envC == NULL) {
        /* Empty environment: a valid empty envp for execve. */
        envC = (char **)calloc(1, sizeof(char *));
        if (envC == NULL) goto done;
    }
    if (slavePath == NULL || rootfs == NULL || guestProg == NULL ||
        rootfs[0] != '/' || guestProg[0] != '/' || guestProg[1] == '\0') {
        LOGE("forkExecGuestOnPty: bad arguments rootfs=%s guestProg=%s",
             rootfs != NULL ? rootfs : "(null)",
             guestProg != NULL ? guestProg : "(null)");
        goto done;
    }
    guest_strip_trailing_slashes(rootfs);

    /* ---- build the ld-linux argv (guest_program = last fixed slot) ---- */
    ldPath = guest_join_rootfs(rootfs, "/lib/ld-linux-aarch64.so.1");
    progHostPath = guest_join_rootfs(rootfs, guestProg);
    {
        char *usrLib = guest_join_rootfs(rootfs, "/usr/lib");
        char *libDir = guest_join_rootfs(rootfs, "/lib");
        if (usrLib != NULL && libDir != NULL) {
            size_t need = strlen(usrLib) + 1 + strlen(libDir) + 1;
            libraryPath = (char *)malloc(need);
            if (libraryPath != NULL) {
                strcpy(libraryPath, usrLib);
                strcat(libraryPath, ":");
                strcat(libraryPath, libDir);
            }
        }
        free(usrLib);
        free(libDir);
    }
    libraryPathOpt = strdup("--library-path");
    guestArgv = (char **)calloc((size_t)argc + 5, sizeof(char *));
    if (ldPath == NULL || progHostPath == NULL || libraryPath == NULL ||
        libraryPathOpt == NULL || guestArgv == NULL) {
        LOGE("forkExecGuestOnPty: out of memory building guest argv");
        goto done;
    }
    guestArgv[0] = ldPath;
    guestArgv[1] = libraryPathOpt;
    guestArgv[2] = libraryPath;
    guestArgv[3] = progHostPath;
    for (int i = 0; i < argc; i++) guestArgv[4 + i] = argsC[i];
    guestArgv[4 + argc] = NULL;

    int pipefd[2];
    if (pipe2(pipefd, O_CLOEXEC) != 0) {
        LOGE("pipe2: %s", strerror(errno));
        goto done;
    }

    pid_t pid = fork();
    if (pid < 0) {
        LOGE("fork: %s", strerror(errno));
        close(pipefd[0]);
        close(pipefd[1]);
        goto done;
    }

    if (pid == 0) {
        /* ---- child ---- */
        close(pipefd[0]);

#define CHILD_FAIL()                                                  \
        do {                                                          \
            int e_ = errno;                                           \
            ssize_t w_ = write(pipefd[1], &e_, sizeof(e_));           \
            (void)w_;                                                 \
            _exit(126);                                               \
        } while (0)

        if (masterFd >= 0) close((int)masterFd);

        if (setsid() < 0) CHILD_FAIL();

        int slave = open(slavePath, O_RDWR);
        if (slave < 0) CHILD_FAIL();

        if (ioctl(slave, TIOCSCTTY, 0) != 0) CHILD_FAIL();

        if (dup2(slave, STDIN_FILENO) < 0) CHILD_FAIL();
        if (dup2(slave, STDOUT_FILENO) < 0) CHILD_FAIL();
        if (dup2(slave, STDERR_FILENO) < 0) CHILD_FAIL();
        if (slave > STDERR_FILENO) close(slave);

        /* Close every inherited fd except the error pipe (write end). */
        long maxfd = sysconf(_SC_OPEN_MAX);
        if (maxfd < 64) maxfd = 64;
        if (maxfd > 4096) maxfd = 4096;
        for (int fd = 3; fd < maxfd; fd++) {
            if (fd != pipefd[1]) close(fd);
        }

        if (cwdStr != NULL && cwdStr[0] != '\0') {
            if (chdir(cwdStr) != 0) CHILD_FAIL();
        }

        /* archloader trap, if linked in (weak symbol: no-op otherwise). */
        if (arch_trap_install != NULL) arch_trap_install(2);

        execve(ldPath, guestArgv, envC);
        CHILD_FAIL();
#undef CHILD_FAIL
    }

    /* ---- parent ---- */
    close(pipefd[1]);
    int childErrno = 0;
    ssize_t nread;
    char *dst = (char *)&childErrno;
    size_t got = 0;
    do {
        nread = read(pipefd[0], dst + got, sizeof(childErrno) - got);
        if (nread > 0) got += (size_t)nread;
    } while ((nread > 0 && got < sizeof(childErrno)) ||
             (nread < 0 && errno == EINTR));
    close(pipefd[0]);

    if (got == sizeof(childErrno)) {
        /* Setup/exec failed in child; reap it so no zombie is left. */
        int status;
        while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {
        }
        LOGE("forkExecGuestOnPty: child setup/exec failed errno=%d (%s) ld=%s prog=%s",
             childErrno, strerror(childErrno), ldPath, progHostPath);
    } else {
        result = (jint)pid;
    }

done:
    free(slavePath);
    free(cwdStr);
    free(rootfs);
    free(guestProg);
    free(ldPath);
    free(libraryPath);
    free(progHostPath);
    free(libraryPathOpt);
    free(guestArgv);
    guest_free_charpp(argsC, argc);
    guest_free_charpp(envC, envc);
    return result;
}

/*
 * Alias with the NativePty_-prefixed JNI name. GuestPtyLauncher.kt's
 * external fun resolves through the canonical GuestPtyLauncher_ symbol
 * above; this alias keeps the same entry point reachable if a future
 * refactor binds it from a NativePty class, at zero extra logic.
 */
JNIEXPORT jint JNICALL
Java_com_archbox_terminal_NativePty_forkExecGuestOnPty(
        JNIEnv *env, jobject thiz, jint masterFd, jstring slaveName,
        jstring rootfsPath, jstring guestProgramAbsPath, jobjectArray args,
        jobjectArray envArr, jstring cwdHostPath) {
    return Java_com_archbox_terminal_GuestPtyLauncher_forkExecGuestOnPty(
        env, thiz, masterFd, slaveName, rootfsPath, guestProgramAbsPath,
        args, envArr, cwdHostPath);
}
