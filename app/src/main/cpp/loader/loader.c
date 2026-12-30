#define _GNU_SOURCE 1

#include "loader.h"

#include "trap.h"

#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <limits.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

/* ------------------------------------------------------------------ */
/* small helpers                                                       */
/* ------------------------------------------------------------------ */

static _Thread_local int g_last_error;

int arch_last_error(void) {
    return g_last_error;
}

static int record_errno(int e) {
    g_last_error = e;
    errno = e;
    return -1;
}

/* "<root>/suffix" where root has no trailing '/' (root "/" -> "" + suffix). */
static char *join_root(const char *root_norm, const char *suffix_abs) {
    size_t rl = strlen(root_norm);
    if (rl == 1 && root_norm[0] == '/') {
        rl = 0;
    }
    char *out = malloc(rl + strlen(suffix_abs) + 1);
    if (!out) {
        return NULL;
    }
    memcpy(out, root_norm, rl);
    strcpy(out + rl, suffix_abs);
    return out;
}

static char *dup_normalised_root(const char *path) {
    char *out = strdup(path);
    if (!out) {
        return NULL;
    }
    size_t n = strlen(out);
    while (n > 1 && out[n - 1] == '/') {
        out[--n] = '\0';
    }
    return out;
}

/* ------------------------------------------------------------------ */
/* owned string vector + env construction (parent side, before fork)   */
/* ------------------------------------------------------------------ */

typedef struct {
    char **items;
    size_t len;
    size_t cap;
} strvec_t;

static void strvec_free(strvec_t *v) {
    for (size_t i = 0; i < v->len; i++) {
        free(v->items[i]);
    }
    free(v->items);
    v->items = NULL;
    v->len = 0;
    v->cap = 0;
}

static int strvec_push_owned(strvec_t *v, char *s) {
    if (v->len + 1 >= v->cap) { /* keep one spare slot for the NULL terminator */
        size_t nc = v->cap ? v->cap * 2 : 16;
        char **p = realloc(v->items, nc * sizeof(*p));
        if (!p) {
            return -1;
        }
        v->items = p;
        v->cap = nc;
    }
    v->items[v->len++] = s;
    v->items[v->len] = NULL;
    return 0;
}

static int env_index(const strvec_t *v, const char *key, size_t klen) {
    for (size_t i = 0; i < v->len; i++) {
        if (strncmp(v->items[i], key, klen) == 0 && v->items[i][klen] == '=') {
            return (int)i;
        }
    }
    return -1;
}

static const char *env_value(const strvec_t *v, const char *key) {
    int i = env_index(v, key, strlen(key));
    return i >= 0 ? v->items[i] + strlen(key) + 1 : NULL;
}

/* Set KEY=value (key/val are not NUL-terminated slices). Replaces existing. */
static int env_set_n(strvec_t *v, const char *key, size_t klen,
                     const char *val, size_t vlen) {
    char *s = malloc(klen + 1 + vlen + 1);
    if (!s) {
        return -1;
    }
    memcpy(s, key, klen);
    s[klen] = '=';
    memcpy(s + klen + 1, val, vlen);
    s[klen + 1 + vlen] = '\0';

    int at = env_index(v, key, klen);
    if (at >= 0) {
        free(v->items[at]);
        v->items[at] = s;
        return 0;
    }
    if (strvec_push_owned(v, s) != 0) {
        free(s);
        return -1;
    }
    return 0;
}

static int env_set(strvec_t *v, const char *key, const char *val) {
    return env_set_n(v, key, strlen(key), val, strlen(val));
}

/* One caller pair: "KEY=value", or bare "KEY" meaning KEY= (empty). */
static int env_set_pair(strvec_t *v, const char *pair) {
    const char *eq = strchr(pair, '=');
    if (eq) {
        return env_set_n(v, pair, (size_t)(eq - pair), eq + 1, strlen(eq + 1));
    }
    return env_set(v, pair, "");
}

static int env_has(const strvec_t *v, const char *key) {
    return env_index(v, key, strlen(key)) >= 0;
}

/*
 * Minimal inheritance: a short whitelist from the app environment, then the
 * caller pairs (override), then archbox defaults for anything still unset.
 * Host PATH/HOME/etc. are deliberately not inherited: they are Android
 * paths and meaningless (or harmful) inside the guest.
 */
static int build_env(strvec_t *out, const char *root_norm,
                     const char *const *env_pairs, size_t nenv) {
    static const char *const inherit[] = {
        "LANG", "LC_ALL", "TZ", "TERM", "ARCHBOX_TRAP_LOG_FD", NULL,
    };
    for (size_t i = 0; inherit[i]; i++) {
        const char *val = getenv(inherit[i]);
        if (val && env_set(out, inherit[i], val) != 0) {
            return -1;
        }
    }
    for (size_t i = 0; i < nenv; i++) {
        if (env_set_pair(out, env_pairs[i]) != 0) {
            return -1;
        }
    }

    /* rootfs_path is authoritative for ARCHBOX_ROOT; overrides any pair. */
    if (env_set(out, "ARCHBOX_ROOT", root_norm) != 0) {
        return -1;
    }

    if (!env_has(out, "PATH")) {
        char *def;
        size_t need = strlen(root_norm) * 2 + 32;
        def = malloc(need);
        if (!def) return -1;
        snprintf(def, need, "%s/usr/bin:%s/bin:/usr/bin:/bin",
                 root_norm, root_norm);
        int rc = env_set(out, "PATH", def);
        free(def);
        if (rc != 0) return -1;
    }
    if (!env_has(out, "LD_LIBRARY_PATH")) {
        size_t need = strlen(root_norm) * 2 + 24;
        char *def = malloc(need);
        if (!def) return -1;
        snprintf(def, need, "%s/usr/lib:%s/lib", root_norm, root_norm);
        int rc = env_set(out, "LD_LIBRARY_PATH", def);
        free(def);
        if (rc != 0) return -1;
    }
    if (!env_has(out, "HOME")) {
        char *def = join_root(root_norm, "/root");
        if (!def) return -1;
        int rc = env_set(out, "HOME", def);
        free(def);
        if (rc != 0) return -1;
    }
    return 0;
}

static int parse_trap_log_fd(const strvec_t *env) {
    const char *v = env_value(env, "ARCHBOX_TRAP_LOG_FD");
    if (!v || !*v) {
        return STDERR_FILENO;
    }
    char *end = NULL;
    long n = strtol(v, &end, 10);
    if (end == v || *end != '\0' || n < 0 || n > INT_MAX) {
        return STDERR_FILENO;
    }
    return (int)n;
}

static int dup_at_least_3(int fd) {
    return fcntl(fd, F_DUPFD_CLOEXEC, 3);
}

/* ------------------------------------------------------------------ */
/* core exec                                                           */
/* ------------------------------------------------------------------ */

pid_t arch_exec_guest(const char *rootfs_path,
                      const char *program_abs_path_in_guest,
                      const char *const *args, size_t nargs,
                      const char *const *env_pairs, size_t nenv,
                      int stdin_fd, int stdout_fd, int stderr_fd) {
    g_last_error = 0;

    if (!rootfs_path || !*rootfs_path || !program_abs_path_in_guest ||
        !*program_abs_path_in_guest || (nargs > 0 && !args) ||
        (nenv > 0 && !env_pairs)) {
        return (pid_t)record_errno(EINVAL);
    }

    char *root_norm = NULL;
    char *prog_abs = NULL;
    char *prog_host = NULL;
    char *ld_path = NULL;
    char *lib_path = NULL;
    char **argv = NULL;
    strvec_t env = {0};
    int in_dup = -1, out_dup = -1, err_dup = -1;
    int errpipe[2] = {-1, -1};
    pid_t pid;
    int saved_errno = 0;

#define FAIL(e)          \
    do {                 \
        saved_errno = (e); \
        goto fail;           \
    } while (0)

    root_norm = dup_normalised_root(rootfs_path);
    if (!root_norm) FAIL(ENOMEM);

    if (program_abs_path_in_guest[0] == '/') {
        prog_abs = strdup(program_abs_path_in_guest);
    } else {
        size_t n = strlen(program_abs_path_in_guest);
        prog_abs = malloc(n + 2);
        if (prog_abs) {
            prog_abs[0] = '/';
            memcpy(prog_abs + 1, program_abs_path_in_guest, n + 1);
        }
    }
    if (!prog_abs) FAIL(ENOMEM);

    prog_host = join_root(root_norm, prog_abs);
    ld_path = join_root(root_norm, "/lib/ld-linux-aarch64.so.1");
    if (!prog_host || !ld_path) FAIL(ENOMEM);

    {
        size_t need = strlen(root_norm) * 2 + 24;
        lib_path = malloc(need);
        if (!lib_path) FAIL(ENOMEM);
        snprintf(lib_path, need, "%s/usr/lib:%s/lib", root_norm, root_norm);
    }

    /* Fail before fork when the interpreter / program clearly is not there. */
    if (access(ld_path, X_OK) != 0) FAIL(errno);
    if (access(prog_host, X_OK) != 0) FAIL(errno);

    if (build_env(&env, root_norm, env_pairs, nenv) != 0) FAIL(ENOMEM);
    int trap_log_fd = parse_trap_log_fd(&env);

    /* argv: ld.so --library-path <paths> <rootfs><program> [args...] NULL */
    argv = calloc(nargs + 5, sizeof(*argv));
    if (!argv) FAIL(ENOMEM);
    argv[0] = ld_path;
    argv[1] = "--library-path";
    argv[2] = lib_path;
    argv[3] = prog_host;
    for (size_t i = 0; i < nargs; i++) {
        argv[4 + i] = (char *)args[i]; /* borrowed; execve does not modify it */
    }
    argv[4 + nargs] = NULL;

    /*
     * Private >=3 copies of the stdio fds: dup2() in the child then cannot
     * clobber a source fd that happens to be 0/1/2, and the CLOEXEC copies
     * disappear at a successful exec.
     */
    if (stdin_fd >= 0) {
        in_dup = dup_at_least_3(stdin_fd);
        if (in_dup < 0) FAIL(errno);
    }
    if (stdout_fd >= 0) {
        out_dup = dup_at_least_3(stdout_fd);
        if (out_dup < 0) FAIL(errno);
    }
    if (stderr_fd >= 0) {
        err_dup = dup_at_least_3(stderr_fd);
        if (err_dup < 0) FAIL(errno);
    }

    if (pipe2(errpipe, O_CLOEXEC) != 0) FAIL(errno);

    /*
     * Everything above is built in the parent: after fork() in this
     * multithreaded app process the child must only call async-signal-safe
     * functions (dup2, the trap installer, execve) -- no malloc, no locks.
     */
    pid = fork();
    if (pid < 0) FAIL(errno);

    if (pid == 0) {
        /* ---- child ---- */
        close(errpipe[0]);

        int nullfd = open("/dev/null", O_RDWR | O_CLOEXEC);
        if (in_dup >= 0) {
            dup2(in_dup, STDIN_FILENO);
        } else if (nullfd >= 0) {
            dup2(nullfd, STDIN_FILENO);
        }
        if (out_dup >= 0) {
            dup2(out_dup, STDOUT_FILENO);
        } else if (nullfd >= 0) {
            dup2(nullfd, STDOUT_FILENO);
        }
        if (err_dup >= 0) {
            dup2(err_dup, STDERR_FILENO);
        } else if (nullfd >= 0) {
            dup2(nullfd, STDERR_FILENO);
        }
        if (in_dup > 2) close(in_dup);
        if (out_dup > 2) close(out_dup);
        if (err_dup > 2) close(err_dup);
        if (nullfd > 2) close(nullfd);

        /* Filter survives execve; the SIGSYS handler does not (trap.h). */
        (void)arch_trap_install(trap_log_fd);

        execve(ld_path, argv, env.items);

        int e = errno;
        ssize_t w = write(errpipe[1], &e, sizeof(e));
        (void)w;
        _exit(127);
    }

    /* ---- parent ---- */
    close(errpipe[1]);
    errpipe[1] = -1;
    if (in_dup >= 0) close(in_dup);
    if (out_dup >= 0) close(out_dup);
    if (err_dup >= 0) close(err_dup);

    /*
     * Read the error pipe: EOF (0 bytes) means the CLOEXEC write end was
     * closed by a successful execve; sizeof(int) bytes means the child is
     * reporting errno and has exited. This blocks only until exec, which
     * is the point: the caller learns exec failure synchronously.
     */
    int child_err = 0;
    size_t got = 0;
    int read_err = 0;
    while (got < sizeof(child_err)) {
        ssize_t r = read(errpipe[0], (char *)&child_err + got,
                         sizeof(child_err) - got);
        if (r == 0) {
            break; /* EOF: exec succeeded */
        }
        if (r < 0) {
            if (errno == EINTR) continue;
            read_err = errno;
            break;
        }
        got += (size_t)r;
    }
    close(errpipe[0]);
    errpipe[0] = -1;

    free(root_norm);
    free(prog_abs);
    free(prog_host);
    free(ld_path);
    free(lib_path);
    free(argv);
    strvec_free(&env);

    if (got == sizeof(child_err)) {
        int st;
        while (waitpid(pid, &st, 0) < 0 && errno == EINTR) {
            /* retry */
        }
        if (child_err == 0) child_err = EIO;
        return (pid_t)record_errno(child_err);
    }
    if (read_err != 0) {
        g_last_error = read_err; /* exec state unknown; still return the pid */
    }
    return pid;

fail: {
        int e = saved_errno;
        if (errpipe[0] >= 0) close(errpipe[0]);
        if (errpipe[1] >= 0) close(errpipe[1]);
        if (in_dup >= 0) close(in_dup);
        if (out_dup >= 0) close(out_dup);
        if (err_dup >= 0) close(err_dup);
        free(root_norm);
        free(prog_abs);
        free(prog_host);
        free(ld_path);
        free(lib_path);
        free(argv);
        strvec_free(&env);
        return (pid_t)record_errno(e);
    }

#undef FAIL
}

/* ------------------------------------------------------------------ */
/* kill / wait                                                         */
/* ------------------------------------------------------------------ */

int arch_kill_guest(pid_t pid, int sig) {
    if (pid <= 0) {
        return record_errno(EINVAL);
    }
    if (kill(pid, sig) != 0) {
        return record_errno(errno);
    }
    return 0;
}

int arch_wait_guest(pid_t pid, int *decoded_status) {
    if (pid <= 0 || !decoded_status) {
        return record_errno(EINVAL);
    }
    int st;
    pid_t r;
    do {
        r = waitpid(pid, &st, 0);
    } while (r < 0 && errno == EINTR);
    if (r < 0) {
        return record_errno(errno);
    }
    if (WIFEXITED(st)) {
        *decoded_status = WEXITSTATUS(st);
    } else if (WIFSIGNALED(st)) {
        *decoded_status = 128 + WTERMSIG(st);
    } else {
        *decoded_status = st; /* unreachable with flags=0; keep raw value */
    }
    return 0;
}

/* ------------------------------------------------------------------ */
/* JNI: com.archbox.NativeLoader (see README-INTEGRATION.md)           */
/* ------------------------------------------------------------------ */

/* Returns NULL on null input or error (caller checks ExceptionCheck). */
static char *jstring_dup(JNIEnv *env, jstring s) {
    if (!s) {
        return NULL;
    }
    const char *u = (*env)->GetStringUTFChars(env, s, NULL);
    if (!u) {
        return NULL;
    }
    char *out = strdup(u);
    int oom = (out == NULL);
    (*env)->ReleaseStringUTFChars(env, s, u);
    if (oom) {
        record_errno(ENOMEM);
    }
    return out;
}

static void free_string_array(char **v, size_t n) {
    if (!v) {
        return;
    }
    for (size_t i = 0; i < n; i++) {
        free(v[i]);
    }
    free(v);
}

/*
 * String[] -> owned char** (null elements skipped).
 * On error returns NULL and sets *out_n to (size_t)-1.
 */
static char **jstring_array_dup(JNIEnv *env, jobjectArray arr, size_t *out_n) {
    *out_n = 0;
    if (!arr) {
        return NULL;
    }
    jsize len = (*env)->GetArrayLength(env, arr);
    if (len < 0) {
        *out_n = (size_t)-1;
        return NULL;
    }
    char **v = calloc((size_t)len + 1, sizeof(*v));
    if (!v) {
        *out_n = (size_t)-1;
        return NULL;
    }
    size_t n = 0;
    for (jsize i = 0; i < len; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, arr, i);
        if ((*env)->ExceptionCheck(env)) {
            free_string_array(v, n);
            *out_n = (size_t)-1;
            return NULL;
        }
        if (!s) {
            continue;
        }
        char *copy = jstring_dup(env, s); /* releases the UTF chars itself */
        (*env)->DeleteLocalRef(env, s);
        if (!copy) {
            free_string_array(v, n);
            *out_n = (size_t)-1;
            return NULL;
        }
        v[n++] = copy;
    }
    *out_n = n;
    return v;
}

JNIEXPORT jlong JNICALL
Java_com_archbox_NativeLoader_execGuest(JNIEnv *env, jclass clazz,
                                        jstring rootfs_path,
                                        jstring program_abs_path_in_guest,
                                        jobjectArray args,
                                        jobjectArray env_pairs,
                                        jint stdin_fd, jint stdout_fd,
                                        jint stderr_fd) {
    (void)clazz;

    char *root = jstring_dup(env, rootfs_path);
    char *prog = jstring_dup(env, program_abs_path_in_guest);
    size_t nargs = 0, nenv = 0;
    char **c_args = jstring_array_dup(env, args, &nargs);
    char **c_env = jstring_array_dup(env, env_pairs, &nenv);

    pid_t pid = -1;
    if (nargs != (size_t)-1 && nenv != (size_t)-1) {
        pid = arch_exec_guest(root, prog,
                              (const char *const *)c_args, nargs,
                              (const char *const *)c_env, nenv,
                              (int)stdin_fd, (int)stdout_fd, (int)stderr_fd);
    } else if (!(*env)->ExceptionCheck(env)) {
        record_errno(ENOMEM);
    }

    free(root);
    free(prog);
    free_string_array(c_args, nargs == (size_t)-1 ? 0 : nargs);
    free_string_array(c_env, nenv == (size_t)-1 ? 0 : nenv);
    return (jlong)pid;
}

JNIEXPORT jint JNICALL
Java_com_archbox_NativeLoader_killGuest(JNIEnv *env, jclass clazz,
                                        jlong pid, jint sig) {
    (void)env;
    (void)clazz;
    return arch_kill_guest((pid_t)pid, (int)sig);
}

JNIEXPORT jint JNICALL
Java_com_archbox_NativeLoader_waitGuest(JNIEnv *env, jclass clazz, jlong pid) {
    (void)env;
    (void)clazz;
    int decoded = -1;
    if (arch_wait_guest((pid_t)pid, &decoded) != 0) {
        return -1;
    }
    return decoded;
}

JNIEXPORT jint JNICALL
Java_com_archbox_NativeLoader_lastError(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return arch_last_error();
}

static const JNINativeMethod kMethods[] = {
    {"execGuest",
     "(Ljava/lang/String;Ljava/lang/String;[Ljava/lang/String;"
     "[Ljava/lang/String;III)J",
     (void *)Java_com_archbox_NativeLoader_execGuest},
    {"killGuest", "(JI)I", (void *)Java_com_archbox_NativeLoader_killGuest},
    {"waitGuest", "(J)I", (void *)Java_com_archbox_NativeLoader_waitGuest},
    {"lastError", "()I", (void *)Java_com_archbox_NativeLoader_lastError},
};

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || !env) {
        return JNI_ERR;
    }
    jclass cls = (*env)->FindClass(env, "com/archbox/NativeLoader");
    if (!cls) {
        /* Package renamed? The Java_* symbol above still binds for the
         * documented class name; fail soft instead of failing the load. */
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        return JNI_VERSION_1_6;
    }
    jint rc = (*env)->RegisterNatives(
        env, cls, kMethods, (jint)(sizeof(kMethods) / sizeof(kMethods[0])));
    (*env)->DeleteLocalRef(env, cls);
    if (rc != JNI_OK) {
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
        }
        return JNI_VERSION_1_6; /* fall back to the named JNI exports */
    }
    return JNI_VERSION_1_6;
}
