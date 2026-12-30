# m3-auxv — initial guest stack builder (auxv / argv / envp)

Pure, libc-free builder for the Linux aarch64 initial process stack:
given a writable stack mapping it pushes the argv/envp/execfn/platform
strings plus the 16 `AT_RANDOM` bytes, aligns to 16, then writes the
pointer region top-down — auxv pairs, `envp` NULL-terminated pointers,
`argv` pointers, `argc` — and returns the new `sp` for the guest
`_start`. This is the piece a PocketNT-style in-process loader needs
when it bypasses `execve` and jumps straight into a mapped guest ELF:
the kernel normally constructs this image in `create_elf_tables()`
(`fs/binfmt_elf.c`); here the host loader constructs it instead.

| File | Role |
|---|---|
| `auxv_builder.h` | `AUXV_AT_*` tags, `auxv_vector_t` inputs, the two function prototypes |
| `auxv_builder.c` | `build_initial_stack()` + `auxv_initial_stack_size()`; local strlen/memcpy byte loops, no malloc, no syscalls, no libc calls |
| `auxv_test.c` | Host unit test: fake stack buffer, walks the built image asserting every value (51 asserts, PASS/FAIL each, exit code) |

## API

```c
void *build_initial_stack(void *stack_top, size_t stack_size,
                          const char *const *argv,   /* NULL-terminated, non-NULL array */
                          const char *const *envp,   /* NULL-terminated; may be NULL */
                          const auxv_vector_t *in);  /* may be NULL (all-zero) */
size_t auxv_initial_stack_size(const char *const *argv,
                               const char *const *envp,
                               const auxv_vector_t *in);
```

`stack_top` is the one-past-the-end address of the writable stack
mapping (the top page end). Returns 16-byte-aligned `sp` pointing at
`argc`, or `NULL` on invalid input / insufficient space — checked
before anything is written, so a failed call leaves the mapping
untouched. `auxv_initial_stack_size()` returns the exact byte count
from `sp` to `stack_top` (assuming a 16-aligned top) so callers can
size or preflight the mapping; it returns 0 on invalid input.

`auxv_vector_t` fields are stored verbatim, except four "0 means
default" fields: `phent` 0 → 56 (`sizeof(Elf64_Phdr)`), `pagesz` 0 →
4096, `clktck` 0 → 100, `minsigstksz` 0 → 16384. Emitted pairs, in
order: `PHDR, PHENT, PHNUM, PAGESZ, BASE, FLAGS, ENTRY, UID, EUID,
GID, EGID, PLATFORM, HWCAP, CLKTCK, SECURE(=caller's, normally 0),
HWCAP2, EXECFN, RANDOM, MINSIGSTKSZ`, then the `AT_NULL` terminator
pair — 20 pairs total, fixed. Two inputs are strings/bytes rather
than numbers:

* `execfn` — copied onto the stack when non-NULL and `AT_EXECFN`
  points at the copy; when NULL, `AT_EXECFN` aliases the on-stack
  `argv[0]` copy (0 when `argc == 0`).
* `random16` — the 16 `AT_RANDOM` bytes, borrowed for the call. The
  caller seeds them (`getrandom()` / `/dev/urandom`); NULL places 16
  zero bytes — contract-valid, but glibc would use them as its
  stack-canary/pointer-guard seed, so real loaders must pass entropy.

## Stack layout

```
high address
  stack_top (page end, exclusive) ─────────────────────────────
  | AT_RANDOM bytes (16)          |  <- in->random16 or zeros
  | "aarch64\0"                   |  <- AT_PLATFORM target
  | execfn copy (optional)        |  <- AT_EXECFN target (if given)
  | envp strings ...              |
  | argv strings ...              |  <- string region
  | padding (0..15 bytes, to 16)  |
  | AT_NULL pair (0, 0)           |
  | ... auxv pairs (19 above)     |
  | NULL                          |  <- envp terminator
  | envp pointers                 |
  | NULL                          |  <- argv terminator
  | argv pointers                 |
  sp -> | argc                    |  16-byte aligned at _start
low address
```

(Read bottom-up for memory order: `argc`, argv ptrs, NULL, envp ptrs,
NULL, auxv pairs, padding, strings. Auxv pair order is not
significant — readers search by key — but the builder emits the fixed
order above so tests and size calculations are deterministic.)

## Kernel auxv contract notes

Tag numbers are from `include/uapi/linux/auxvec.h` (`AT_PHDR=3`,
`AT_PHENT=4`, `AT_PHNUM=5`, `AT_PAGESZ=6`, `AT_BASE=7`, `AT_FLAGS=8`,
`AT_ENTRY=9`, `AT_UID/EUID/GID/EGID=11..14`, `AT_PLATFORM=15`,
`AT_HWCAP=16`, `AT_CLKTCK=17`, `AT_SECURE=23`, `AT_RANDOM=25`,
`AT_HWCAP2=26`, `AT_EXECFN=31`, `AT_MINSIGSTKSZ=51`). The kernel side
is `create_elf_tables()` in `fs/binfmt_elf.c`; see also `elf(5)` and
`getauxval(3)`.

* **AT_PHDR** is the *mapped* address of the program headers so ld.so /
  static PIE runtimes can find PT_PHDR/PT_DYNAMIC without re-reading
  the file. For ET_DYN (PIE/shared object) the kernel emits
  `load_bias + e_phoff`, where `load_bias` is where the first LOAD
  segment landed. For ET_EXEC it is the phdr vaddr itself
  (e.g. `0x400000 + 0x40 = 0x400040`) — in both cases "where the
  phdrs actually are in memory". The builder stores the caller's
  value verbatim; computing the bias is the loader's job, as with
  `AT_ENTRY` (kernel emits the bias-adjusted `load_bias + e_entry`).
* **AT_BASE** is the interpreter's (ld.so's) load address
  (`interp_load_addr` in the kernel). With no interpreter — a static
  binary — there is nothing loaded, and **`AT_BASE` is 0**; glibc
  branches on interpreter presence before dereferencing it. Pass 0
  for static guests, the ld.so bias when invoking via `PT_INTERP`.
* **AT_RANDOM** points at 16 kernel-supplied random bytes on the
  stack. glibc's `_dl_random` consumes them to seed the stack canary
  and pointer guard; low entropy here weakens both, hence the
  caller-seeded input above.
* **AT_PLATFORM** points at the machine string (the `uname` machine,
  `"aarch64"` here); glibc uses it to pick hwcap platform variants.
* **AT_EXECFN** points at the executable path as passed to `execve`.
  A loader launching via the guest ld.so by hand must decide (and
  pass) the guest-visible path itself.
* **AT_SECURE** is 0 unless the kernel judged the exec "secure"
  (setuid/setgid/file caps). A synthetic stack from an unprivileged
  app loader is 0.
* **Terminator correction:** the pair list ends with `AT_NULL` (0) —
  that is the terminator every auxv walker stops at. `AT_NOTELF`
  (10) sometimes mentioned alongside is a *tag* ("binary is not
  ELF"), not a terminator, and is not emitted here; ending the list
  with it would leave glibc walking into the string bytes.
* **Entry contract (AAPCS64 process entry):** at `_start`, `sp`
  must be 16-byte aligned and point at `argc`; the pointer array
  running upward from `sp` is `argv[0..argc-1], NULL, envp[..], NULL,
  auxv pairs…, (AT_NULL, 0)`. Registers other than `sp` are
  unspecified at process entry. The builder guarantees exactly this.

## Test

```sh
cc -std=c11 -Wall -Wextra -Werror -O2 -o auxv_test \
   auxv_test.c auxv_builder.c && ./auxv_test
```

Case 1 is the spec case (`argc=2`, argv `[ld.so, prog]`, one env
entry, distinctive per-field auxv values, `AT_BASE=0`): it walks from
`sp` verifying argc/argv/envp strings and pointers, all 20 auxv
pairs by key (values, defaults for phent/pagesz/clktck/minsigstksz,
platform/execfn/random string targets, key uniqueness), 16-byte
alignment, size-helper agreement, and that the 0xA5 poison below
`sp` is untouched. Cases 2–5 cover too-small stack (writes nothing),
invalid inputs, `argc=0`/`envp=NULL` with execfn fallback-to-0 and
zero-filled random, and explicit override values with execfn
aliasing `argv[0]`.

## Verification performed in this environment (2026-12-30)

No host gcc/clang or mingw sysroot exists on this Windows host, so
verification was done at three honest levels (outputs in
`C:\Temp\opencode\m3-auxv-build\`, nothing written to the SDK dir):

1. **aarch64 compile-only (run):** NDK r27.2 clang 18.0.3,
   `--target=aarch64-linux-android26 -std=c11 -Wall -Wextra -Werror
   -O2` — both files compile clean; builder+test also link to an
   AArch64 ELF executable. Not executed (no device/emulator here).
2. **Builder libc-freedom (run):** `llvm-nm -u` on the aarch64
   builder object shows **zero undefined symbols** — the "no libc"
   claim is structural, not aspirational.
3. **Host execution of the test logic (run):** the identical
   `auxv_test.c` was built `x86_64-w64-windows-gnu -nostdlib
   -DAUXV_TEST_FREESTANDING` (prints suppressed, ~40-line throwaway
   memcpy/memset/strcmp shim kept outside this module, `main` as PE
   entry). Exit code 0 = all 51 asserts passed; a negative control
   (expecting `argc==3`) exits 1, confirming the code path really
   executes. The normal hosted build above prints PASS/FAIL per
   assert; that print path itself was compile-checked for aarch64
   (level 1) but not executed on this host.
