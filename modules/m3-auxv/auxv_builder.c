/*
 * auxv_builder.c -- see auxv_builder.h.  No malloc, no syscalls, no
 * libc calls: lengths and copies below are local byte loops.  The
 * function only writes inside the caller's stack mapping, and checks
 * the full size before writing anything.
 */

#include "auxv_builder.h"

_Static_assert(sizeof(void *) == 8,
               "auxv_builder targets LP64 (aarch64) only");
_Static_assert(sizeof(uintptr_t) == 8,
               "auxv_builder targets LP64 (aarch64) only");

/* Fixed auxv pair set emitted, including the AT_NULL terminator. */
#define AUXV_PAIR_COUNT 20u

static size_t auxv_len(const char *s)
{
    size_t n = 0;
    while (s[n] != '\0')
        n++;
    return n;
}

static void auxv_copy(unsigned char *dst, const void *src, size_t n)
{
    const unsigned char *s = (const unsigned char *)src;
    size_t i;
    for (i = 0; i < n; i++)
        dst[i] = s[i];
}

static void auxv_zero(void *dst, size_t n)
{
    unsigned char *d = (unsigned char *)dst;
    size_t i;
    for (i = 0; i < n; i++)
        d[i] = 0;
}

static void auxv_put_word(uintptr_t *slot, uint64_t value)
{
    /* Guest stack and host are both little-endian in our loader; the
     * object representation copy stays endian-correct either way as
     * long as builder and guest share a machine (they do: in-process). */
    auxv_copy((unsigned char *)slot, &value, sizeof(value));
}

struct auxv_layout {
    size_t argc;
    size_t envc;
    size_t string_bytes; /* argv+envp strings, execfn copy, platform, random */
    size_t ptr_bytes;    /* pointer/auxv region, padded up to multiple of 16 */
    int has_execfn;
};

/* Accumulate len into *total with overflow check.  Returns 0/-1. */
static int auxv_add(size_t *total, size_t len)
{
    if (len > ~(size_t)0 - *total)
        return -1;
    *total += len;
    return 0;
}

static int auxv_compute_layout(const char *const *argv,
                               const char *const *envp,
                               const auxv_vector_t *in,
                               struct auxv_layout *lay)
{
    size_t total = 0;
    size_t i;
    size_t words;

    if (argv == NULL || lay == NULL)
        return -1;

    lay->has_execfn = (in != NULL && in->execfn != NULL) ? 1 : 0;

    lay->argc = 0;
    while (argv[lay->argc] != NULL)
        lay->argc++;

    lay->envc = 0;
    if (envp != NULL) {
        while (envp[lay->envc] != NULL)
            lay->envc++;
    }

    for (i = 0; i < lay->argc; i++) {
        if (auxv_add(&total, auxv_len(argv[i]) + 1) != 0)
            return -1;
    }
    for (i = 0; i < lay->envc; i++) {
        if (auxv_add(&total, auxv_len(envp[i]) + 1) != 0)
            return -1;
    }
    if (lay->has_execfn) {
        if (auxv_add(&total, auxv_len(in->execfn) + 1) != 0)
            return -1;
    }
    if (auxv_add(&total, auxv_len(AUXV_PLATFORM_STR) + 1) != 0)
        return -1;
    if (auxv_add(&total, AUXV_RANDOM_SIZE) != 0)
        return -1;

    /* argc slot + argv ptrs + NULL + envp ptrs + NULL + auxv pairs. */
    if (lay->argc > (~(size_t)0) / 8 - 64u ||
        lay->envc > (~(size_t)0) / 8 - 64u)
        return -1;
    words = 1 + (lay->argc + 1) + (lay->envc + 1) + 2u * AUXV_PAIR_COUNT;
    lay->ptr_bytes = (words * 8u + 15u) & ~(size_t)15u;
    lay->string_bytes = total;
    return 0;
}

size_t auxv_initial_stack_size(const char *const *argv,
                               const char *const *envp,
                               const auxv_vector_t *in)
{
    struct auxv_layout lay;
    size_t total;

    if (auxv_compute_layout(argv, envp, in, &lay) != 0)
        return 0;

    /* Padding between the pointer region and the strings so that sp
     * lands 16-byte aligned when stack_top is 16-aligned. */
    total = lay.string_bytes + ((16u - (lay.string_bytes & 15u)) & 15u);
    if (auxv_add(&total, lay.ptr_bytes) != 0)
        return 0;
    return total;
}

void *build_initial_stack(void *stack_top, size_t stack_size,
                          const char *const *argv,
                          const char *const *envp,
                          const auxv_vector_t *in)
{
    struct auxv_layout lay;
    auxv_vector_t empty;
    unsigned char *top;
    unsigned char *str_base;
    unsigned char *str_cur;
    unsigned char *sp;
    uintptr_t *word;
    uintptr_t top_addr;
    uintptr_t str_addr;
    size_t pad;
    size_t needed;
    size_t wi;
    size_t i;
    uintptr_t argv0_addr = 0;
    uintptr_t execfn_addr;
    uintptr_t platform_addr;
    uintptr_t random_addr;
    uint64_t pairs[AUXV_PAIR_COUNT][2];
    size_t p = 0;

    if (stack_top == NULL)
        return NULL;

    if (in == NULL) {
        auxv_zero(&empty, sizeof(empty));
        in = &empty;
    }

    if (auxv_compute_layout(argv, envp, in, &lay) != 0)
        return NULL;

    top = (unsigned char *)stack_top;
    top_addr = (uintptr_t)top;

    /* Full bounds check before any write. */
    if (lay.string_bytes > stack_size || lay.string_bytes > (size_t)top_addr)
        return NULL;
    str_addr = top_addr - lay.string_bytes;
    pad = (size_t)(str_addr - (str_addr & ~(uintptr_t)15u));
    needed = lay.string_bytes + pad;
    if (auxv_add(&needed, lay.ptr_bytes) != 0 || needed > stack_size)
        return NULL;

    str_base = top - lay.string_bytes;
    sp = (unsigned char *)((str_addr & ~(uintptr_t)15u) - lay.ptr_bytes);
    word = (uintptr_t *)sp;
    wi = 0;

    /* argc, then argv ptrs + each string copy, then NULL. */
    auxv_put_word(&word[wi++], (uint64_t)lay.argc);
    for (i = 0; i < lay.argc; i++) {
        size_t len = auxv_len(argv[i]) + 1;
        uintptr_t addr = (uintptr_t)str_base;
        if (i == 0)
            argv0_addr = addr;
        auxv_copy(str_base, argv[i], len);
        str_base += len;
        auxv_put_word(&word[wi++], (uint64_t)addr);
    }
    auxv_put_word(&word[wi++], 0);

    /* envp ptrs + copies, then NULL. */
    for (i = 0; i < lay.envc; i++) {
        size_t len = auxv_len(envp[i]) + 1;
        uintptr_t addr = (uintptr_t)str_base;
        auxv_copy(str_base, envp[i], len);
        str_base += len;
        auxv_put_word(&word[wi++], (uint64_t)addr);
    }
    auxv_put_word(&word[wi++], 0);

    /* Remaining strings, high in the string region: execfn copy
     * (optional), platform, AT_RANDOM bytes ending at stack_top. */
    str_cur = str_base;
    if (lay.has_execfn) {
        size_t len = auxv_len(in->execfn) + 1;
        execfn_addr = (uintptr_t)str_cur;
        auxv_copy(str_cur, in->execfn, len);
        str_cur += len;
    } else {
        execfn_addr = argv0_addr;
    }

    platform_addr = (uintptr_t)str_cur;
    auxv_copy(str_cur, AUXV_PLATFORM_STR,
              auxv_len(AUXV_PLATFORM_STR) + 1);
    str_cur += auxv_len(AUXV_PLATFORM_STR) + 1;

    random_addr = (uintptr_t)str_cur;
    if (in->random16 != NULL)
        auxv_copy(str_cur, in->random16, AUXV_RANDOM_SIZE);
    else
        auxv_zero(str_cur, AUXV_RANDOM_SIZE);
    str_cur += AUXV_RANDOM_SIZE;

    /* Auxv pairs (order is free-form; readers search by key).  The
     * terminator is the AT_NULL pair, as in the kernel -- AT_NOTELF
     * (10) is a tag, not a terminator. */
#define AUXV_PUSH(k, v)                                  \
    do {                                                 \
        pairs[p][0] = (uint64_t)(k);                     \
        pairs[p][1] = (uint64_t)(v);                     \
        p++;                                             \
    } while (0)
    AUXV_PUSH(AUXV_AT_PHDR, in->phdr);
    AUXV_PUSH(AUXV_AT_PHENT,
              in->phent != 0 ? in->phent : AUXV_DEFAULT_PHENT);
    AUXV_PUSH(AUXV_AT_PHNUM, in->phnum);
    AUXV_PUSH(AUXV_AT_PAGESZ,
              in->pagesz != 0 ? in->pagesz : AUXV_DEFAULT_PAGESZ);
    AUXV_PUSH(AUXV_AT_BASE, in->base);
    AUXV_PUSH(AUXV_AT_FLAGS, in->flags);
    AUXV_PUSH(AUXV_AT_ENTRY, in->entry);
    AUXV_PUSH(AUXV_AT_UID, in->uid);
    AUXV_PUSH(AUXV_AT_EUID, in->euid);
    AUXV_PUSH(AUXV_AT_GID, in->gid);
    AUXV_PUSH(AUXV_AT_EGID, in->egid);
    AUXV_PUSH(AUXV_AT_PLATFORM, platform_addr);
    AUXV_PUSH(AUXV_AT_HWCAP, in->hwcap);
    AUXV_PUSH(AUXV_AT_CLKTCK,
              in->clktck != 0 ? in->clktck : AUXV_DEFAULT_CLKTCK);
    AUXV_PUSH(AUXV_AT_SECURE, in->secure);
    AUXV_PUSH(AUXV_AT_HWCAP2, in->hwcap2);
    AUXV_PUSH(AUXV_AT_EXECFN, execfn_addr);
    AUXV_PUSH(AUXV_AT_RANDOM, random_addr);
    AUXV_PUSH(AUXV_AT_MINSIGSTKSZ,
              in->minsigstksz != 0 ? in->minsigstksz
                                   : AUXV_DEFAULT_MINSIGSTKSZ);
    AUXV_PUSH(AUXV_AT_NULL, 0);
#undef AUXV_PUSH

    for (i = 0; i < AUXV_PAIR_COUNT; i++) {
        auxv_put_word(&word[wi++], pairs[i][0]);
        auxv_put_word(&word[wi++], pairs[i][1]);
    }

    (void)str_cur; /* == stack_top by construction */
    return (void *)sp;
}
