/*
 * archpty - minimal PTY JNI bridge for the ArchBox guest shell (M0/M3).
 *
 * Library: libarchpty.so
 * JNI class: com.archbox.terminal.NativePty (Kotlin object, see NativePty.kt)
 *
 * Target: Android NDK 27, aarch64-v8a (portable to other ABIs; nothing here
 * is arm64-specific except the asm-generic ioctl numbers used as fallbacks).
 *
 * Threading: every function is a thin syscall wrapper and may be called from
 * any thread, with one exception - readMaster() blocks until data/EOF and
 * must only be called from the dedicated reader thread (see TermSession).
 * waitPid() likewise blocks and must only be called from the waiter thread.
 */
#define _GNU_SOURCE 1

#include <jni.h>

#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#include <android/log.h>

#define LOG_TAG "archpty"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* asm-generic/ioctls.h values (correct for aarch64/arm64 and arm). */
#ifndef TIOCGWINSZ
#define TIOCGWINSZ 0x5413
#endif
#ifndef TIOCSWINSZ
#define TIOCSWINSZ 0x5414
#endif
#ifndef TIOCSCTTY
#define TIOCSCTTY 0x540E
#endif

/* ------------------------------------------------------------------ */
/* helpers                                                            */
/* ------------------------------------------------------------------ */

/* Copy a jstring to a malloc'd char* (modified UTF-8; paths/env are ASCII
 * in practice). Returns NULL on failure. Free with free(). */
static char *dup_jstring(JNIEnv *env, jstring s) {
    if (s == NULL) return NULL;
    const char *utf = (*env)->GetStringUTFChars(env, s, NULL);
    if (utf == NULL) return NULL;
    char *copy = strdup(utf);
    (*env)->ReleaseStringUTFChars(env, s, utf);
    return copy;
}

static void free_charpp(char **arr, int len);

/* Convert a Java String[] to a NULL-terminated char** of strdup'd copies.
 * Returns NULL on failure (and frees partial work). Free with free_charpp(). */
static char **dup_string_array(JNIEnv *env, jobjectArray arr, int *out_len) {
    *out_len = 0;
    if (arr == NULL) return NULL;
    jsize n = (*env)->GetArrayLength(env, arr);
    if (n <= 0) return NULL;
    char **out = (char **)calloc((size_t)n + 1, sizeof(char *));
    if (out == NULL) return NULL;
    for (jsize i = 0; i < n; i++) {
        jobject el = (*env)->GetObjectArrayElement(env, arr, i);
        if (el == NULL) {
            free_charpp(out, (int)i);
            return NULL;
        }
        out[i] = dup_jstring(env, (jstring)el);
        (*env)->DeleteLocalRef(env, el);
        if (out[i] == NULL) {
            free_charpp(out, (int)i);
            return NULL;
        }
    }
    *out_len = (int)n;
    return out;
}

static void free_charpp(char **arr, int len) {
    if (arr == NULL) return;
    for (int i = 0; i < len; i++) free(arr[i]);
    free(arr);
}

/* ------------------------------------------------------------------ */
/* JNI: createPty                                                     */
/*   external fun createPty(): Array<Any>?                            */
/* Returns [Integer(masterFd), String(slaveName)] or null on failure. */
/* The slave name must be kept openable until forkExecOnPty() has     */
/* opened it in the child; the master fd stays owned by the caller.   */
/* ------------------------------------------------------------------ */
JNIEXPORT jobjectArray JNICALL
Java_com_archbox_terminal_NativePty_createPty(JNIEnv *env, jobject thiz) {
    (void)thiz;
    int master = posix_openpt(O_RDWR | O_NOCTTY | O_CLOEXEC);
    if (master < 0) {
        LOGE("posix_openpt: %s", strerror(errno));
        return NULL;
    }
    if (grantpt(master) != 0 || unlockpt(master) != 0) {
        LOGE("grantpt/unlockpt: %s", strerror(errno));
        close(master);
        return NULL;
    }
    char namebuf[128];
    if (ptsname_r(master, namebuf, sizeof(namebuf)) != 0) {
        LOGE("ptsname_r: %s", strerror(errno));
        close(master);
        return NULL;
    }
    /* Default window size so a shell started before the first resize()
     * still queries something sane. TermSession overrides via setWinsize()
     * before exec. */
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = 24;
    ws.ws_col = 80;
    (void)ioctl(master, TIOCSWINSZ, &ws);

    jclass intClass = (*env)->FindClass(env, "java/lang/Integer");
    if (intClass == NULL) {
        close(master);
        return NULL;
    }
    jmethodID valueOf = (*env)->GetStaticMethodID(
        env, intClass, "valueOf", "(I)Ljava/lang/Integer;");
    if (valueOf == NULL) {
        (*env)->DeleteLocalRef(env, intClass);
        close(master);
        return NULL;
    }
    jobject masterObj = (*env)->CallStaticObjectMethod(env, intClass, valueOf, (jint)master);
    (*env)->DeleteLocalRef(env, intClass);
    if (masterObj == NULL) {
        close(master);
        return NULL;
    }
    /* Array<Any> in Kotlin is Object[]; build exactly that (elements are
     * an Integer and a String, both Objects). */
    jclass objectClass = (*env)->FindClass(env, "java/lang/Object");
    if (objectClass == NULL) {
        (*env)->DeleteLocalRef(env, masterObj);
        close(master);
        return NULL;
    }
    jobjectArray result = (*env)->NewObjectArray(env, 2, objectClass, NULL);
    (*env)->DeleteLocalRef(env, objectClass);
    if (result == NULL) {
        (*env)->DeleteLocalRef(env, masterObj);
        close(master);
        return NULL;
    }
    jstring nameStr = (*env)->NewStringUTF(env, namebuf);
    if (nameStr == NULL) {
        (*env)->DeleteLocalRef(env, masterObj);
        (*env)->DeleteLocalRef(env, result);
        close(master);
        return NULL;
    }
    (*env)->SetObjectArrayElement(env, result, 0, masterObj);
    (*env)->SetObjectArrayElement(env, result, 1, nameStr);
    (*env)->DeleteLocalRef(env, masterObj);
    (*env)->DeleteLocalRef(env, nameStr);
    return result;
}

/* ------------------------------------------------------------------ */
/* JNI: forkExecOnPty                                                 */
/*   external fun forkExecOnPty(masterFd: Int, slaveName: String,     */
/*       argv: Array<String>, env: Array<String>, cwd: String): Int   */
/*                                                                    */
/* Forks; in the child: setsid(), open(slave) + TIOCSCTTY so the      */
/* slave becomes the controlling terminal, dup2 slave -> 0/1/2,       */
/* close all other fds, chdir(cwd), execvp(argv[0], argv) with        */
/* env ("KEY=VAL" entries) as the environment.                        */
/*                                                                    */
/* parent: returns the child pid (>0) once exec has succeeded, or -1  */
/* if setup/exec failed (child is reaped before returning). The       */
/* CLOEXEC error pipe makes the parent block only until exec, which   */
/* is ~instant for a valid binary. Do not call from a latency-        */
/* critical path anyway - see TermSession thread rules.               */
/*                                                                    */
/* masterFd is closed in the child (it must not hold the master       */
/* side open, or EOF never arrives); the caller keeps its copy.       */
/*                                                                    */
/* env may be an empty array; a NULL/empty cwd skips chdir().         */
/* argv[0] is searched on the PATH taken from env (execvp), so an     */
/* absolute path is recommended inside a guest rootfs.                */
/* ------------------------------------------------------------------ */
JNIEXPORT jint JNICALL
Java_com_archbox_terminal_NativePty_forkExecOnPty(JNIEnv *env, jobject thiz,
                                                  jint masterFd, jstring slaveName,
                                                  jobjectArray argv, jobjectArray envArr,
                                                  jstring cwd) {
    (void)thiz;
    extern char **environ; /* set in child before execvp */

    char *slavePath = dup_jstring(env, slaveName);
    char *cwdStr = dup_jstring(env, cwd);
    int argc = 0;
    char **argvC = dup_string_array(env, argv, &argc);
    int envc = 0;
    char **envC = NULL;
    if (envArr != NULL) {
        envC = dup_string_array(env, envArr, &envc);
        if (envC == NULL && (*env)->GetArrayLength(env, envArr) > 0) {
            free(slavePath);
            free(cwdStr);
            free_charpp(argvC, argc);
            return -1;
        }
    }
    if (envC == NULL) {
        /* Empty environment: pass a valid empty envp to execvp rather
         * than NULL environ. */
        envC = (char **)calloc(1, sizeof(char *));
    }
    if (slavePath == NULL || argvC == NULL || argc == 0 || argvC[0] == NULL) {
        LOGE("forkExecOnPty: bad arguments");
        free(slavePath);
        free(cwdStr);
        free_charpp(argvC, argc);
        free_charpp(envC, envc);
        return -1;
    }

    int pipefd[2];
    if (pipe2(pipefd, O_CLOEXEC) != 0) {
        LOGE("pipe2: %s", strerror(errno));
        free(slavePath);
        free(cwdStr);
        free_charpp(argvC, argc);
        free_charpp(envC, envc);
        return -1;
    }

    pid_t pid = fork();
    if (pid < 0) {
        LOGE("fork: %s", strerror(errno));
        close(pipefd[0]);
        close(pipefd[1]);
        free(slavePath);
        free(cwdStr);
        free_charpp(argvC, argc);
        free_charpp(envC, envc);
        return -1;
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

        /* Becoming session leader above + first tty open usually makes
         * this the controlling tty already; make it explicit (and fail
         * loudly if the kernel disagrees, e.g. already has a ctty). */
        if (ioctl(slave, TIOCSCTTY, 0) != 0) CHILD_FAIL();

        if (dup2(slave, STDIN_FILENO) < 0) CHILD_FAIL();
        if (dup2(slave, STDOUT_FILENO) < 0) CHILD_FAIL();
        if (dup2(slave, STDERR_FILENO) < 0) CHILD_FAIL();
        if (slave > STDERR_FILENO) close(slave);

        /* Close every inherited fd except the error pipe (write end).
         * Bounded loop: one fork per terminal, cost is trivial. */
        long maxfd = sysconf(_SC_OPEN_MAX);
        if (maxfd < 64) maxfd = 64;
        if (maxfd > 4096) maxfd = 4096;
        for (int fd = 3; fd < maxfd; fd++) {
            if (fd != pipefd[1]) close(fd);
        }

        if (cwdStr != NULL && cwdStr[0] != '\0') {
            if (chdir(cwdStr) != 0) CHILD_FAIL();
        }

        environ = envC; /* NULL -> execvp uses an empty environment */
        execvp(argvC[0], argvC);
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

    free(slavePath);
    free(cwdStr);
    free_charpp(argvC, argc);
    free_charpp(envC, envc);

    if (got == sizeof(childErrno)) {
        /* Setup/exec failed in child; reap it so no zombie is left. */
        int status;
        while (waitpid(pid, &status, 0) < 0 && errno == EINTR) {
        }
        LOGE("forkExecOnPty: child setup/exec failed errno=%d (%s)",
             childErrno, strerror(childErrno));
        return -1;
    }
    return (jint)pid;
}

/* ------------------------------------------------------------------ */
/* JNI: writeMaster                                                   */
/*   external fun writeMaster(fd: Int, bytes: ByteArray): Int         */
/* Returns total bytes written, or -1 on error (EINTR is retried).    */
/* ------------------------------------------------------------------ */
JNIEXPORT jint JNICALL
Java_com_archbox_terminal_NativePty_writeMaster(JNIEnv *env, jobject thiz,
                                                jint fd, jbyteArray bytes) {
    (void)thiz;
    if (fd < 0 || bytes == NULL) return -1;
    jsize len = (*env)->GetArrayLength(env, bytes);
    if (len == 0) return 0;
    jbyte *copy = (*env)->GetByteArrayElements(env, bytes, NULL);
    if (copy == NULL) return -1;

    size_t off = 0;
    int hadError = 0;
    while (off < (size_t)len) {
        ssize_t n = write((int)fd, copy + off, (size_t)len - off);
        if (n < 0) {
            if (errno == EINTR) continue;
            hadError = 1;
            break;
        }
        if (n == 0) break;
        off += (size_t)n;
    }
    (*env)->ReleaseByteArrayElements(env, bytes, copy, JNI_ABORT);
    if (hadError && off == 0) return -1;
    return (jint)off;
}

/* ------------------------------------------------------------------ */
/* JNI: readMaster                                                    */
/*   external fun readMaster(fd: Int, buffer: ByteArray): Int         */
/* Blocking read into buffer. Returns:                                */
/*   >0  bytes read                                                   */
/*   0   EOF (slave side closed)                                      */
/*  -1   error (errno.h EIO on Linux PTY master usually means EOF/hangup) */
/*  -2   EINTR - caller should simply retry                           */
/* ------------------------------------------------------------------ */
JNIEXPORT jint JNICALL
Java_com_archbox_terminal_NativePty_readMaster(JNIEnv *env, jobject thiz,
                                               jint fd, jbyteArray buffer) {
    (void)thiz;
    if (fd < 0 || buffer == NULL) return -1;
    jsize cap = (*env)->GetArrayLength(env, buffer);
    if (cap == 0) return 0;
    jbyte *copy = (*env)->GetByteArrayElements(env, buffer, NULL);
    if (copy == NULL) return -1;

    /* Single attempt: EINTR is reported to the caller as -2 to retry. */
    ssize_t n = read((int)fd, copy, (size_t)cap);

    jint result;
    if (n < 0 && errno == EINTR) {
        result = -2;
    } else if (n < 0) {
        result = -1;
    } else {
        result = (jint)n;
    }
    (*env)->ReleaseByteArrayElements(env, buffer, copy, 0);
    return result;
}

/* ------------------------------------------------------------------ */
/* JNI: setWinsize / getWinsize                                       */
/*   external fun setWinsize(fd: Int, rows: Int, cols: Int): Int      */
/*   external fun getWinsize(fd: Int): IntArray?   // [rows, cols]    */
/* setWinsize uses TIOCSWINSZ; the kernel then sends SIGWINCH to the  */
/* foreground process group of the slave. Returns 0 ok, -1 error.     */
/* ------------------------------------------------------------------ */
JNIEXPORT jint JNICALL
Java_com_archbox_terminal_NativePty_setWinsize(JNIEnv *env, jobject thiz,
                                               jint fd, jint rows, jint cols) {
    (void)env;
    (void)thiz;
    if (fd < 0 || rows <= 0 || cols <= 0 || rows > 10000 || cols > 10000) return -1;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)rows;
    ws.ws_col = (unsigned short)cols;
    return ioctl((int)fd, TIOCSWINSZ, &ws) == 0 ? 0 : -1;
}

JNIEXPORT jintArray JNICALL
Java_com_archbox_terminal_NativePty_getWinsize(JNIEnv *env, jobject thiz, jint fd) {
    (void)thiz;
    if (fd < 0) return NULL;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    if (ioctl((int)fd, TIOCGWINSZ, &ws) != 0) return NULL;
    jintArray out = (*env)->NewIntArray(env, 2);
    if (out == NULL) return NULL;
    jint vals[2] = {(jint)ws.ws_row, (jint)ws.ws_col};
    (*env)->SetIntArrayRegion(env, out, 0, 2, vals);
    return out;
}

/* ------------------------------------------------------------------ */
/* JNI: closeFd / kill / waitPid                                      */
/*   external fun closeFd(fd: Int): Int                               */
/*   external fun kill(pid: Int, sig: Int): Int                       */
/*   external fun waitPid(pid: Int): Int                              */
/* waitPid blocks. Returns the exit code if the child exited normally,*/
/* 128+signo if it was killed by a signal (shell convention), or -1 on*/
/* error (e.g. ECHILD - already reaped).                              */
/* ------------------------------------------------------------------ */
JNIEXPORT jint JNICALL
Java_com_archbox_terminal_NativePty_closeFd(JNIEnv *env, jobject thiz, jint fd) {
    (void)env;
    (void)thiz;
    if (fd < 0) return -1;
    return close((int)fd) == 0 ? 0 : -1;
}

JNIEXPORT jint JNICALL
Java_com_archbox_terminal_NativePty_kill(JNIEnv *env, jobject thiz, jint pid, jint sig) {
    (void)env;
    (void)thiz;
    if (pid <= 0) return -1;
    return kill((pid_t)pid, (int)sig) == 0 ? 0 : -1;
}

JNIEXPORT jint JNICALL
Java_com_archbox_terminal_NativePty_waitPid(JNIEnv *env, jobject thiz, jint pid) {
    (void)env;
    (void)thiz;
    if (pid <= 0) return -1;
    int status = 0;
    pid_t r;
    do {
        r = waitpid((pid_t)pid, &status, 0);
    } while (r < 0 && errno == EINTR);
    if (r < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}
