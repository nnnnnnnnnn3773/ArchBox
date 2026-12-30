# m3-execve — guest `execve` chain for the manual-map loader

**Status: design + C skeleton (staging).** Nothing here is wired into
`app/` yet; integration is a checklist (§10) for the main session,
coordinated with the separate manual-map loader workstream that owns
`arch_map_and_jump()`.

## 0. Problem and current state

Today (`app/src/main/cpp/loader/`):

- `loader.c` launches the guest by kernel-`execve()`ing the guest's
  `ld-linux-aarch64.so.1` as a host program
  (`<rootfs>/lib/ld-linux-aarch64.so.1 --library-path … <rootfs><prog>`).
- `trap.c` installs a seccomp `SECCOMP_RET_TRAP` filter + SIGSYS handler
  answering identity/capability/`uname`/`prctl`/signal syscalls and
  errno-ing the dangerous set — but **`__NR_execve`/`__NR_execveat` are
  not trapped**, and `pathshim.c` lists `execve` as a known gap.
- So a guest-spawned program (`bash` → `ls`) would kernel-exec the
  *host* path `/usr/bin/ls` (nonexistent in the Android sandbox) with
  the guest ELF's `PT_INTERP /lib/ld-linux-aarch64.so.1` (also
  nonexistent at the host root). Nested guest exec is simply broken.

Under the manual-map loader the guest image is mapped in-process and
never kernel-exec'd, which changes the fix: intercept guest
`execve`/`execveat` in the trap handler and **re-exec the loader
binary itself**, letting the new loader image map the new program.
The kernel only ever execs one host file — the loader bin, shipped in
`jniLibs` where Android permits app `execve()`.

| File | Role |
|---|---|
| `execve_reentry.h` / `.c` | `arch_guest_execve_reenter()` / `…_execveat_reenter()`: in-rootfs resolver (m1-resolver rules), shebang flattening, `ARCHBOX_STATE` build, raw loader re-exec. Handler-safe: no malloc/stdio/locks. |
| `trap_execve_hook.h` / `.c` | Trap-handler bridge: guest-vs-loader caller discrimination (PC/LR range), sentinel pass-through, `arch_trap_handle_execve_entry()` for `trap.c` to call. |
| `trap_execve_patch.inc` | Exact insertions for integrated `trap.c` (dispatcher branch, filter IP-range/sentinel block, `arch_trap_current_ids_string()`, handler-only install + 512 KiB altstack, state recording in `arch_trap_install()`). Not compiled as-is. |
| `archloader_main.c` | Standalone loader-bin `main()`: phase1 (launch) / phase2 (re-exec) split. |
| `inplace_execve.h` / `.c` | Documented in-process fallback (pseudocode + stub). |
| `archloader_text_range.ld` | Optional linker fragment defining `__arch_loader_text_start/end` around `.text.archload`. |
| `CMakeLists.snippet.cmake` | `archloader-bin` executable target (dynamic PIE default; `-static-pie` option), packaged as `libarchloader-bin.so`. |

## 1. Architecture

```
guest bash ──execve("/usr/bin/ls", argv, envp)──▶ svc (guest libc text)
        │  trapped by seccomp filter (execve block, §4)
        ▼
arch_sigsys_handler (trap.c)
        └─▶ arch_trap_handle_execve_entry()          [trap_execve_hook.c]
                │ caller PC/LR inside loader text? ──yes──▶ sentinel
                │ no                                        pass-through
                ▼ guest
        arch_guest_execve_reenter(state, path, argv, envp)
                │ resolve in rootfs (§6) · shebang flatten (§7)
                │ build ARCHBOX_STATE env (FIRST entry, §2)
                │ restore guest mask, SIGSYS stripped (§8)
                └─▶ raw svc execve(loader_bin)   [svc in .text.archload]
                                │ kernel execs the one host binary
                                ▼
                    archloader-bin phase2 (ARCHBOX_STATE present)
                                │ handler reinstalled FIRST (§3)
                                │ mask sanitized · filter verified
                                └─▶ arch_map_and_jump() ──▶ guest ls entry
```

Why `/proc/self/exe` works as the loader path: the process image is
the loader bin from phase1 onward — the manual mapper maps the guest
*in this process* and never kernel-execs it — so `/proc/self/exe`
stays `…/libarchloader-bin.so` for every nested generation. The path
is captured once (`arch_execve_state_capture_self()`, readlink +
`dladdr` + `/proc/self/maps`) into the cached state and reused;
`execve(reenter)` never re-derives it from anything guest-controlled.
One caveat: a `libarchshim` copy embedded in a *host* process would
read the host's `/proc/self/exe`, so the mapper/launcher must seed
`loader_bin` (from `nativeLibraryDir/libarchloader-bin.so`) via
`arch_trap_execve_set_state()` before the guest starts; phase2
capture then keeps it correct across generations.

## 2. `ARCHBOX_STATE` format

First env entry of every re-exec'd loader image (phase2 finds it by
position, not by scanning — and any guest-supplied duplicates are
dropped by reenter before they can shadow it):

```
ARCHBOX_STATE=<rootfs>|<guestExe>|<hostExe>|<fakeIds>|<alreadyFiltered=1>
```

| Field | Meaning |
|---|---|
| `rootfs` | Host-absolute rootfs path, no trailing `/` (`/` itself allowed). The confinement anchor for every later resolution. |
| `guestExe` | Guest-absolute program the guest asked to exec (normalized; for scripts, the *script's* guest path). Becomes `AT_EXECFN`/argv0 basis in the new image. |
| `hostExe` | Host-absolute file the mapper must map: the final ELF after shebang flattening (for scripts this is the interpreter ELF, *not* the script — intermediate script host paths travel as guest argv, §7). |
| `fakeIds` | `ruid,euid,suid,rgid,egid,sgid` snapshot from trap.c's handler cache at trap time (guest `setuid`-family mutations ride along). |
| `alreadyFiltered` | `1` in all reenter-emitted states: the seccomp filter is already installed in this lineage (it survives execve). `0` is accepted by the parser for manual testing; phase2 then installs a fresh filter (see §3 step 4). |

Grammar rules (strict v1, `arch_format_state_value` /
`arch_parse_state_value`):

- Exactly 5 `|`-separated fields; no escaping — a field containing
  `|` (i.e. a rootfs/path with a literal pipe in an app-private dir)
  makes formatting fail `-EINVAL` rather than emitting an ambiguous
  string. Android app dirs do not contain `|`; check at provisioning.
- All path fields non-empty and absolute; `fakeIds` all digits/commas
  (validated by trap.c's existing parser at reload).
- Reenter rebuilds the whole entry per generation from its cached
  state (never trusts a guest env copy), sets `alreadyFiltered`
  from live state, and forces the following entries:
  `[0] ARCHBOX_STATE=…`, `[1] ARCHBOX_IDS=<snapshot>`,
  `[2] ARCHBOX_ROOT=<rootfs>`, then the guest envp minus any
  guest-supplied `ARCHBOX_STATE`/`ARCHBOX_IDS`/`ARCHBOX_ROOT`.
- Phase2 **removes** `ARCHBOX_STATE` before building the guest env:
  the guest must never see (or forge) its own re-entry ticket.
  `ARCHBOX_IDS`/`ARCHBOX_ROOT` stay — trap.c/shim already rely on them.
- Reserved: future `|key=value` extension fields *after* field 5
  (v1 parsers reject them today; do not emit until the parser is taught).

## 3. Loader binary phases (`archloader_main.c`)

The bin is a PIE executable named `libarchloader-bin.so` in
`nativeLibraryDir`. `main()` selects the phase by env marker first,
then requires the matching argv marker (a stray inherited
`ARCHBOX_STATE` cannot misroute a launch):

**Phase1 — first launch** (no `ARCHBOX_STATE`):
`[bin, --archbox-launch, <rootfs>, <guestExe>, <hostExe>, <fakeIds>, --, <guest argv[1]…>]`
(the tail is pre-flattened for shebangs by the existing Kotlin
resolver path; guest argv[0] is synthesized as `guestExe`).
Steps: capture self → `arch_trap_install()` (handler + filter with
*this* binary's text range baked in) → publish execve state → map & jump.

**Phase2 — re-entry** (`ARCHBOX_STATE` is the first env entry):
`[bin, --archbox-reexec, <guest argv[0]>, --, <guest argv[1]…>]`
(tail already kernel-flattened by reenter, §7).
Steps, in order:

1. **Install the SIGSYS handler only** (`arch_trap_install_handler_only`,
   trap.c patch §4-in-inc). The filter survived execve; handlers did
   not. This must precede any other libc call that could touch a
   trapped nr — same "handler first" rule as `arch_trap_install()`.
2. **Sanitize the inherited signal mask**: the kernel mask crosses
   execve intact, including any SIGSYS blocking accumulated in the
   handler frame. Clear bit 30 (SIGSYS, §8) and explicitly unblock
   SIGSYS; keep every other bit (it is the guest's intended mask).
3. Snapshot `SIG_IGN` dispositions (ignored signals survive execve;
   caught ones already reset to `SIG_DFL`, which is what a new guest
   image wants). Handed to the mapper in the map request.
4. Verify the filter is really there (`/proc/self/status`: `Seccomp:\t2`).
   `alreadyFiltered=1` but no filter → install a fresh full filter
   *before* mapping; never jump unprotected on the state's say-so.
5. Capture self (`loader_bin`, text range) + publish state to the
   execve hook + reload/publish fake ids → `arch_map_and_jump()`.

The mapper hook is weak: without it the bin parses, installs, logs,
and exits 127. Mapper contract (for the manual-map workstream): map
`host_exe` (PT_LOADs, interpreter/library resolution *inside the
rootfs*), build guest stack/auxv (`AT_EXECFN=guestExe`,
`AT_PHDR/AT_ENTRY/AT_PAGESZ/AT_RANDOM/AT_HWCAP…` per its own design),
apply `sigmask` (SIGSYS already stripped) and `ignored_signals`,
close **every fd it opened** before jumping (no execve intervenes
between map and jump — `O_CLOEXEC` alone does not help there, §5),
then jump to the guest entry. It never returns on success.

**Concrete adapter over the map_load primitives** (the parallel
manual-map workstream's `arch_manual_map_host_path()` /
`arch_manual_map_interp()` / `arch_manual_build_stack()` /
`arch_manual_launch_mapped()`): `arch_map_and_jump(req)` =
map main (`host_exe`) → if `interp_path`, map interp at
`<rootfs><interp_path>` → `arch_manual_build_stack()` with
`req.guest_argv/envp`, `execfn=guest_exe`, uid/euid/gid/egid from
`fake_ids` (the stack request has no suid/sgid fields; the full
six-id truth lives in trap.c state, auxv carries the four) →
close mapper fds → `arch_manual_launch_mapped(sp, interp ?
interp.entry : main.entry)`. Do **not** implement this via
`arch_manual_exec_mapped()`: that entry point forks (parent stays
in the app process), but a guest `execve` must preserve the pid —
bash is `waitpid()`ing this process. Phase2 already *is* the
guest-to-be process; it maps and jumps in place.

## 4. Guest-vs-loader discrimination (trap.c integration)

Three independent mechanisms, belt and braces, because each has a hole:

1. **Filter `instruction_pointer` range (primary).** `seccomp_data`
   carries the svc PC. `build_filter()` gains an execve/execveat
   block: IP inside the recorded loader text range → `ALLOW`
   (kernel runs the raw svc, no trap); otherwise → `TRAP`. This is
   why `arch_loader_raw_execve{,at}()` issue their svc from
   `.text.archload` (inline asm in this module) and **must never be
   replaced by libc `execve()` calls** — a libc wrapper's svc lives
   in bionic's text, outside any loader range.
   The range is recorded at install time: union of
   `__arch_loader_text_start/end` linker symbols (optional `.ld`
   fragment) and every `/proc/self/maps` extent of the loader file
   (`arch_execve_state_capture_self()`), so it covers the bin *and*
   a shim copy, across all PT_LOADs, under ASLR.
2. **Handler LR check (fallback).** On a trapped frame, `regs[30]`
   is the return address into the *caller* of the libc wrapper.
   `arch_execve_caller_is_loader(pc, lr)` accepts either PC or LR in
   range — this catches loader code that (against the rule above)
   called the libc wrapper, e.g. a shim interposer.
3. **Sentinel pass-through (last resort).** If a loader-originated
   execve traps anyway (range unknown `0,0`, stacked platform
   filter), the hook copies path/argv/envp pointers into static
   scratch slots and raw-execs; the filter's sentinel block ALLOWs
   exactly `(arg0==&scratch_path && arg1==scratch_argv &&
   arg2==scratch_envp)` (shifted for execveat), and a `__thread`
   guard turns any residual nested trap into `-ENOSYS` instead of
   infinite recursion. The sentinel is a recursion-avoidance
   device, not a security boundary: a same-uid guest forging those
   three pointer values could pass through — it gains nothing it
   could not do by calling execve directly.

`execve`/`execveat` are deliberately **not** added to trap.c's
`kTrapNrs[]` scan (that scan answers `ERRNO|EPERM`); they get the
dedicated block. All exact insertions: `trap_execve_patch.inc`.

## 5. File descriptors across re-exec

Kernel execve semantics do the heavy lifting — applied twice
(guest→loader here, and the equivalent POSIX step the guest
expected), with identical observable results:

| fd kind | At loader re-exec | In the new guest image |
|---|---|---|
| Guest fd, `FD_CLOEXEC` clear (0/1/2, pipes, redirections, opened files) | survives, same number | survives, same number ✓ (POSIX guest-execve semantics) |
| Guest fd, `FD_CLOEXEC` set | closed by kernel | closed ✓ — timing (at the loader exec instead of a guest exec) is unobservable |
| Loader-internal fds (resolver `open`/`openat2`, maps, status) | opened `O_CLOEXEC` **and closed before** the raw execve | never present ✓ |
| Mapper-internal fds (image file) | n/a (phase2) | mapper must close them before the jump — there is no execve between map and jump to close them for you |
| Trap log fd | must be non-CLOEXEC to survive (existing trap.c rule); phase2 re-derives it from state/env | unchanged |
| `execveat(AT_EMPTY_PATH)` guest fd | guest's own fd untouched by resolver (its `/proc/self/fd` readlink is a copy); closes iff CLOEXEC, as in the kernel | matches kernel |

One timing subtlety: between the trap and the raw execve, other
guest threads keep running with the full fd table (see §9, thread
note). A thread that `dup2`s over a fd in that window races the
re-exec — same class of divergence as the kernel's atomicity, just
wider. Accepted for the skeleton; the in-process fallback widens it
further (§11).

The resolver itself is careful: every fd it opens is `O_CLOEXEC`
and closed before return; confinement fds (`openat2`) are closed
immediately after the `/proc/self/fd` readlink.

## 6. Resolver rules (reenter-side, mirrors `m1-resolver`)

`arch_resolve_guest_program()` implements the m1-resolver pipeline
in C, handler-safe (stack buffers only):

1. **Lexical normalization** of the guest-absolute path (`//`, `.`,
   `..` collapsed; `..` above the guest root → `-EACCES`).
   Relative inputs never reach here — the execve core materializes
   them first (§8 table).
2. **Confinement**: primary `<rootfs><guest path>`, then the pkg
   overlay `<rootfs>/home/archbox/.local/pkg<guest path>` on
   `ENOENT` (overlay is under the primary root, so one confinement
   check covers both). Primary mechanism: `openat2(RESOLVE_IN_ROOT |
   RESOLVE_NO_MAGICLINKS)` against a rootfs dirfd (dirfd as root, so
   absolute targets re-root — `RESOLVE_BENEATH` alone would resolve
   them in the host root and fail), canonical path
   via `/proc/self/fd/<fd>`; fallback when the kernel/Android
   seccomp denies `openat2` (`ENOSYS`/`EINVAL`/`EPERM` — common for
   app processes): a component-wise `lstat`/`readlink` walk with a
   40-expansion cap (`ELOOP` beyond).
   **Deliberate divergence from m1-resolver:** m1 rejects a symlink
   whose canonical target leaves the rootfs (e.g. usrmerge
   `bin -> /usr/bin` absolute links) because the *launcher* must not
   be tricked. Nested guest exec instead uses **chroot semantics**:
   absolute targets re-root under the rootfs, relative targets
   resolve inside it — which is what the guest kernel would do and
   what makes absolute usrmerge links in a rootfs work at all here.
   Both mechanisms implement the same re-rooting rule, so results
   do not depend on `openat2` availability. (One residual
   difference from a real chroot: a symlink target whose `..`
   components lexically climb above the guest root is `-EACCES`
   here rather than clamped at the root — m1-compatible, and such
   links do not occur in sane rootfs layouts.)
3. **Type/permission**: directory → `-EACCES`; no execute bit
   (`st_mode & 0111 == 0`, app-uid approximation of `access(X_OK)`)
   → `-EACCES`.
4. **Shebang** (§7) or **ELF**: magic + `ET_EXEC|ET_DYN` +
   `e_machine==183`, else `-ENOEXEC` (the guest shell's `/bin/sh`
   fallback for ENOEXEC then works as it does on Linux).
   Wrong-arch → `-ENOEXEC` too, matching `binfmt_elf`.

Known skeleton limits: confinement is check-then-open (a symlink
swapped between canonicalization and `open()` races — use the
`openat2` fd directly when that path is taken); the manual walk's
final-component handling follows all links (exec semantics).

## 7. Shebang rules

Kernel `binfmt_script` semantics, first line only, 256-byte line cap
(the kernel's binprm buffer; a longer first line truncates rather
than extending — divergence from m1-resolver's 8 KiB prefix read,
deliberate):

- After `#!`, blanks are skipped; the next token is the interpreter;
  **the rest of the line, trimmed of surrounding blanks, is ONE
  optional argument** — `#!/bin/sh -e -x` passes the single argv
  element `"-e -x"`, never two. Trailing CR stripped; a NUL byte
  ends the line.
- Non-absolute interpreter (`#!python3`) → `-ENOENT` (the kernel
  would not find it either).
- The interpreter is resolved recursively through the *same*
  rootfs pipeline (overlay included), **max 3 script levels**
  (`-ELOOP` beyond), loop-detected on normalized guest paths.
- Flattening is kernel-style, innermost first. For
  `S0(#!/…/S1 -x)` → `S1(#!/bin/sh -e)` → ELF, guest `execve(S0,
  [S0, u1…])` becomes guest argv
  `[S0, "-e", <host S1>, "-x", <host S0>, u1…]`
  and the mapper maps the final ELF interpreter. Reenter computes
  this tail and hands it to phase2 after the `--` separator (§3);
  the mapper just uses it as argv[1..].
- `#!/usr/bin/env python3`: resolves to the `env` ELF with pre-arg
  `"python3"`. Unlike the pre-trap world, `env`'s own subsequent
  `execvp("python3")` produces *absolute* candidate paths
  (`/usr/local/bin/python3`, …) which trap and re-enter normally —
  the env-shebang caveat from the ld.so era is closed by this design.

## 8. `execveat` and relative paths

| Guest call | Reenter handling |
|---|---|
| `execve("/abs/path", …)` | normalize → resolve (§6) |
| `execve("rel/path", …)` | materialize against host cwd (`/proc/self/cwd`) — the guest cwd *is* a host dir in this no-chroot design. If it is under the rootfs, strip the prefix and resolve as a guest path; if outside the rootfs → `-ENOENT` (documented divergence: the kernel would exec the host file; a future virtual-cwd tracker could fix this) |
| `execveat(fd, "")` / `NULL` + `AT_EMPTY_PATH` | `readlink /proc/self/fd/<fd>` → guest path as above. Deleted fd targets → `-ENOENT`; non-path fds (memfd, pipes) → `-ENOEXEC` (memfd exec is a TODO: needs an fd-based mapper path) |
| `execveat(dirfd, "rel", …)` | materialize against `/proc/self/fd/<dirfd>`, same rules |
| `AT_SYMLINK_NOFOLLOW` | lexical primary candidate `lstat` is a link → `-ELOOP` (overlay candidate pre-check is a skeleton TODO) |
| other flag bits | `-EINVAL` (incl. `AT_EXECVE_CHECK`, not yet handled) |

## 9. Signals

- **Mask save/restore.** The trap hook hands reenter the guest's
  pre-trap mask from the trapped `ucontext` (`uc_sigmask`). Reenter
  restores that mask (SIGSYS bit stripped) with a raw
  `rt_sigprocmask` immediately before the loader execve, so the
  kernel carries the *guest's* mask into the loader image; phase2
  then strips SIGSYS again (`arch_execve_sanitize_sigmask`: bit 30,
  signal 31 on asm-generic aarch64) and unblocks it. Restoration on
  failure puts the saved mask back before returning `-errno`.
- **Why strip:** a guest must never block SIGSYS in its real kernel
  mask or traps stop arriving — the same rule trap.c already
  enforces in `handle_rt_sigprocmask`, and the filter's
  `set==NULL` sentinel assumes it. The guest's *sequestered* SIGSYS
  disposition (trap.c) is unaffected: it lives in trap.c state and
  is re-established when phase2 installs the handler.
- **Dispositions.** Caught handlers (including ours) reset to
  `SIG_DFL` at the loader execve — POSIX-correct for the new guest
  image. `SIG_IGN` dispositions survive the execve into phase2,
  which snapshots them (`ignored_signals` in the map request) for
  the mapper to reapply guest-side. Pending signals are preserved
  by the kernel across execve as usual.
- **The handler-less window.** Between the kernel execve into
  phase2 and step 1 of §3, the filter is live but no handler is.
  Phase2 therefore installs the handler before any other libc work,
  and the filter's trapped set was chosen (module loads, mounts,
  execve, …) to exclude syscalls bionic startup needs. On kernels
  where even that is not enough, the loader bin's very first code
  would need to be raw-svc `rt_sigaction` in `_start` — noted as a
  device-test item, not assumed.
- **Altstack.** Reentry uses tens of KB of stack in the handler
  (resolver buffers, resolved-program struct). The trap patch
  installs a dedicated **512 KiB sigaltstack** with `SA_ONSTACK`
  for SIGSYS — mandatory for this module, harmless for existing
  trap.c handlers.
- **Threads (divergence).** A kernel execve stops all threads
  atomically; a handler-side re-exec cannot. Other guest threads
  run during resolution/re-exec and can mutate argv/envp or the fd
  table meanwhile. BASH→ls (the motivating case) is single-threaded
  at execve; multithreaded guests may observe races. The in-process
  fallback (§11) has the same issue, wider.

## 10. Integration checklist (main session)

1. Copy `execve_reentry.{c,h}`, `trap_execve_hook.{c,h}`,
   `archloader_main.c` into `app/src/main/cpp/loader/` (or a sibling
   dir on the include path); apply `trap_execve_patch.inc` to
   `trap.c`/`trap.h` by hand (it is written against current symbols).
2. Link `trap.c + trap_execve_hook.c + execve_reentry.c +
   archloader_main.c` into the `archloader-bin` target per
   `CMakeLists.snippet.cmake`; verify `libarchloader-bin.so` appears
   in the APK (`unzip -l`) and lands in `nativeLibraryDir`.
3. Change `loader.c` phase1 launch: replace the ld.so `execve` with
   an execve of the bin in `nativeLibraryDir`
   (`dladdr(arch_exec_guest)`'s directory + `/libarchloader-bin.so`)
   using the §3 phase1 argv/env contract. Keep the existing CLOEXEC
   error-pipe protocol (a failed bin exec reports errno exactly as
   today's ld.so exec does). The Kotlin m1-resolver still produces
   `hostExe` + flattened tail for the initial program — unchanged.
4. Seed execve state before first guest start (mapper/launcher calls
   `arch_trap_execve_set_state()` with `loader_bin` filled, §1 caveat)
   — or rely on phase1 capture + trap-install recording (patch §5),
   which covers the standard launch path.
5. Manual-mapper workstream implements `arch_map_and_jump()` to the
   §3 contract — the map_load-primitives adapter sketched there
   (weak hook; everything else in this module is inert without it,
   by design).
6. Optional: `pathshim.c` execve interposer fast path (patch §6).
   The trap alone is correct; the shim only saves a round-trip for
   libc callers and must never fall through to a kernel guest-path exec.
7. On-device test plan: phase1 launch of `/usr/bin/bash`; bash spawns
   `ls` (ELF), a shebang script, an `env`-shebang script, relative
   `./tool` and `execveat(dirfd, …)` from a small C guest program;
   `setuid` before exec keeps fake ids; CLOEXEC pipe closed / plain
   pipe survives across the spawn; guest blocks signals, spawns —
   mask preserved minus SIGSYS; kill -SYS… (guest handler sequester
   still answers queries as before). Also verify the phase2
   handler-less window on the target kernel (§9) and `openat2`
   availability under the app seccomp profile (fallback must engage).

## 11. Fallback: in-process image replacement (`inplace_execve.*`)

Instead of re-exec'ing the loader bin, the trap handler could tear
down the recorded guest mappings and map the new image in place,
then `siglongjmp` back to a launch trampoline. Pseudocode in
`inplace_execve.c`; it reuses the same resolver/flattening.

| Aspect | Re-exec (primary) | In-place (fallback) |
|---|---|---|
| Address space for new image | Clean, kernel-built; old image simply gone | Must `munmap` *every* recorded range (PT_LOADs, interp, libs, stack, auxv/random). A missed range leaks or collides; the mapper must record everything, forever |
| Trap handler/filter | Handler resets at execve; phase2 must reinstall (window §9) | Never resets — filter + handler just keep working; no phase2 window |
| Signal dispositions | Kernel semantics for free (caught→DFL, ignored survive, mask survives) | Manual: mapper/trampoline must emulate all three |
| Other threads | Race window = resolver duration in handler | Race window = whole teardown+remap; threads can fault into unmapped ranges mid-swap |
| `FD_CLOEXEC` semantics | Exact (kernel closes at exec) | **Divergence D1:** no execve occurs, so CLOEXEC fds the guest expected closed at exec *stay open* in the new image, same numbers. Fixing it means enumerating fds and closing CLOEXEC ones by hand — doable, but racy vs other threads |
| Failure atomicity | Failure before execve → guest keeps running, returns errno | After first `munmap` there is no image left to return to; a mapping failure is process-fatal |
| `/proc/self/exe`, auxv `AT_EXECFN`, exe symlink | Kernel-maintained, points at loader bin (guest-visible wart, §1) | Whatever the mapper fabricated; if the initial process was the app (shim path), `/proc/self/exe` is the host's — arguably worse |
| Loader code must be re-entrant/multi-callable | No (fresh image each time) | Yes — mapper core must run repeatedly in a live, dirty process |
| SELinux/W^X | Execs a `nativeLibraryDir` file (allowed: §12) | No extra exec at all (its one advantage on hostile OEM policies) |
| Guest-visible state leaks | Fresh TLS, fresh heap — nothing from the old program survives except fds/mask/ignored | Mapper must also reset TLS/heap redzones it owns; old guest heap pages that were *not* recorded mappings (guest `malloc` arenas) remain mapped and discoverable |

Verdict encoded in the skeleton: re-exec primary; in-place only if
a target device refuses `execve()` of the `nativeLibraryDir` bin
(hypothetical OEM policy) *and* the mapper already records every
mapping for other reasons.

## 12. CMake / packaging notes (detail in the snippet)

- `add_executable(archloader-bin …)` with `OUTPUT_NAME
  libarchloader-bin`, output into the library directory so AGP
  packages `libarchloader-bin.so` from `jniLibs` extraction into
  `nativeLibraryDir`, where the app may `execve()` it. Files under
  `filesDir` (where the rootfs lives) are *not* exec-allowed on
  modern Android — never copy the bin there.
- **Dynamic PIE (default):** `PT_INTERP /system/bin/linker64`, no
  special flags beyond the project's existing
  `-z max-page-size=16384`. This is the configuration the design is
  proven against on paper; the raw-svc discipline (§4) exists
  precisely because the libc wrapper lives outside the loader range.
- **Static PIE (`-static-pie`, option OFF):** bionic self-relocating
  static PIE removes the linker dependency; pure-C target so no
  `libc++` static-linking concerns. NDK/device support varies —
  enable only after the §10.7 smoke test passes with it. If clang
  rejects `-static-pie`, stay dynamic; nothing else changes.
- Optional `archloader_text_range.ld` via
  `LINKER:-T…archloader_text_range.ld` + `-DARCHBOX_EXECVE_TEXT_SECTION=1`.

## 13. Risks & open questions

- **Phase2 handler-less window** (§9): needs on-device confirmation
  that bionic startup + our phase2 prologue touch no trapped nr
  before the handler lands. Mitigation if false: raw-svc
  `rt_sigaction` as the first instruction of `_start` (custom entry),
  or filter-side `ERRNO` answers for the execve block until phase2
  signals readiness (format change — avoid unless needed).
- **`openat2` under Android app seccomp** may be blocked (`EPERM`):
  the manual fallback is implemented, but its symlink-walk should be
  fuzzed against the `openat2` path on device (both must agree).
- **Resolver TOCTOU** (§6) and **bogus guest pointers** faulting in
  the handler (inherited trap.c divergence) — accepted, documented.
- **Arg limits:** handler caps (`ARCH_REEXEC_MAX_BYTES` 128 KiB,
  2048 entries) → `-E2BIG` where the kernel would allow more.
  Raising them needs the normal-context bounce (handler rewrites
  ucontext to a trampoline) — a possible v2, deliberately not in
  this skeleton.
- **Relative exec from a host cwd outside the rootfs** → `-ENOENT`
  (§8). Fixing properly means tracking a virtual guest cwd; the
  path shim today does not virtualize cwd either.
- **`memfd:` `AT_EMPTY_PATH`** → `-ENOEXEC` TODO (mapper fd path).
- **Loop guard** covers guest-exec-of-loader-bin; a guest that
  execs itself via a script loop is caught by the 3-level cap.
- **SELinux/OEM variance** on execve-from-`nativeLibraryDir`:
  standard on AOSP; verify per §10.7 before relying on it, fall back
  to §11 only with eyes open about D1.

*Clean-room note: design and code here were written from the
integrated ArchBox sources (`loader/trap.c`, `loader.c`, `pathshim.c`,
`modules/m1-resolver`) and public kernel/Android interfaces; no
external loader project's code was consulted or reproduced.*
