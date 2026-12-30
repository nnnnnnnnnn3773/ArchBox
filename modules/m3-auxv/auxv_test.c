/*
 * auxv_test.c -- host-side unit test for auxv_builder.c.
 *
 * Builds an initial stack in a fake stack buffer, then walks it from
 * the returned sp verifying argc/argv/envp/auxv values, 16-byte
 * alignment, string integrity, and that nothing was written below sp
 * or outside the buffer.  Prints PASS/FAIL per assert; exit status is
 * 0 only if every assert passed.
 *
 * Build & run on any host with a C11 compiler (the builder needs no
 * libc, but this harness deliberately uses stdio/string.h):
 *
 *   cc -std=c11 -Wall -Wextra -Werror -O2 -o auxv_test \
 *      auxv_test.c auxv_builder.c && ./auxv_test
 *
 * Freestanding builds (-DAUXV_TEST_FREESTANDING) drop all printing
 * (the pass/fail count is returned from main); that mode exists so
 * the identical asserts can run where no host libc is available.
 */

#include <stddef.h>
#include <stdint.h>

#include "auxv_builder.h"

#ifdef AUXV_TEST_FREESTANDING
/* No host libc: declare the few string functions this harness uses
 * (the verification build links tiny local implementations). */
void *memset(void *dest, int ch, size_t n);
int memcmp(const void *a, const void *b, size_t n);
int strcmp(const char *a, const char *b);
#define TPRINT(...) ((void)0)
#else
#include <stdio.h>
#include <string.h>
#define TPRINT(...) printf(__VA_ARGS__)
#endif

static int g_pass;
static int g_fail;

#define CHECK(cond, ...)                                       \
    do {                                                       \
        if (cond) {                                            \
            g_pass++;                                          \
            TPRINT("PASS: ");                                  \
            TPRINT(__VA_ARGS__);                               \
            TPRINT("\n");                                      \
        } else {                                               \
            g_fail++;                                          \
            TPRINT("FAIL: ");                                  \
            TPRINT(__VA_ARGS__);                               \
            TPRINT("  (%s:%d)\n", __FILE__, __LINE__);         \
        }                                                      \
    } while (0)

/* Fake stack: 16-aligned static buffer, poisoned before each build. */
#define STACK_BYTES (256u * 1024u)
static _Alignas(16) unsigned char g_stack[STACK_BYTES];
#define STACK_TOP ((void *)(g_stack + STACK_BYTES))
#define STACK_BOTTOM ((uintptr_t)g_stack)

static void poison_stack(void)
{
    memset(g_stack, 0xA5, sizeof(g_stack));
}

static int below_sp_intact(const void *sp)
{
    const unsigned char *p = g_stack;
    const unsigned char *end = (const unsigned char *)sp;
    while (p < end) {
        if (*p != 0xA5)
            return 0;
        p++;
    }
    return 1;
}

static uint64_t word_at(const uint64_t *base, size_t idx)
{
    return base[idx];
}

/* Find an auxv value by walking pairs until AT_NULL.  1=found. */
static int auxv_find(const uint64_t *auxv, uint64_t key, uint64_t *value,
                     size_t *pair_index)
{
    size_t i;
    for (i = 0; i < 64; i++) {
        uint64_t k = auxv[2 * i];
        if (k == AUXV_AT_NULL)
            return 0;
        if (k == key) {
            *value = auxv[2 * i + 1];
            if (pair_index != NULL)
                *pair_index = i;
            return 1;
        }
    }
    return 0;
}

static int auxv_has_duplicate(const uint64_t *auxv, size_t npairs)
{
    size_t i, j;
    for (i = 0; i < npairs; i++) {
        for (j = i + 1; j < npairs; j++) {
            if (auxv[2 * i] == auxv[2 * j])
                return 1;
        }
    }
    return 0;
}

static int str_eq_at(uint64_t addr, const char *expected)
{
    return addr >= STACK_BOTTOM &&
           addr < STACK_BOTTOM + STACK_BYTES &&
           strcmp((const char *)(uintptr_t)addr, expected) == 0;
}

int main(void)
{
    /* Distinctive per-field values so a swapped pair cannot pass. */
    static const unsigned char random16[AUXV_RANDOM_SIZE] = {
        0x00, 0x11, 0x22, 0x33, 0x44, 0x55, 0x66, 0x77,
        0x88, 0x99, 0xAA, 0xBB, 0xCC, 0xDD, 0xEE, 0xFF
    };
    const char *argv[] = {
        "/opt/ld-linux-aarch64.so.1", "/usr/bin/prog", NULL
    };
    const char *envp[] = { "TERM=xterm-256color", NULL };
    auxv_vector_t in;
    void *sp_void;
    uint64_t *sp;
    uint64_t argc;
    uint64_t tmp;
    size_t pi;
    size_t npairs;
    size_t i;
    const uint64_t *auxv;
    int terminated;

    memset(&in, 0, sizeof(in));
    in.phdr = 0x400040ULL;          /* ET_EXEC-style phdr vaddr */
    in.phent = 0;                   /* -> default 56 */
    in.phnum = 7;
    in.entry = 0x401230ULL;
    in.base = 0;                    /* static: AT_BASE == 0 */
    in.flags = 8;
    in.uid = 1000; in.euid = 1001; in.gid = 1002; in.egid = 1003;
    in.hwcap = 0x1111222233334444ULL;
    in.hwcap2 = 0x5555666677778888ULL;
    in.pagesz = 0;                  /* -> default 4096 */
    in.clktck = 0;                  /* -> default 100 */
    in.secure = 0;
    in.minsigstksz = 0;             /* -> default 16384 */
    in.execfn = "/usr/bin/prog";
    in.random16 = random16;

    /* ---- Case 1: the spec case, argc=2, one env entry ------------ */
    poison_stack();
    sp_void = build_initial_stack(STACK_TOP, STACK_BYTES, argv, envp, &in);
    CHECK(sp_void != NULL, "case1 build_initial_stack succeeds");
    if (sp_void == NULL) {
        TPRINT("OVERALL: FAIL (%d passed, %d failed)\n", g_pass, g_fail);
        return 1;
    }
    sp = (uint64_t *)sp_void;

    CHECK(((uintptr_t)sp_void & 15u) == 0, "case1 sp is 16-byte aligned");
    CHECK((uintptr_t)sp_void >= STACK_BOTTOM &&
              (uintptr_t)sp_void < STACK_BOTTOM + STACK_BYTES,
          "case1 sp inside fake stack");
    CHECK(below_sp_intact(sp_void),
          "case1 nothing written below sp (0xA5 poison intact)");

    argc = word_at(sp, 0);
    CHECK(argc == 2, "case1 argc word == 2");
    CHECK(str_eq_at(word_at(sp, 1), argv[0]),
          "case1 argv[0] points at intact ld.so string");
    CHECK(str_eq_at(word_at(sp, 2), argv[1]),
          "case1 argv[1] points at intact prog string");
    CHECK(word_at(sp, 3) == 0, "case1 argv NULL terminator present");
    CHECK(str_eq_at(word_at(sp, 4), envp[0]),
          "case1 envp[0] points at intact TERM string");
    CHECK(word_at(sp, 5) == 0, "case1 envp NULL terminator present");

    auxv = sp + 6;
    terminated = 0;
    npairs = 0;
    for (i = 0; i < 64; i++) {
        npairs++;
        if (auxv[2 * i] == AUXV_AT_NULL) {
            terminated = 1;
            break;
        }
    }
    CHECK(terminated, "case1 auxv ends with AT_NULL pair");
    CHECK(npairs == 20, "case1 auxv has exactly 20 pairs incl terminator");
    CHECK(!auxv_has_duplicate(auxv, npairs - 1),
          "case1 auxv keys are unique");

    CHECK(auxv_find(auxv, AUXV_AT_PHDR, &tmp, &pi) && tmp == in.phdr,
          "case1 AT_PHDR == 0x400040");
    CHECK(auxv_find(auxv, AUXV_AT_PHENT, &tmp, &pi) &&
              tmp == AUXV_DEFAULT_PHENT,
          "case1 AT_PHENT defaults to 56");
    CHECK(auxv_find(auxv, AUXV_AT_PHNUM, &tmp, &pi) && tmp == in.phnum,
          "case1 AT_PHNUM == 7");
    CHECK(auxv_find(auxv, AUXV_AT_PAGESZ, &tmp, &pi) &&
              tmp == AUXV_DEFAULT_PAGESZ,
          "case1 AT_PAGESZ defaults to 4096");
    CHECK(auxv_find(auxv, AUXV_AT_BASE, &tmp, &pi) && tmp == 0,
          "case1 AT_BASE == 0 (static)");
    CHECK(auxv_find(auxv, AUXV_AT_FLAGS, &tmp, &pi) && tmp == in.flags,
          "case1 AT_FLAGS == 8");
    CHECK(auxv_find(auxv, AUXV_AT_ENTRY, &tmp, &pi) && tmp == in.entry,
          "case1 AT_ENTRY == 0x401230");
    CHECK(auxv_find(auxv, AUXV_AT_UID, &tmp, &pi) && tmp == 1000,
          "case1 AT_UID == 1000");
    CHECK(auxv_find(auxv, AUXV_AT_EUID, &tmp, &pi) && tmp == 1001,
          "case1 AT_EUID == 1001");
    CHECK(auxv_find(auxv, AUXV_AT_GID, &tmp, &pi) && tmp == 1002,
          "case1 AT_GID == 1002");
    CHECK(auxv_find(auxv, AUXV_AT_EGID, &tmp, &pi) && tmp == 1003,
          "case1 AT_EGID == 1003");
    CHECK(auxv_find(auxv, AUXV_AT_PLATFORM, &tmp, &pi) &&
              str_eq_at(tmp, AUXV_PLATFORM_STR),
          "case1 AT_PLATFORM points at \"aarch64\"");
    CHECK(auxv_find(auxv, AUXV_AT_HWCAP, &tmp, &pi) && tmp == in.hwcap,
          "case1 AT_HWCAP round-trips");
    CHECK(auxv_find(auxv, AUXV_AT_CLKTCK, &tmp, &pi) &&
              tmp == AUXV_DEFAULT_CLKTCK,
          "case1 AT_CLKTCK defaults to 100");
    CHECK(auxv_find(auxv, AUXV_AT_SECURE, &tmp, &pi) && tmp == 0,
          "case1 AT_SECURE == 0");
    CHECK(auxv_find(auxv, AUXV_AT_HWCAP2, &tmp, &pi) && tmp == in.hwcap2,
          "case1 AT_HWCAP2 round-trips");
    CHECK(auxv_find(auxv, AUXV_AT_EXECFN, &tmp, &pi) &&
              str_eq_at(tmp, "/usr/bin/prog"),
          "case1 AT_EXECFN points at on-stack execfn copy");
    CHECK(auxv_find(auxv, AUXV_AT_RANDOM, &tmp, &pi) &&
              tmp >= STACK_BOTTOM && tmp + 16 <= STACK_BOTTOM + STACK_BYTES &&
              memcmp((const void *)(uintptr_t)tmp, random16, 16) == 0,
          "case1 AT_RANDOM points at the 16 caller bytes");
    CHECK(auxv_find(auxv, AUXV_AT_MINSIGSTKSZ, &tmp, &pi) &&
              tmp == AUXV_DEFAULT_MINSIGSTKSZ,
          "case1 AT_MINSIGSTKSZ defaults to 16384");

    CHECK(auxv_initial_stack_size(argv, envp, &in) ==
              (size_t)((unsigned char *)STACK_TOP - (unsigned char *)sp_void),
          "case1 auxv_initial_stack_size == top - sp");

    /* ---- Case 2: too-small stack fails cleanly -------------------- */
    poison_stack();
    CHECK(build_initial_stack(STACK_TOP, 32, argv, envp, &in) == NULL,
          "case2 32-byte stack_size -> NULL");
    CHECK(below_sp_intact(STACK_TOP),
          "case2 failed build wrote nothing at all");

    /* ---- Case 3: invalid inputs ----------------------------------- */
    CHECK(build_initial_stack(STACK_TOP, STACK_BYTES, NULL, envp, &in) ==
              NULL,
          "case3 argv == NULL -> NULL");
    CHECK(build_initial_stack(NULL, STACK_BYTES, argv, envp, &in) == NULL,
          "case3 stack_top == NULL -> NULL");
    CHECK(auxv_initial_stack_size(NULL, envp, &in) == 0,
          "case3 size helper with argv == NULL -> 0");

    /* ---- Case 4: argc==0, envp==NULL, execfn fallback ------------- */
    {
        const char *empty_argv[] = { NULL };
        auxv_vector_t in4;
        uint64_t *sp4;
        memset(&in4, 0, sizeof(in4));
        poison_stack();
        sp_void = build_initial_stack(STACK_TOP, STACK_BYTES,
                                      empty_argv, NULL, &in4);
        CHECK(sp_void != NULL, "case4 argc=0/envp=NULL builds");
        if (sp_void != NULL) {
            sp4 = (uint64_t *)sp_void;
            CHECK(word_at(sp4, 0) == 0, "case4 argc word == 0");
            CHECK(word_at(sp4, 1) == 0, "case4 argv[0] slot is NULL");
            CHECK(word_at(sp4, 2) == 0, "case4 envp[0] slot is NULL");
            CHECK(auxv_find(sp4 + 3, AUXV_AT_EXECFN, &tmp, &pi) && tmp == 0,
                  "case4 AT_EXECFN == 0 with no execfn and no argv[0]");
            CHECK(auxv_find(sp4 + 3, AUXV_AT_RANDOM, &tmp, &pi) &&
                      tmp >= STACK_BOTTOM &&
                      memcmp((const void *)(uintptr_t)tmp,
                             "\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0\0", 16) == 0,
                  "case4 AT_RANDOM is zero-filled when random16 == NULL");
        }
    }

    /* ---- Case 5: overrides + execfn fallback to argv[0] ----------- */
    {
        const char *only_argv[] = { "/usr/bin/prog", NULL };
        auxv_vector_t in5;
        uint64_t *sp5;
        memset(&in5, 0, sizeof(in5));
        in5.pagesz = 16384;
        in5.clktck = 250;
        in5.phent = 99;
        in5.minsigstksz = 4096;
        in5.secure = 1;
        in5.execfn = NULL; /* -> alias argv[0] on-stack copy */
        poison_stack();
        sp_void = build_initial_stack(STACK_TOP, STACK_BYTES,
                                      only_argv, envp, &in5);
        CHECK(sp_void != NULL, "case5 override build succeeds");
        if (sp_void != NULL) {
            sp5 = (uint64_t *)sp_void;
            /* words: argc, argv0, NULL, env0, NULL, auxv... */
            auxv = sp5 + 5;
            CHECK(auxv_find(auxv, AUXV_AT_PAGESZ, &tmp, &pi) &&
                      tmp == 16384,
                  "case5 explicit AT_PAGESZ honored");
            CHECK(auxv_find(auxv, AUXV_AT_CLKTCK, &tmp, &pi) && tmp == 250,
                  "case5 explicit AT_CLKTCK honored");
            CHECK(auxv_find(auxv, AUXV_AT_PHENT, &tmp, &pi) && tmp == 99,
                  "case5 explicit AT_PHENT honored");
            CHECK(auxv_find(auxv, AUXV_AT_MINSIGSTKSZ, &tmp, &pi) &&
                      tmp == 4096,
                  "case5 explicit AT_MINSIGSTKSZ honored");
            CHECK(auxv_find(auxv, AUXV_AT_SECURE, &tmp, &pi) && tmp == 1,
                  "case5 explicit AT_SECURE honored");
            CHECK(auxv_find(auxv, AUXV_AT_EXECFN, &tmp, &pi) &&
                      tmp == word_at(sp5, 1),
                  "case5 AT_EXECFN aliases argv[0] copy when execfn NULL");
        }
    }

    TPRINT("%d passed, %d failed\n", g_pass, g_fail);
    TPRINT("OVERALL: %s\n", g_fail == 0 ? "PASS" : "FAIL");
    return g_fail == 0 ? 0 : 1;
}
