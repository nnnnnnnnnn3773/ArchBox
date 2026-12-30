#ifndef M3_AUXV_BUILDER_H
#define M3_AUXV_BUILDER_H

/*
 * auxv_builder -- build a Linux aarch64 initial process stack image
 * (argc / argv[] / envp[] / auxv) in a caller-provided writable stack
 * mapping, exactly as the kernel's create_elf_tables() would have laid
 * it out, so a guest _start (or ld.so entry) can be jumped to with
 * sp = the returned pointer.
 *
 * Pure functions: no malloc, no syscalls, no libc calls.  The builder
 * implements its own strlen/memcpy byte loops and writes only inside
 * [stack_top - stack_size, stack_top).  The caller owns the mapping
 * (e.g. an mmap'd guest stack) and everything else: loading the ELF,
 * computing AT_PHDR/AT_ENTRY biases, seeding AT_RANDOM, picking the
 * UID/GID/HWCAP values.  See README.md for the stack diagram and the
 * kernel auxv contract.
 *
 * Targets LP64 only (sizeof(void*) == 8): the guest is aarch64.
 */

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* AT_* tags (include/uapi/linux/auxvec.h).  Prefixed AUXV_ so this
 * header can coexist with <elf.h>/<sys/auxv.h> in the test harness. */
#define AUXV_AT_NULL        0u
#define AUXV_AT_IGNORE      1u
#define AUXV_AT_EXECFD      2u
#define AUXV_AT_PHDR        3u
#define AUXV_AT_PHENT       4u
#define AUXV_AT_PHNUM       5u
#define AUXV_AT_PAGESZ      6u
#define AUXV_AT_BASE        7u
#define AUXV_AT_FLAGS       8u
#define AUXV_AT_ENTRY       9u
#define AUXV_AT_NOTELF      10u
#define AUXV_AT_UID         11u
#define AUXV_AT_EUID        12u
#define AUXV_AT_GID         13u
#define AUXV_AT_EGID        14u
#define AUXV_AT_PLATFORM    15u
#define AUXV_AT_HWCAP       16u
#define AUXV_AT_CLKTCK      17u
#define AUXV_AT_SECURE      23u
#define AUXV_AT_RANDOM      25u
#define AUXV_AT_HWCAP2      26u
#define AUXV_AT_EXECFN      31u
#define AUXV_AT_MINSIGSTKSZ 51u

#define AUXV_PLATFORM_STR        "aarch64"
#define AUXV_RANDOM_SIZE         16u
#define AUXV_DEFAULT_PAGESZ      4096u
#define AUXV_DEFAULT_CLKTCK      100u
#define AUXV_DEFAULT_PHENT       56u     /* sizeof(Elf64_Phdr) */
#define AUXV_DEFAULT_MINSIGSTKSZ 16384u

/*
 * All caller-supplied auxv inputs.  Every field is stored verbatim
 * except the four "0 means default" fields noted below, so the caller
 * (which emulates the kernel/loader) stays responsible for computing
 * load biases: AT_PHDR for ET_DYN is bias + e_phoff, for ET_EXEC the
 * phdr vaddr; AT_ENTRY likewise already bias-adjusted; AT_BASE is the
 * interpreter (ld.so) load address, or 0 for a static binary.
 */
typedef struct auxv_vector {
    uint64_t phdr;         /* AT_PHDR: mapped address of program headers */
    uint64_t phent;        /* AT_PHENT: 0 -> AUXV_DEFAULT_PHENT (56) */
    uint64_t phnum;        /* AT_PHNUM */
    uint64_t entry;        /* AT_ENTRY: e_entry, bias-adjusted by caller */
    uint64_t base;         /* AT_BASE: ld.so load address; 0 when static */
    uint64_t flags;        /* AT_FLAGS */
    uint64_t uid;          /* AT_UID */
    uint64_t euid;         /* AT_EUID */
    uint64_t gid;          /* AT_GID */
    uint64_t egid;         /* AT_EGID */
    uint64_t hwcap;        /* AT_HWCAP */
    uint64_t hwcap2;       /* AT_HWCAP2 */
    uint64_t pagesz;       /* AT_PAGESZ: 0 -> AUXV_DEFAULT_PAGESZ (4096) */
    uint64_t clktck;       /* AT_CLKTCK: 0 -> AUXV_DEFAULT_CLKTCK (100) */
    uint64_t secure;       /* AT_SECURE: normally 0 */
    uint64_t minsigstksz;  /* AT_MINSIGSTKSZ: 0 -> AUXV_DEFAULT_MINSIGSTKSZ */

    /*
     * AT_EXECFN source string.  If non-NULL the builder copies it onto
     * the guest stack and AT_EXECFN points at the copy.  If NULL,
     * AT_EXECFN points at the on-stack copy of argv[0] (0 if argc==0).
     */
    const char *execfn;

    /*
     * AT_RANDOM source: exactly AUXV_RANDOM_SIZE bytes borrowed for the
     * call (caller seeds from getrandom()//dev/urandom).  If NULL, 16
     * zero bytes are placed on the stack -- contract-valid but with no
     * entropy; glibc would consume them as its stack/pointer-guard seed.
     */
    const unsigned char *random16;
} auxv_vector_t;

/*
 * Exact bytes build_initial_stack() needs from the returned sp up to
 * stack_top, assuming stack_top is 16-byte aligned (a page end always
 * is).  Use it to size/check a mapping before calling.  Returns 0 on
 * invalid input (argv == NULL, or a size overflow); argv elements are
 * the NULL-terminated array, envp may be NULL (empty environment).
 */
size_t auxv_initial_stack_size(const char *const *argv,
                               const char *const *envp,
                               const auxv_vector_t *in);

/*
 * Build the initial stack image top-down in [stack_top-stack_size,
 * stack_top) and return the new stack pointer (16-byte aligned,
 * pointing at argc), or NULL on invalid input / insufficient space.
 * On NULL nothing is written.  argv must be a non-NULL
 * NULL-terminated array (argc may be 0); envp may be NULL.  `in` may
 * be NULL (all-zero inputs, with the documented defaults applied).
 *
 * Layout written (low -> high address): argc, argv ptrs, NULL,
 * envp ptrs, NULL, auxv pairs, AT_NULL terminator pair, padding to
 * 16, then the strings (argv, envp, execfn copy, "aarch64",
 * AT_RANDOM bytes) ending exactly at stack_top.
 */
void *build_initial_stack(void *stack_top, size_t stack_size,
                          const char *const *argv,
                          const char *const *envp,
                          const auxv_vector_t *in);

#ifdef __cplusplus
}
#endif

#endif /* M3_AUXV_BUILDER_H */
