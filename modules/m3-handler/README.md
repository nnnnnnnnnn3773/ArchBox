# m3-handler — trap_handler2 (staging)

Evolved SIGSYS handler designed to run **inside the guest after the
manual-map jump**: the manual-map loader installs it pre-jump in the
same process image, so no `execve` intervenes and the SIGSYS
disposition survives. That is the precondition the integrated
`app/src/main/cpp/loader/trap.c` lacks (its handler is reset by
`execve`, which is why its filter answers clone3/EPERM-group with
filter-level errno only and its Tier-0 identity/uname/prctl/caps cases
are unreachable in the guest — see `docs/m1-trap.md`).

Fresh clean-room code based on the Tier-0 semantics in
`docs/m1-trap.md` and the integrated trap.c structure. No NixBox code.
Not wired into `app/`; integration contract below.

Files: `trap_handler2.c`, `trap_handler2.h` (this README).

## Integration contract (for loader / m3-pathtrap / m3-execve)

1. Link `trap_handler2.c` into the **loader image** (not a shim loaded
   after exec). Do **not** also install the integrated trap.c filter —
   seccomp filters stack by restrictiveness and two TRAP filters
   cannot both work. Either trap.c (pre-exec window) or handler2 (the
   manual-map design), not both, decides per syscall.
2. Pre-jump, normal context:
   `arch_handler_install(log_fd, fake_ids_or_NULL, host_root_prefix)`.
   `fake_ids` is `int[6] {ruid,euid,suid,rgid,egid,sgid}` or NULL to
   parse `ARCHBOX_IDS`/`ARCHBOX_FAKE_UID`/`ARCHBOX_FAKE_GID` from the
   environment (default all-zero = fake root). `host_root_prefix` is
   the host rootfs path, used only to strip it from `getcwd` results.
   Also call `arch_handler_set_loader_text_range()` with the mapped
   loader/handler text range (preferred over linker symbols
   `arch_loader_text_start/end`, which are copied at install if the
   setter was not used).
3. Per guest thread, the thread-creation path should call
   `arch_handler_arm_altstack()` (sigaltstack is per-thread; install
   arms only the calling thread). See Risks.
4. m3-pathtrap provides a strong `arch_guest_translate_path()` (weak
   passthrough stub in trap_handler2.c until then). m3-execve provides
   `arch_guest_execve_reenter()` (declared weak; absent = execve
   answers `-ENOSYS`). Contracts are in `trap_handler2.h`.

Returns from install: `0` installed, `1` skipped (non-aarch64 or
seccomp unavailable — handler remains installed but inert), `-1`
invalid ids / sigaltstack / sigaction failure. Idempotent.

## How a trap is answered

Handler entry reads **siginfo `si_syscall`/`si_call_addr`** (falling
back to ucontext `x8`/`pc`), then, in order:

1. **Re-entry guard** (`__thread t_in_handler`): a recursive trap
   (passthrough svc re-trapped by a lower platform filter) answers
   `-ENOSYS` in the nested frame and skips its `svc`. Never recurses,
   never touches the scratch lock.
2. **Mask save**: query-only `rt_sigprocmask(SIG_BLOCK, NULL, &saved)`
   via raw `svc` into per-thread storage. The filter sentinel ALLOWs
   `arg1==NULL`, so this does not re-trap under our filter. The kernel
   already blocks SIGSYS while the handler runs (no `SA_NODEFER`, empty
   `sa_mask`); exit restores the saved mask only if the SIGSYS bit
   somehow got set, with the bit stripped.
3. **Loader-range rule**: if `si_call_addr` is inside the loader text
   range, the syscall came from the loader/handler image itself and
   must not get a fake guest answer. It cannot be “run for real” from
   the handler (the `svc` would re-trap), so it is answered `-ENOSYS`
   and skipped. Loader code needing a real trapped nr must issue it
   before install or via a sentinel passthrough form. Handler
   passthrough svcs normally never reach this branch (sentinel ALLOW;
   if a lower filter traps one anyway, rule 1 fires first).
4. **Dispatch** (table below), then answer planted in `regs[0]` with
   `pc += 4`. Every trap is logged to the cached log fd as one
   `archbox-h2 nr=… ret=…` line (this is also the unknown-nr log).

Pass-through mechanism (same scratch-trick family as integrated
trap.c, extended): the filter ALLOWs exactly the `(nr, sentinel arg)`
pairs the handler issues raw svcs with — `uname`/`a0==&g_uname_scratch`,
`rt_sigprocmask`/`a1==NULL||a1==&g_sigmask_scratch`, path syscalls/
`a1==&g_path_scratch`, `getcwd`/`a0==&g_path_scratch`. All other guest
invocations of those nrs TRAP. The `t_in_handler` guard is the safety
net if a lower platform filter traps a sentinel call anyway.

Deviations from integrated trap.c, deliberate in this design:
`rt_sigaction(SIGSYS)` **traps and is sequestered** (safe here because
the handler survives in-guest; trap.c had to ALLOW it because its
handler dies on execve). `clone3`/`seccomp` keep filter-level
`ERRNO ENOSYS`/`EINVAL` **and** handler cases (identical answers; the
handler case covers a platform filter trapping above ours).

## Syscall answer table

| Group | Syscalls | Filter | Handler answer |
|---|---|---|---|
| clone3 | `clone3` | ERRNO `-ENOSYS` | `-ENOSYS` (glibc/musl fall back to `clone()`) |
| Privileged | `mount umount2 pivot_root unshare setns delete_module init_module finit_module kexec_load kexec_file_load` | TRAP | `-EPERM` |
| Filter mgmt | `seccomp` | ERRNO `-EINVAL` | `-EINVAL` (guests may not stack a filter) |
| chroot | `chroot` | TRAP | fake-root (`euid==0`): no-op `0` (path not honoured); else `-EPERM` |
| Device nodes | `mknod mknodat` | TRAP | `-ENOSYS` (Tier-0 skeleton answer kept; TODO `-EPERM`/placeholder) |
| Identity getters | `getuid geteuid getgid getegid` | TRAP | cached fake ids |
| Identity getters | `getresuid getresgid` | TRAP | cached triple to non-NULL out-ptrs, `0` |
| Identity setters | `setuid setgid setreuid setregid setresuid setresgid` | TRAP | mutate cache, kernel-like checks (fake-root any; else only current r/e/s id, else `-EPERM`; `-1` no-change for re/res, `-EINVAL` for plain-form `-1`/ids > INT_MAX; saved-id rules per man pages, setres simplification documented in code) |
| fs ids | `setfsuid setfsgid` | TRAP | no-op, returns euid/egid (fsuid==euid invariant; not tracked) |
| Groups | `getgroups setgroups` | TRAP | one group (egid); setgroups root no-op `0`, else `-EPERM` |
| Caps | `capget capset` | TRAP | fabricated: all-ones for fake-root else 0 (V3=2 words, V1/V2=1); capset no-op `0`; bad version `-EINVAL` |
| uname | `uname` | TRAP (sentinel passthrough) | real kernel result, then `nodename="archbox"`, `release="7.4.0-archbox"`, `version="#1 SMP PREEMPT_DYNAMIC archbox"`, `domainname="(none)"`; sysname/machine from kernel |
| prctl subset | `PR_SET_NO_NEW_PRIVS(38) PR_SET_DUMPABLE(4) PR_CAPBSET_DROP(24) PR_SET_KEEPCAPS(8) PR_SET_SECUREBITS(28) PR_CAP_AMBIENT(47)` | TRAP | `0`, no state modelled |
| prctl subset | `PR_GET_DUMPABLE(3) PR_GET_KEEPCAPS(7)` | TRAP | `*arg2 = 0` if arg2 non-NULL, return `0` (kernel stores through arg2) |
| prctl subset | `PR_GET_NO_NEW_PRIVS(39) PR_GET_SECUREBITS(27) PR_GET_SECCOMP(21)` | TRAP | return `0`, **no store** (39/27 return the value in the return register; storing through arg2 would crash canonical callers) |
| prctl subset | `PR_CAPBSET_READ(23)` | TRAP | `1` if `arg2 <= 40`, else `-EINVAL` |
| prctl other | everything else incl. `PR_SET_SECCOMP(22)` | TRAP | `-EINVAL` |
| Signals | `rt_sigprocmask` (guest set) | TRAP | SIGSYS bit stripped, real passthrough via scratch sentinel; `sigsetsize!=8` → `-EINVAL`. Query (`set==NULL`) is filter-ALLOWed straight to the kernel |
| Signals | `rt_sigaction(SIGSYS)` | TRAP | sequestered: stored, never installed; oldact returns previous sequestered action (or ours). Other signals filter-ALLOWed to kernel |
| Paths | `openat openat2 newfstatat statx faccessat faccessat2 readlinkat` | TRAP (sentinel passthrough) | guest path (a1) → `arch_guest_translate_path()`; translated or verbatim copy in `g_path_scratch`, raw svc from handler with `a1==&g_path_scratch`, other args untouched. Translator `-1`→`-ENAMETOOLONG`, `-2`→`-EFAULT`; unterminated guest path → `-ENAMETOOLONG`. `AT_EMPTY_PATH` NULL/empty handled via empty scratch string |
| Paths | `getcwd` | TRAP (sentinel passthrough) | raw svc into scratch, strip install-time host rootfs prefix if cwd is under it (exact → `/`), bounded copy to guest buf; overflow `-ERANGE` |
| Exec | `execve execveat` | TRAP | delegate to weak `arch_guest_execve_reenter(dirfd,path,argv,envp,flags)`; hook must not return on success. Hook absent/returned, or `execveat` dirfd != AT_FDCWD → `-ENOSYS` |
| Unknown | any other trapped nr | TRAP | log nr/args/ret (one line), `-ENOSYS` |

Path passthrough rules in detail: translation applies only when the
m3-pathtrap helper returns 1 (its contract: guest absolutes under
translated prefixes, `/android/storage` → `/storage/emulated/0`, etc.;
`/proc`, `/dev` allowlist and relatives return 0). Relatives are
copied verbatim and raw-svc'd with the original dirfd — the kernel
resolves them against the host fd/cwd, which is correct while the cwd
is the host rootfs path the loader chdir'd to. Dirfd-relative `..`
escapes above the rootfs are **not** detected (the helper sees only
the string; resolving `/proc/self/fd/<dirfd>` from inside the handler
needs its own sentinel and is Tier-1 work).

## Async-safety audit

Handler-reachable code (handler, dispatch, every `ah2_handle_*`, log,
copy/format helpers, `arch_guest_translate_path` call site):

- **No malloc, no stdio, no getenv/setenv/strtol, no sigaction/
  sigaltstack/prctl calls.** Verified by grep over the handler region:
  those symbols occur only in `arch_handler_reload_ids_from_env`,
  `arch_handler_publish_ids_to_env` and `arch_handler_install*`
  (normal context, install-time). `malloc`/`printf` occur nowhere.
- Allowed and used: raw `svc #0`; `write(2)` to the cached log fd
  (POSIX async-signal-safe; one shot per chunk, partial-write loop
  only); `memcpy` in the bounded formatter; hand-rolled bounded
  string loops (no `strlen` on guest memory anywhere — path copies
  are bounded by scratch capacity, utsname copies bounded by field
  size); `__atomic_*` on the scratch spinlock only.
- State touched: plain `sig_atomic_t` fake ids + in-place rewrite of
  the static `ARCHBOX_IDS=` buffer (no allocation, `environ` pointer
  stays valid); `__thread` guard/mask words; process-global scratch
  buffers under `g_scratch_lock`; install-time-written host prefix
  and loader range (read-only in handler).
- Guest-pointer dereferences (getresuid out-ptrs, uname/cap buffers,
  sigaction/sigset structs, prctl GET out-ptrs, path strings) fault
  in the handler instead of returning `-EFAULT` on a bogus pointer.
  No portable async-signal-safe way to probe guest memory; documented
  divergence, same class as Tier-0.

## Risks

- **Blocking passthroughs run inside the handler.** A blocking
  `openat` (FIFO, device) raw-svc'd from the handler waits on the
  altstack with the interrupted guest context saved in the ucontext —
  semantically the guest thread simply waits, acceptable for M1. But
  it **holds `g_scratch_lock`** for the duration, so other threads'
  trapped path/uname/sigmask passthroughs spin meanwhile (identity/
  prctl/caps answers do not need the lock and still run). Deferred
  execution (queue the work, resume the guest) is the TODO fix;
  per-thread scratch + range-based sentinels would remove the lock.
- **Reentrancy / multithreaded guests.** A recursive trap while
  `t_in_handler` is set answers `-ENOSYS` for the nested syscall
  (its outer raw result sees `-ENOSYS`) — degraded, never a hang.
  But note `SA_NODEFER` is deliberately *not* set, so nested delivery
  relies on the kernel delivering a forced seccomp SIGSYS despite the
  handler-time block — **verify on device** (same open item as
  Tier-0's `pc += 4` check). Fake ids are per-process, not
  per-thread. The scratch spinlock assumes the holder is never the
  spinning thread (guaranteed by the guard) and never dies holding it.
- **Altstack is per-thread in the kernel.** Storage here is a
  64 KiB `__thread` buffer (deviation from a literal “per-process
  static”: one shared buffer corrupts when two threads trap at once).
  Only threads that call `arch_handler_arm_altstack()` are armed —
  install arms the pre-jump thread; guest-created threads need the
  loader's thread hook to arm them, otherwise the handler runs on the
  guest stack (still correct, just re-exposed to tiny guest stacks).
  A guest calling `sigaltstack` itself can disarm/override ours;
  not trapped in M1.
- **Sentinel spoofing.** ALLOW is keyed on argument *values* equal to
  scratch addresses. Guest code that discovers those addresses (same
  process image; `/proc/self/maps` and friends) can pass them
  deliberately and bypass trapping for uname/path nrs. Harmless for
  uname; for paths it only re-opens the *host* path already in the
  scratch buffer. Accepted M1 risk, inherent to the trick.
- **Platform filter stacking.** A lower filter returning something
  more restrictive than ALLOW/TRAP for a sentinel nr degrades that
  passthrough to `-ENOSYS` via the guard. Test per OEM/API level.
- **Path leftovers.** `/proc/self/fd/*` and `/proc/self/cwd` readlink
  results leak host paths; `statx` uid/gid/mount fields are not
  rewritten; `openat2` `->resolve` flags are not validated (a
  `RESOLVE_BENEATH` expectation is silently unenforced);
  `getcwd` with a cwd longer than the 4 KiB scratch returns the
  kernel's `-ERANGE` even if the guest buffer is larger.
- **Fake-root is a guest-visible lie with a real kernel underneath**
  (same as Tier-0): fabricated caps/ids, real Android uid unchanged,
  hence `-EPERM` fakes for mount/module/kexec instead of real calls.
- **Header coverage.** Every nr is `#ifdef __NR_*`; a macro missing
  from the exact NDK/glibc sysroot silently leaves that syscall
  untrapped against the real kernel. Grep the preprocessed trap list
  before shipping; add aarch64 literals only if a gap is found.
- **Untested on device.** Host checks done: brace/preprocessor
  balance and the forbidden-call grep above. Still needs: aarch64
  compile (NDK + guest glibc), BPF patch arithmetic as compiled,
  `pc += 4` skipping, `si_syscall`/`si_call_addr` population by the
  Android kernel, TLS guard + altstack behaviour, manual-map jump
  with the handler live in-guest. No compiler was available on the
  authoring host; nothing was run, graded, or built in `app/`.
