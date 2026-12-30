#ifndef ARCHBOX_LOADER_H
#define ARCHBOX_LOADER_H

#include <sys/types.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * C core of libarchloader. The JNI entry points in loader.c wrap these.
 *
 * execGuest-equivalent: fork + execve(<rootfs>/lib/ld-linux-aarch64.so.1
 *   --library-path <rootfs>/usr/lib:<rootfs>/lib <rootfs><program> args...)
 * Returns the guest pid (>0) once execve has succeeded, or -1 on error
 * (errno set, also available from arch_last_error()). The child reports a
 * pre-exec/execve failure through a CLOEXEC error pipe, so a -1 here means
 * the guest never started; a guest that starts and then exits 127 (bad ELF,
 * missing interpreter libraries) is reported by arch_wait_guest() instead.
 *
 * args[]/env_pairs[] are borrowed for the duration of the call only.
 * env_pairs[] items are "KEY=value" (no '=' means KEY with empty value);
 * later pairs override earlier ones and the inherited whitelist.
 * stdin/out/err fd < 0 means /dev/null. Fds are dup()'d, never consumed:
 * the caller keeps ownership and may close them after this returns.
 */
pid_t arch_exec_guest(const char *rootfs_path,
                      const char *program_abs_path_in_guest,
                      const char *const *args, size_t nargs,
                      const char *const *env_pairs, size_t nenv,
                      int stdin_fd, int stdout_fd, int stderr_fd);

/* kill(pid, sig). Returns 0 on success, -1 on error (errno set). */
int arch_kill_guest(pid_t pid, int sig);

/*
 * waitpid() with no flags. On success returns 0 and stores a decoded status
 * in *decoded_status: exit code (0..255), or 128+signal if killed by a signal.
 * Returns -1 on error (errno set), e.g. ECHILD if the pid is not our child.
 */
int arch_wait_guest(pid_t pid, int *decoded_status);

/* Last errno recorded by the calls above (thread-local). */
int arch_last_error(void);

#ifdef __cplusplus
}
#endif

#endif /* ARCHBOX_LOADER_H */
