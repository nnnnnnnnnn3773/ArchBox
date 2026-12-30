#ifndef ARCHBOX_EXECVE_REENTRY_H
#define ARCHBOX_EXECVE_REENTRY_H

/*
 * m3-execve: guest execve()/execveat() re-entry for the manual-map loader.
 *
 * Problem this solves
 * -------------------
 * The guest runs manually mapped in this process (no chroot, no kernel
 * execve of the guest program). When bash spawns ls, the guest's
 * execve("/usr/bin/ls", ...) reaches the Android kernel unchanged: the
 * kernel looks for a host /usr/bin/ls (absent) and a host
 * /lib/ld-linux-aarch64.so.1 PT_INTERP (absent in the app sandbox root).
 * The seccomp trap in loader/trap.c therefore intercepts
 * __NR_execve/__NR_execveat (see trap_execve_hook.c and
 * trap_execve_patch.inc) and this module re-executes the standalone
 * loader binary (libarchloader-bin.so, a PIE executable shipped in
 * jniLibs) with a machine-readable ARCHBOX_STATE env entry. The new
 * loader image re-installs the trap handler, manually maps the new
 * guest program and jumps to its entry point. The kernel never sees a
 * guest program path.
 *
 * Clean-room skeleton: interfaces to the (separately developed) manual
 * ELF mapper are declared here as weak hooks; nothing here copies any
 * external project's code.
 *
 * Context contract
 * ----------------
 * arch_guest_execve_reenter()/arch_guest_execveat_reenter() are called
 * from the SIGSYS trap handler (see trap_execve_hook.c). They therefore
 * use NO malloc, NO stdio, NO getenv/setenv and NO libc locks: only
 * stack buffers, memcpy/strlen and plain syscalls (openat/read/pread/
 * fstat/readlinkat/execve). The same functions are also safe to call
 * from normal context (pathshim execve interposer fast path), where
 * the identical restrictions simply still hold. Limits that follow
 * from the handler context are:
 *   - total argv+envp pointer/string bytes > ARCH_REEXEC_MAX_BYTES
 *     -> -E2BIG (kernel ARG_MAX is far larger; documented divergence)
 *   - argv/envp/strings are borrowed guest pointers; a bogus pointer
 *     faults in the handler instead of returning -EFAULT (same
 *     documented divergence as the rest of trap.c).
 * On success these functions never return (the loader binary image
 * replaces this process image). On failure they return -1 with errno
 * set (normal context) and the trap hook converts that to the raw
 * -errno return value planted in the guest's x0.
 */

#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

#ifdef __cplusplus
extern "C" {
#endif

/* First env entry of every re-exec'd loader image. Value format:
 *   <rootfs>|<guestExe>|<hostExe>|<fakeIds>|<alreadyFiltered>
 * See README.md "ARCHBOX_STATE format" for the full grammar. */
#define ARCHBOX_STATE_PREFIX "ARCHBOX_STATE="
#define ARCHBOX_IDS_PREFIX   "ARCHBOX_IDS="
#define ARCHBOX_ROOT_PREFIX  "ARCHBOX_ROOT="

/* Loader argv markers (see archloader_main.c for both phases). */
#define ARCHBOX_REEXEC_MARKER   "--archbox-reexec"
#define ARCHBOX_LAUNCH_MARKER   "--archbox-launch"
#define ARCHBOX_GUEST_SEP       "--"

/* Kernel binfmt_script nesting in m1-resolver terms: at most 3 script
 * levels are followed before the final ELF interpreter. */
#define ARCH_MAX_SHEBANG_LEVELS 3
/* Symlink expansions during confinement (kernel MAXSYMLINKS). */
#define ARCH_MAX_SYMLINK_EXPANSIONS 40
/* Handler-context resource caps (see header comment). */
#define ARCH_REEXEC_MAX_ENTRIES 2048
#define ARCH_REEXEC_MAX_BYTES   (128u * 1024u)
#define ARCH_PREAMBLE_ARG_MAX   8

#ifndef PATH_MAX
#define PATH_MAX 4096
#endif

/* ELF e_machine for AArch64. */
#define ARCH_EM_AARCH64 183u

/*
 * Per-process guest-exec state. One instance lives in execve_reentry.c
 * (arch_guest_exec_state_global()); phase1/phase2 of archloader_main.c
 * fills it, trap_execve_hook.c reads it in the SIGSYS handler.
 * All paths are host-absolute except guest_exe (guest-absolute).
 * No field may contain '|' (the ARCHBOX_STATE separator); the
 * formatter rejects such values with -EINVAL.
 */
typedef struct arch_guest_exec_state {
    char rootfs[PATH_MAX];      /* host rootfs, no trailing '/' ("/" ok) */
    char guest_exe[PATH_MAX];   /* current guest program, e.g. /usr/bin/bash */
    char host_exe[PATH_MAX];    /* current host file being mapped */
    char loader_bin[PATH_MAX];  /* host path of libarchloader-bin.so:
                                   readlink(/proc/self/exe) captured at
                                   phase1/phase2 entry, before mapping.
                                   NEVER re-derived from the guest. */
    char fake_ids[48];          /* "ruid,euid,suid,rgid,egid,sgid" */
    int already_filtered;       /* 1 once the seccomp filter is installed
                                   in this process lineage (it survives
                                   execve; the SIGSYS handler does not) */
    int trap_log_fd;            /* trap.c log fd, -1 = none */
    /* Linux kernel signal mask (64 signals in one u64, bit n-1 =
     * signal n), valid only when saved_sigmask_valid. The trap hook
     * fills this from the trapped ucontext (the mask the guest had
     * before the trap delivered SIGSYS and blocked it). */
    uint64_t saved_sigmask;
    int saved_sigmask_valid;
    /* Runtime address range [loader_text_lo, loader_text_hi) covering
     * this module's text in the current image (archloader-bin or the
     * shim). Recorded at install time; 0,0 = unknown. */
    uintptr_t loader_text_lo;
    uintptr_t loader_text_hi;
} arch_guest_exec_state_t;

/*
 * One resolved guest program (output of arch_resolve_guest_program()).
 * pre_argv[] is the kernel-binfmt_script-flattened argument list to
 * place before script_host (or empty for a plain ELF):
 *   ELF:            guest argv = [argv0, argv1...]
 *   script S0->ELF: guest argv = [argv0, pre..., S0host, argv1...]
 *   script S0->S1->ELF (args a0 on S0, a1 on S1):
 *                   guest argv = [argv0, a1, S1host, a0, S0host, argv1...]
 * pre_argv entries point into pre_storage inside this struct.
 */
typedef struct arch_resolved_program {
    char guest_path[PATH_MAX];  /* normalized guest path as requested */
    char host_exe[PATH_MAX];    /* final ELF host file the mapper maps */
    char script_host[PATH_MAX]; /* outermost script host path, or "" */
    char pre_storage[ARCH_PREAMBLE_ARG_MAX][PATH_MAX];
    char *pre_argv[ARCH_PREAMBLE_ARG_MAX];
    int n_pre;
    int is_script;
} arch_resolved_program_t;

/*
 * Request handed to the manual mapper (weak hook arch_map_and_jump(),
 * implemented by the manual-map loader work, not by this module).
 * The mapper must never return on success: it maps host_exe, builds
 * the guest stack/auxv, restores sigmask with the SIGSYS bit clear,
 * closes every fd it opened, and jumps to the guest entry point.
 * guest_argv includes argv[0]; guest_envp has ARCHBOX_STATE removed
 * (ARCHBOX_IDS/ARCHBOX_ROOT are present, forced by reenter).
 */
typedef struct arch_guest_map_request {
    const char *rootfs;
    const char *guest_exe;
    const char *host_exe;
    const char *loader_bin;
    const char *fake_ids;
    int already_filtered;
    int trap_log_fd;
    char *const *guest_argv;
    char *const *guest_envp;
    uint64_t sigmask;           /* kernel mask, SIGSYS bit already stripped */
    uint64_t ignored_signals;   /* snapshot of SIG_IGN dispositions (phase2) */
} arch_guest_map_request_t;

/* Manual-mapper hook. Weak: if not linked, archloader_main.c reports
 * ENOSYS and exits 127 instead of jumping anywhere. The intended
 * implementation is a thin adapter over the manual-map primitives
 * (arch_manual_map_host_path/arch_manual_map_interp/
 * arch_manual_build_stack/arch_manual_launch_mapped) called
 * in-process -- NOT arch_manual_exec_mapped(), which forks and
 * would change the pid that a real execve preserves. See README
 * §3 "Mapper contract". */
int arch_map_and_jump(const arch_guest_map_request_t *req)
    __attribute__((weak));

/* Provided by trap.c after the patch in trap_execve_patch.inc
 * documents it; weak here so this module links standalone. Returns
 * the handler-cached "r,e,s,rg,eg,sg" string, handler-safe. */
int arch_trap_current_ids_string(char *buf, size_t cap)
    __attribute__((weak));

/* ------------------------------------------------------------------ */
/* Process-global state                                              */
/* ------------------------------------------------------------------ */

/* The one live state instance for this image. */
arch_guest_exec_state_t *arch_guest_exec_state_global(void);

/* Fill loader_bin (readlink /proc/self/exe) and the loader text range
 * (/proc/self/maps entries for the loader file, cross-checked with
 * the __arch_loader_text_* linker symbols when present).
 * Normal context only (uses dladdr/readlink/fopen-free raw reads). */
int arch_execve_state_capture_self(arch_guest_exec_state_t *st);

/* Record an explicit text range (linker symbols or install-time
 * addresses). Normal context. */
void arch_execve_record_loader_text_range(arch_guest_exec_state_t *st,
                                          uintptr_t lo, uintptr_t hi);

/* 1 if pc or lr (the return address in the trapped frame, i.e. the
 * caller of the libc execve wrapper) lies in the recorded loader
 * text range, else 0. Range 0,0 (unknown) also returns 0: callers
 * must then fall back to the sentinel pass-through described in
 * trap_execve_hook.c. */
int arch_execve_caller_is_loader(const arch_guest_exec_state_t *st,
                                 uintptr_t pc, uintptr_t lr);

/* ------------------------------------------------------------------ */
/* ARCHBOX_STATE formatting / parsing (pure, testable)               */
/* ------------------------------------------------------------------ */

/* Format "<rootfs>|<guestExe>|<hostExe>|<fakeIds>|<alreadyFiltered>".
 * Returns length, or -1/EINVAL (empty field, '|' in a field,
 * already_filtered not 0/1) / -1/ENAMETOOLONG. */
int arch_format_state_value(const arch_guest_exec_state_t *st,
                            char *out, size_t cap);

/* Parse a value (the part after "ARCHBOX_STATE=") into *out.
 * loader_bin/trap_log_fd/text range are left zeroed: the caller
 * fills them via arch_execve_state_capture_self(). Strict v1:
 * exactly 5 '|'-separated fields, alreadyFiltered in {"0","1"}.
 * Returns 0 or -1/EINVAL. */
int arch_parse_state_value(const char *value, arch_guest_exec_state_t *out);

/* ------------------------------------------------------------------ */
/* Pure helpers (normal context, unit-testable)                      */
/* ------------------------------------------------------------------ */

/* Lexically normalize a guest-absolute path: collapse "//", ".", "..".
 * ".." above the guest root -> -1/EACCES. Relative input -> -1/EINVAL.
 * This mirrors GuestPathNormalizer in modules/m1-resolver; symlink
 * confinement is a separate step (arch_resolve_guest_program). */
int arch_guest_path_normalize(const char *in, char *out, size_t cap);

/* ------------------------------------------------------------------ */
/* Guest program resolution (reenter context: no malloc)             */
/* ------------------------------------------------------------------ */

/*
 * Resolve guest_abs (any guest path form already materialized to a
 * guest-absolute path by the execveat core) inside st->rootfs,
 * mirroring modules/m1-resolver rules:
 *   1. lexical normalization (above);
 *   2. confinement under the rootfs: primary candidate first, then
 *      the pkg overlay <rootfs>/home/archbox/.local/pkg + guest path.
 *      Symlinks are followed guest-style: an absolute link target is
 *      re-rooted under the rootfs (chroot semantics; deliberate
 *      divergence from m1-resolver, which rejects escaping canonical
 *      paths at launcher time -- see README). Primary implementation
 *      uses openat2(RESOLVE_IN_ROOT) when the kernel allows it and
 *      falls back to a component-wise readlink walk;
 *   3. directory -> -EACCES; no execute bit -> -EACCES;
 *   4. "#!" scripts: kernel single-optional-argument semantics, the
 *      interpreter is resolved recursively in the same rootfs,
 *      max ARCH_MAX_SHEBANG_LEVELS script levels, loop-detected;
 *   5. ELF: magic + e_machine==AArch64, otherwise -ENOEXEC.
 * Sets errno-style negative return: -1 with errno set on failure
 * (ENOENT absent everywhere, EACCES escape/dir/noexec, ELOOP too
 * deep/loop/symlink loop, ENOEXEC bad file, ENAMETOOLONG).
 */
int arch_resolve_guest_program(const arch_guest_exec_state_t *st,
                               const char *guest_abs,
                               arch_resolved_program_t *out);

/* ------------------------------------------------------------------ */
/* Raw loader-originated execve (svc inside this module's text)      */
/* ------------------------------------------------------------------ */

/*
 * execve(2)/execveat(2) issued with the svc instruction inside
 * .text.archload. The seccomp filter installed by trap.c ALLOWs
 * execve/execveat whose instruction_pointer is inside the recorded
 * loader text range, so loader-internal re-exec never traps into
 * itself (trap_execve_patch.inc). Loader code must NEVER call the
 * libc execve() wrapper for its own re-exec: that svc lives in
 * bionic's libc text, outside the range, and would take the guest
 * path (the handler's LR check is only a fallback for that case).
 * Return kernel style: -errno in the return value on failure.
 */
long arch_loader_raw_execve(const char *path, char *const argv[],
                            char *const envp[]);
long arch_loader_raw_execveat(int dirfd, const char *path,
                              char *const argv[], char *const envp[],
                              int flags);

/* ------------------------------------------------------------------ */
/* Main entry points                                                 */
/* ------------------------------------------------------------------ */

/*
 * Guest execve re-entry. Resolves guest_path inside st->rootfs
 * (relative paths are materialized against the host cwd, which is
 * the guest cwd in this no-chroot design), handles shebangs, then
 * raw-execs the loader binary with:
 *   argv  = [loader_bin, "--archbox-reexec", guest_argv0, "--",
 *            pre...?, script_host?, guest argv[1]...]
 *   envp  = [ARCHBOX_STATE=... (FIRST), ARCHBOX_IDS=..., 
 *            ARCHBOX_ROOT=..., guest envp minus the three forced keys]
 * The guest signal mask is restored (SIGSYS bit stripped) before
 * the execve so the new image inherits the guest's intended mask.
 * Never returns on success; -1/errno on failure.
 */
int arch_guest_execve_reenter(const arch_guest_exec_state_t *st,
                              const char *guest_path,
                              char *const argv[], char *const envp[]);

/*
 * execveat twin. dirfd/pathname/flags follow execveat(2):
 * AT_EMPTY_PATH+NULL/"" execs the fd's file (readlink
 * /proc/self/fd/<fd>); a relative pathname is materialized against
 * /proc/self/fd/<dirfd> (or /proc/self/cwd for AT_FDCWD); an absolute
 * pathname ignores dirfd. AT_SYMLINK_NOFOLLOW on a symlink -> -ELOOP.
 * Unknown flag bits -> -EINVAL.
 */
int arch_guest_execveat_reenter(const arch_guest_exec_state_t *st,
                                int dirfd, const char *guest_path,
                                char *const argv[], char *const envp[],
                                int flags);

/* Kernel mask with the SIGSYS bit (signal 31 generic aarch64 ->
 * bit 30) cleared: the guest must never block the trap signal in
 * its real kernel mask (same rule as trap.c handle_rt_sigprocmask). */
static inline uint64_t arch_execve_sanitize_sigmask(uint64_t mask_lo) {
    return mask_lo & ~(1ULL << 30); /* SIGSYS-1 on asm-generic aarch64 */
}

#ifdef __cplusplus
}
#endif

#endif /* ARCHBOX_EXECVE_REENTRY_H */
