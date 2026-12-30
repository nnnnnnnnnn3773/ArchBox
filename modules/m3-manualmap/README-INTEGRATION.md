# m3-manualmap — NixBox-style manual ELF mapper (staging)

Clean-room manual ELF64/aarch64 mapper that launches an Arch guest **without
`execve`**, plus the guest initial stack. It exists because the integrated
`execGuest` path (`app/src/main/cpp/loader/loader.c`) is dead on device:
`execve` resets caught signal dispositions to `SIG_DFL` while the seccomp
filter installed pre-exec survives, so the first trapped syscall in the guest
`ld.so` hits a handler-less trap and dies with **SIGSYS 159 during `ld.so`
startup** (proven on device; `docs/m1-trap.md`, `trap.c` comments). Manual
mapping + `fork` + jump never execs, so the `SIGSYS` handler installed by
`arch_trap_install()` (`trap.h`) is still the live disposition when guest
code starts. No NixBox code was copied; everything below is from the ELF64
program-header ABI and the aarch64 initial-process-stack ABI.

Files: `map_load.c`, `map_load.h` (this directory, staging only — **not yet
wired into `app/`**). Depends only on `trap.h`'s `arch_trap_install()`;
drop both files next to `loader.c`/`trap.c` in `libarchloader.so` (below).

## Sequence (preferred design: map in parent, fork, trap + jump in child)

Everything that allocates, locks, or can fail slowly happens in the
**parent before `fork()`**. After `fork()` in a multithreaded Android
process the child is single-threaded but libc locks are copied in whatever
state another thread left them, so the child does no `malloc`/stdio/locks
between fork and the jump — with one documented exception: `setenv()` for
`ARCHBOX_IDS` right before `arch_trap_install()`, the same risk class
`trap.c`'s own install already takes on this exact child path
(`arch_trap_publish_ids_to_env()` may `setenv()`). The mapped images and
the stack are inherited by the child copy-on-write; the parent `munmap`s
its own copies after the handoff (fork gives the child an independent mm
snapshot, so this cannot disturb the guest).

```
Kotlin thread (parent process)              fork child (single-thread)        guest process
──────────────────────────────              ──────────────────────────        ─────────────
normalise rootfs, guest prog
  ("/bin/true" -> "<rootfs>/bin/true")
access(X_OK) pre-check
capture own getauxval(AT_HWCAP/2)
build env (whitelist + pairs +
  ARCHBOX_ROOT/ARCHBOX_IDS + defaults)
arch_manual_map_main(host prog)
  parse ELF64, ET_DYN: PROT_NONE
  reservation (kernel-chosen free
  range, bias % max_align == 0)
  or ET_EXEC: MAP_FIXED_NOREPLACE
  reservation at the fixed vaddrs
  per PT_LOAD: MAP_FIXED file map
  + anon bss tail + padzero
arch_manual_map_interp(host ld.so)
  (only if main has PT_INTERP)
arch_manual_build_stack()
  8 MiB + guard page, strings,
  argc/argv/envp, auxv below
dup stdio fds (>=3), pipe2(errpipe)
fork ─────────────────────────────────────▶ close(errpipe[0])
                                            dup2 stdio onto 0/1/2 (if given)
                                            close inherited fds >= 3
                                              except errpipe + trap log
                                            setenv(ARCHBOX_IDS, prebuilt)
                                            arch_trap_install(log_fd)  ★ FIRST
                                            reset signals -> SIG_DFL
                                              except SIGSYS; empty mask;
                                              alarm(0)
                                            close(errpipe[1]) ══EOF══════▶ parent returns pid
                                            arch_manual_launch_mapped(sp, entry):
                                              mov sp,…; zero x0–x30 (x16 =
                                              entry); x30=0; br entry ──────▶ ld.so _dl_start
                                                                              (or main _start
                                                                              if static)
read errpipe: EOF = launched;       (never returns)
  int = child errno, reap + return -1
munmap own image/stack copies,
free strings, return pid
```

Notes on the diagram:

- **Error pipe without execve.** `loader.c` relies on `O_CLOEXEC` closing
  the write end at successful `execve`. There is no exec here, so the
  child closes the write end itself immediately before the jump; EOF is
  the success signal. On pre-jump failure the child writes one `int`
  errno and `_exit(127)`s; the parent reaps and returns `-1`. The parent
  does **not** `waitpid` on success — call `NativeLoader.waitGuest(pid)`.
- **Trap install order.** In the child, `arch_trap_install()` runs first,
  before any guest code can make a trapped syscall. Mapping/stack work
  is already done (in the parent), so there is no window where guest code
  runs unfiltered, and no window where the child needs an allocator.
- **Jump.** `arch_manual_launch_mapped(sp, entry)`:
  `mov x16, entry; mov sp, sp_in; mov x30, xzr; mov x0..x15, x17..x29,
  xzr; br x16`. On aarch64 there are **no entry arguments in registers**:
  both glibc/musl `ld.so` (`_dl_start` takes the stack pointer) and a
  static `_start` read `argc/argv/envp/auxv` from `[sp]` only. `x30=0`
  mirrors the kernel: a guest entry that returns faults, exactly as
  after a real exec. Entry = interpreter entry when `PT_INTERP` exists,
  else the main entry (bias-adjusted for `ET_DYN` static-PIE).

## ELF mapping rules implemented

- Parse ELF64 header + program headers from a host fd (`pread`), validate
  `ELFMAG`/ELFCLASS64/LSB/`EV_CURRENT`, `EM_AARCH64`, `ET_EXEC|ET_DYN`,
  `e_phentsize`, phdr bounds against the file (incl. `PN_XNUM` via section
  header 0), `p_filesz <= p_memsz`, power-of-two `p_align`, page congruence
  of `p_vaddr`/`p_offset`. Wrong arch/format → `-1/ENOEXEC`.
- `PT_LOAD`: `MAP_PRIVATE|MAP_FIXED` file mapping at
  `align_down(bias+p_vaddr)` from `align_down(p_offset)` with
  `PROT_READ/WRITE/EXEC` from `PF_R/W/X`; anonymous tail for
  `p_memsz > p_filesz`; `memset` padzero of the last file page beyond
  `p_filesz` (with a temporary writable `mprotect` for read-only segments).
- `ET_DYN`: total span reserved `PROT_NONE` first (kernel picks free
  space ⇒ cannot overlap app mappings; optional `main_base_hint` tried
  with `MAP_FIXED_NOREPLACE`, busy hint falls back to auto). The base is
  shifted inside the reservation so `load_bias % max(p_align) == 0`;
  slack head/tail is unmapped. Segments then `MAP_FIXED` over it.
- `ET_EXEC`: span reserved at the absolute vaddrs with
  `MAP_FIXED_NOREPLACE` — a clash with an app mapping fails cleanly in
  the parent with `EADDRINUSE` instead of clobbering host memory.
- `PT_PHDR` absent: `AT_PHDR` = bias + start of the `PT_LOAD` containing
  `e_phoff` (normally the first segment), falling back to `bias+e_phoff`.
- `PT_INTERP`: guest string kept in `MappedImage.interp_path`; host path
  is `<rootfs><interp>` (relative interps resolved under the rootfs).
  An interpreter that itself carries `PT_INTERP` is rejected (`ENOTSUP`).
- `MappedImage` = `{base, entry, phdr, phnum, interp_path, load_bias,
  map_lo, map_len, e_type}`; `base` is the mapped address of the lowest
  page-aligned PT_LOAD vaddr (== load bias for typical ET_DYN).

## Guest stack + auxv

8 MiB usable stack (param-adjustable) above one `PROT_NONE` guard page,
`mmap`ed read/write in the parent. Strings (`argv`, `envp`, `AT_EXECFN`,
`"aarch64"` platform, 16 `getrandom()` bytes) are copied in; pointers and
words are laid out from a 16-byte-aligned `sp`:

```
[sp] argc, argv[0..argc-1], NULL, envp[0..envc-1], NULL,
     AT_PHDR(main bias+phdr), AT_PHENT, AT_PHNUM(main),
     AT_PAGESZ(actual pagesize, 4096 on target), AT_ENTRY(main entry),
     AT_FLAGS=0, AT_BASE(interp base, only with interp),
     AT_EXECFN(guest path), AT_PLATFORM("aarch64"),
     AT_UID/EUID/GID/EGID(fake params; suid=uid, sgid=gid),
     AT_SECURE=0, AT_HWCAP/AT_HWCAP2(host getauxval, captured pre-fork),
     AT_CLKTCK=100, AT_RANDOM(ptr to the 16 stack bytes),
     AT_NOTELF(10)=0, AT_NULL=0 terminator
```

`argv[0]` is the **guest** program path and there is no
`ld.so --library-path` prefix (unlike `loader.c`'s execve invocation):
jumping straight to the interpreter entry is what the kernel does, and
`ld.so` finds the main program via `AT_PHDR/AT_ENTRY/AT_BASE`. Env policy
mirrors `loader.c`: whitelist (`LANG LC_ALL TZ TERM
ARCHBOX_TRAP_LOG_FD`), caller pairs, then authoritative `ARCHBOX_ROOT` +
`ARCHBOX_IDS=<fake ids>`, then host-prefixed `PATH`/`LD_LIBRARY_PATH`/
`HOME` defaults (host-prefixed `LD_LIBRARY_PATH` is load-bearing — the
guest ld.so opens those entries before any shim constructor runs; see
Risks).

## JNI + Kotlin spec (`com.archbox.ManualLoader`)

Named export for the spec signature (stdlib inherited unchanged), plus an
fd-taking overload reached via `RegisterNatives` (overloads cannot bind
by short JNI name alone). `killGuest`/`waitGuest`/`lastError` are **not**
duplicated: reuse `NativeLoader`'s on the returned pid.

```kotlin
package com.archbox

object ManualLoader {
    init { System.loadLibrary("archloader") }

    /** Spec form: child inherits fds 0/1/2 unchanged. Returns pid > 0, or -1 (see NativeLoader.lastError()). */
    @JvmStatic
    external fun execMapped(
        rootfsPath: String,
        programAbsPathInGuest: String,
        args: Array<String>,
        envPairs: Array<String>,
        fakeUid: Int,
        fakeGid: Int,
    ): Long

    /** Extended form: fds dup2()d onto 0/1/2 in the child (<0 = inherit), mirroring NativeLoader.execGuest. */
    @JvmStatic
    external fun execMapped(
        rootfsPath: String,
        programAbsPathInGuest: String,
        args: Array<String>,
        envPairs: Array<String>,
        fakeUid: Int,
        fakeGid: Int,
        stdinFd: Int,
        stdoutFd: Int,
        stderrFd: Int,
    ): Long
}
```

`map_load.c` also carries a **weak** `JNI_OnLoad` that registers
`ManualLoader` if it is the only loader TU. If `loader.c`'s strong
`JNI_OnLoad` is linked into the same `.so` it wins, so add three lines
there at integration (both `.so`s then register both classes):

```c
/* in loader.c JNI_OnLoad, after NativeLoader registration: */
extern int arch_manual_register_natives(void *vm); /* or include map_load.h */
(void)arch_manual_register_natives(vm);
```

CMake: add `map_load.c` to the existing `libarchloader.so` sources (same
directory as `loader.c`/`trap.c`; `trap.h` resolves locally). No new
libraries, no new permissions. The spec-signature named symbol works even
without registration; the fd overload needs the registration above.

## Risks

- **`__thread` handler state vs guest TLS (real, currently dormant).**
  The guest `ld.so` installs guest TLS with `set_tlbi`/arch_prctl `SET_FS`,
  overwriting the host thread pointer for the whole child process.
  `trap.c`'s handler touches one `__thread` flag (`t_in_passthrough`) on
  pass-through paths only — after the jump that flag is guest-TLS memory.
  Today this is safe because the integrated filter answers the skeleton
  set with `SECCOMP_RET_ERRNO` (no handler invocation) and only
  `ALLOW`s/`ERRNO`s reach the guest otherwise. **If `TRAP` entries are
  ever re-enabled in `trap.c`, the handler must first be made TLS-free
  (plain globals) or replaced by a guest-side shim** — a trapped syscall
  in guest code would then run host handler code under guest TLS.
  Relatedly, the child never returns to host libc after the jump; do not
  add post-launch cleanup on that path.
- **Host memory/signals/fds remain in the guest.** No execve means no
  fresh mm: the guest process still contains every app mapping (ART,
  bionic libc, the mapper itself), all host signal dispositions except
  those reset in the child, and — mitigated by the child's
  `close_range` sweep (fallback: bounded close loop) — the app's fds.
  Guest code that scans `/proc/self/maps` or enumerates fds sees the
  host. The reservations are `PROT_NONE`/file-mapped at kernel-chosen
  addresses away from app mappings, and `MAP_FIXED` is only ever aimed
  inside our own reservations (ET_EXEC uses `NOREPLACE`), but a guest
  `mmap(NULL)` can still land anywhere free, including over nothing we
  own — same as a real process. Nested guest `execve` is still broken
  (host `PT_INTERP` path does not exist in the rootfs) — unchanged from
  `loader.c`.
- **TLS is the entry point's job.** This layer creates none. Dynamic
  guests get static TLS from their own `ld.so`; static guests from their
  `_start` via `AT_PHDR`. A guest that assumes host-bionic TLS (e.g. a
  bionic-linked shim preloaded into the guest) will misbehave — the shim
  must be guest-glibc-linked, as already documented for `pathshim.c`.
- **W^X / execmem / SELinux.** Mapping rootfs files `PROT_EXEC` from
  app-private storage can be denied on some OEM/Android versions
  (`execmem`, noexec mounts) even though no `execve` happens. This is
  the most likely field failure; the mapping step fails in the parent
  with the real errno (no half-started child), so it is diagnosable via
  `lastError()`. Rootfs placement/extraction is the integrator's problem
  (same caveat as `modules/native-loader/README-INTEGRATION.md`).
- **Env leakage by design.** Host-prefixed `PATH`/`LD_LIBRARY_PATH`/`HOME`
  defaults are visible inside the guest (needed pre-shim, see above).
  Override them in `envPairs` if the guest-glibc shim is preloaded early
  enough to rewrite lookups — but `LD_LIBRARY_PATH` overrides must stay
  host-real paths or the guest ld.so will not find `libc.so.6`.
- **16 KiB pages.** `AT_PAGESZ` and all alignment use the real
  `sysconf(_SC_PAGESIZE)` (4096 on current aarch64 Android; correct on
  16 KiB-page kernels too). Segment congruence checks use the same size.
- **`AT_NOTELF` (10) = 0** is emitted before the `AT_NULL` terminator for
  loaders that key off its presence; glibc/musl ignore unknown aux types
  (value 0 also means "not secure" if a libc reads it that way). Drop
  the pair in `arch_manual_build_stack()` if a guest libc ever objects.
- **`setenv` in the child** (see Sequence) and the `close_range`/signal
  reset loops run post-fork before the jump. They are single-threaded in
  the child, but a hostile lock state in copied glibc/bionic malloc could
  still wedge `setenv` — if that ever bites, move the ids into
  `arch_trap_install`'s env source instead (its reload precedence already
  reads `ARCHBOX_IDS`/`ARCHBOX_FAKE_UID` from the environment).

## Test plan (`/bin/true` first)

1. **Build check** (NDK r27, arm64-v8a): add to `libarchloader.so`, build.
   No gradle run needed for the check itself if built via CMake directly.
2. **`/bin/true`**: `ManualLoader.execMapped(rootfs, "/bin/true", [], [],
   0, 0)` → pid > 0; `NativeLoader.waitGuest(pid) == 0`; trap log shows
   **no** SIGSYS-159 death (the regression this module fixes — compare
   with `NativeLoader.execGuest` on the same binary). Log
   `main base/entry/phdr`, interp base, and `sp` from the parent side
   (temporary `__android_log_print`) to eyeball the reservations.
3. **Auxv sanity**: run a guest binary that prints
   `getauxval(AT_PHDR/AT_ENTRY/AT_BASE/AT_UID/AT_HWCAP/AT_RANDOM)` (or
   `LD_DEBUG=libs,files` via envPairs) and check AT_PHDR points into the
   logged main reservation, AT_BASE = logged interp base, AT_UID = the
   fake uid passed, AT_RANDOM differs run-to-run.
4. **Args/env**: `/bin/echo`-equivalent or a hello-world guest built for
   Arch: argv passthrough (argv[0] = guest path), env override wins over
   defaults, `ARCHBOX_ROOT`/`ARCHBOX_IDS` forced.
5. **Failure paths** (all must return -1 pre-fork or via pipe, parent
   alive, no leaked mappings across repeats): missing program
   (`ENOENT`), non-aarch64 ELF (`ENOEXEC`), ELF with bogus `PT_LOAD`
   (`EINVAL`), missing interpreter (`ENOENT` from map step), ET_EXEC
   hello-world (fixed-address reservation), static ET_DYN hello-world
   (no interp: jump straight to main entry, `AT_BASE` absent).
6. **Stress**: loop 50× `/bin/true`; check `/proc/self/maps` reservation
   count and fd count are stable in the parent (cleanup on both paths),
   and children exit 0. Then a real binary (`/usr/bin/env` or a shell)
   with the guest-glibc shim preloaded if available.

## Integration checklist

1. Copy `map_load.c/.h` beside `loader.c/trap.c`; add `map_load.c` to the
   `libarchloader.so` source list. (`trap.h` include resolves locally.)
2. Add the 2-line `arch_manual_register_natives(vm)` call to `loader.c`'s
   `JNI_OnLoad` (weak `JNI_OnLoad` here covers standalone builds).
3. Add `ManualLoader.kt` (spec above) next to `NativeLoader.kt`.
4. Call `execMapped` from the launcher instead of `execGuest` for the
   first guest program; keep `waitGuest`/`killGuest` from `NativeLoader`.
5. Run the test plan on device; record trap log + exit codes next to the
   `execGuest` SIGSYS-159 baseline in `docs/m1-trap.md`.
