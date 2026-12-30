#ifndef ARCHBOX_MANUAL_LOAD_H
#define ARCHBOX_MANUAL_LOAD_H

#include <stddef.h>
#include <stdint.h>
#include <sys/types.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * NixBox-style manual ELF mapper for launching Arch aarch64 guests WITHOUT
 * execve(). Why: execve() resets caught signal dispositions to SIG_DFL
 * while a seccomp filter installed before exec survives, so a trapped
 * syscall in the guest ld.so hits a handler-less trap and dies with
 * SIGSYS (159) during ld.so startup (proven on device, docs/m1-trap.md).
 * Manual mapping + fork + jump keeps the SIGSYS handler installed by
 * arch_trap_install() (trap.h) alive across the guest entry: there is no
 * execve in between.
 *
 * Clean-room implementation from the ELF64 / aarch64 process-entry ABI.
 * No NixBox code was copied.
 *
 * PREFERRED fork discipline (implemented by arch_manual_exec_mapped()):
 * everything allocator/lock-touching happens in the PARENT, before fork():
 * ELF parsing, page reservations, per-segment MAP_FIXED file mappings,
 * guest stack construction, env/argv string copies, host auxv capture.
 * The images and stack are inherited by the fork child copy-on-write.
 * The child then only: dup2()s stdio, closes inherited fds, publishes the
 * fake ids into its environment, calls arch_trap_install() (trap.h) and
 * jumps to the guest entry point. It never returns on success, and never
 * calls malloc/locks between fork and jump except the documented
 * setenv() inside the same "install the trap" step trap.c itself does.
 * The parent munmaps its own copies right after fork: fork() gives the
 * child an independent mm snapshot, so this cannot disturb the guest.
 *
 * JNI class: com.archbox.ManualLoader (see README-INTEGRATION.md).
 * This file is designed to be dropped next to loader.c/trap.c in the
 * same libarchloader.so; it depends only on trap.h's arch_trap_install().
 */

/* ------------------------------------------------------------------ */
/* Mapped ELF image (main program or interpreter)                     */
/* ------------------------------------------------------------------ */

typedef struct arch_mapped_image {
    uintptr_t base;       /* absolute addr of the page-aligned lowest
                           * PT_LOAD vaddr: load_bias + align_down(min_vaddr).
                           * For a typical ET_DYN (min vaddr 0) base ==
                           * load_bias == address of the ELF header. */
    uintptr_t entry;      /* absolute entry point: load_bias + e_entry
                           * (load_bias is 0 for ET_EXEC). */
    uintptr_t phdr;       /* absolute address of the program headers:
                           * PT_PHDR p_vaddr if present, else start of the
                           * PT_LOAD containing e_phoff, else base+e_phoff;
                           * plus load_bias in all cases (AT_PHDR value). */
    size_t    phnum;      /* e_phnum (PN_XNUM resolved via section header 0). */
    uintptr_t load_bias;  /* base - align_down(min PT_LOAD vaddr); 0 ET_EXEC. */
    uintptr_t map_lo;     /* reservation start (== base). */
    size_t    map_len;    /* reservation span, page aligned. */
    int       e_type;     /* ET_EXEC (2) or ET_DYN (3). */
    char     *interp_path; /* owned strdup of the guest PT_INTERP string,
                            * or NULL when the ELF has no PT_INTERP.
                            * Host path = <rootfs><interp_path>. */
} MappedImage;
typedef MappedImage ArchMappedImage;

/*
 * Parse + map the ELF at host_path (already rootfs-prefixed by the caller,
 * e.g. "<rootfs>/bin/true" or "<rootfs>/lib/ld-linux-aarch64.so.1").
 * fd-based core: arch_manual_map_fd(). Validates ELF64 LSB, EM_AARCH64,
 * ET_EXEC/ET_DYN, program-header bounds and PT_LOAD file/mem ranges.
 * On success *out owns the mappings (release with arch_manual_unmap_image()).
 * On failure returns -1 with errno set and nothing mapped.
 * Parent/normal context only (malloc, mmap). Safe before fork().
 */
int arch_manual_map_fd(int fd, const char *host_path_desc, MappedImage *out);
int arch_manual_map_host_path(const char *host_path, MappedImage *out);
/* Main program: same as map_host_path, kept under the spec name. */
int arch_manual_map_main(const char *host_path, MappedImage *out);
/* Interpreter (usually ET_DYN ld.so): like map_main, but an interpreter
 * ELF that itself carries PT_INTERP is rejected with -1/ENOTSUP. */
int arch_manual_map_interp(const char *host_path, MappedImage *out);

/* munmap the reservation span and free interp_path. Zero-safe. */
void arch_manual_unmap_image(MappedImage *img);

/*
 * Capture the host process's AT_HWCAP/AT_HWCAP2 via getauxval()
 * (<sys/auxv.h>). NORMAL CONTEXT ONLY: call in the parent before fork()
 * and pass the values into the guest stack (the guest CPU is the host
 * CPU, so the values are already correct for the guest). Either output
 * may be NULL.
 */
void arch_manual_capture_host_auxv(unsigned long *hwcap_out,
                                   unsigned long *hwcap2_out);

/* ------------------------------------------------------------------ */
/* Guest stack                                                        */
/* ------------------------------------------------------------------ */

typedef struct arch_manual_stack {
    uintptr_t map_base;    /* reservation base (includes the guard page). */
    size_t    map_len;     /* reservation length (guard + usable). */
    uintptr_t usable_base; /* first usable byte (above the guard page). */
    uintptr_t stack_top;   /* one past the last usable byte. */
    uintptr_t sp;          /* initial guest sp: 16-byte aligned, points
                            * at [argc][argv...][NULL][envp...][NULL][auxv]. */
} ArchManualStack;

typedef struct arch_manual_stack_request {
    char *const *argv;     /* guest argv strings (argv[0] included). */
    size_t argc;
    char *const *envp;     /* guest envp strings "KEY=value". */
    size_t envc;
    const char *execfn;    /* AT_EXECFN string; NULL -> argv[0]. */
    const MappedImage *main_img;  /* required. */
    const MappedImage *interp_img;/* NULL for static/no-interp. */
    uint32_t uid, euid, gid, egid; /* fake ids -> AT_UID/EUID/GID/EGID. */
    unsigned long hwcap, hwcap2;   /* from arch_manual_capture_host_auxv(). */
    size_t stack_size;     /* usable stack bytes; 0 -> 8 MiB. Rounded up
                            * to the page size (one extra PROT_NONE guard
                            * page is always added below the stack). */
} ArchManualStackRequest;

/*
 * mmap a guarded stack and lay out argc/argv/envp pointers, the auxv
 * described in README-INTEGRATION.md, the argument/env/execfn/platform
 * strings and the 16 AT_RANDOM bytes, all inside the mapping.
 * Parent/normal context only. Release with arch_manual_destroy_stack().
 */
int arch_manual_build_stack(const ArchManualStackRequest *req,
                            ArchManualStack *out);
void arch_manual_destroy_stack(ArchManualStack *st);

/* ------------------------------------------------------------------ */
/* Jump to the guest entry point                                      */
/* ------------------------------------------------------------------ */

/*
 * Noreturn. Sets sp = stack_top (callers pass the 16-byte-aligned sp
 * from arch_manual_build_stack), zeroes x0-x30 except the branch target
 * held in x16, sets x30 = 0 (the kernel's "return address" for _start is
 * 0: a guest entry that returns faults, exactly as after execve), then
 * branches to entry.
 *
 * Calling convention (aarch64 process entry, no registers): both the
 * guest ld.so (_dl_start, which receives the stack pointer as its
 * argument) and a static _start read argc/argv/envp/auxv from [sp] ONLY.
 * No argument is passed in x0 on aarch64. TLS setup is the entry point's
 * own job (ld.so installs static TLS for the main program; a static
 * binary's _start does it from AT_PHDR), so this layer creates no TLS.
 * Only call this in the fork child, as the last action before guest code.
 */
__attribute__((noreturn)) void arch_manual_launch_mapped(uintptr_t sp,
                                                         uintptr_t entry);

/* ------------------------------------------------------------------ */
/* Full launch: map in parent, fork, trap + jump in child             */
/* ------------------------------------------------------------------ */

typedef struct arch_manual_params {
    const char *rootfs_path;          /* host rootfs, e.g. "<files>/rootfs". */
    const char *guest_program;        /* absolute GUEST path, e.g. "/bin/true".
                                       * Relative values get a '/' prepended,
                                       * mirroring loader.c's arch_exec_guest(). */
    const char *const *args;          /* guest argv[1..]; borrowed for the call. */
    size_t nargs;
    const char *const *env_pairs;     /* "KEY=value" (bare KEY = empty). */
    size_t nenv;
    int stdin_fd, stdout_fd, stderr_fd;
    /* stdio fds: <0 = INHERIT the child's current 0/1/2 unchanged (the
     * spec JNI signature has no fds). >=0 = dup2() onto 0/1/2 in the
     * child, mirroring loader.c. Fds are dup()'d, never consumed. */
    int32_t fake_uid, fake_euid, fake_gid, fake_egid;
    /* fake_euid < 0 -> fake_uid; fake_egid < 0 -> fake_gid.
     * fake_uid < 0 -> 0 (fake-root). suid = fake_uid, sgid = fake_gid. */
    unsigned long hwcap, hwcap2;      /* used only if use_supplied_hwcap. */
    int use_supplied_hwcap;           /* 0 (default): capture in parent. */
    int trap_log_fd;                  /* <0: parse ARCHBOX_TRAP_LOG_FD from
                                       * the built guest env, else stderr.
                                       * Mirrors loader.c's parse. */
    size_t stack_size;                /* 0 -> 8 MiB usable (+ guard page). */
    uintptr_t main_base_hint;         /* ET_DYN only: preferred reservation
                                       * address, 0 = kernel-chosen (normal).
                                       * A busy hint falls back to auto. */
    const char *cwd_path;             /* host cwd for the child before the
                                       * jump; NULL/empty = inherit. */
    int new_session;                  /* 1: setsid() + TIOCSCTTY on fd 0
                                       * in the child (PTY terminal). */
} ArchManualParams;

/*
 * Returns the guest pid (>0) in the parent as soon as the child has
 * installed the trap and closed the error pipe (i.e. is about to jump;
 * there is no execve CLOEXEC EOF to wait for, so the child closes the
 * write end itself just before launch_mapped()). Returns -1 on error
 * (errno set, also arch_manual_last_error()): mapping/stack/env failures
 * happen before fork and never start a child; pre-jump child failures
 * are reported through the error pipe and reaped here. On success the
 * parent does NOT wait: use NativeLoader.waitGuest(pid). The parent
 * munmaps its own copies of the images/stack before returning (the
 * child keeps its fork snapshot). Safe to call from any thread; the
 * potentially slow part is mapping, done pre-fork in this thread.
 */
pid_t arch_manual_exec_mapped(const ArchManualParams *p);

/* Last errno recorded by arch_manual_exec_mapped() (thread-local). */
int arch_manual_last_error(void);

/*
 * Register com.archbox.ManualLoader natives on an already-obtained
 * JavaVM (void* so this header stays JNI-free). Returns JNI_OK (0) or a
 * negative JNI error. Call from the strong JNI_OnLoad in loader.c at
 * integration time (3 lines, see README-INTEGRATION.md); if map_load.c
 * is built as the only loader TU, its weak JNI_OnLoad calls this itself.
 */
int arch_manual_register_natives(void *vm);

#ifdef __cplusplus
}
#endif

#endif /* ARCHBOX_MANUAL_LOAD_H */
