# m1-trap — Tier-0 seccomp trap (staging)

Clean-room replacement for `app/src/main/cpp/loader/trap.c/.h`, based on the
existing skeleton's structure (SIGSYS handler + `SECCOMP_RET_TRAP` filter +
`arch_trap_default_answer()` legacy table + `arch_trap_install(log_fd)` API).
No code was copied from NixBox; syscall semantics are from Linux man pages /
upstream UAPI headers. Not yet wired into `app/` — integration notes at the
bottom.

Files: `trap.c`, `trap.h` (same names/API as the skeleton, plus two new
normal-context helpers: `arch_trap_reload_ids_from_env()`,
`arch_trap_publish_ids_to_env()`).

## Implemented vs TODO

| Area | Syscalls | Answer in `trap.c` | Status |
|---|---|---|---|
| Identity getters | `getuid geteuid getgid getegid` | Cached fake ids (default all `0`) | ✅ implemented |
| Identity getters | `getresuid getresgid` | Writes cached triple to non-NULL out-ptrs, returns 0 | ✅ implemented |
| Identity setters | `setuid setreuid setresuid setgid setregid setresgid` | Mutate cache. Fake-root (euid/egid 0) may set anything; non-root only to current real/eff/saved, else `-EPERM`. `-1` = no-change for re/res forms, `-EINVAL` for plain `setuid/setgid(-1)` and ids > INT_MAX. Saved-id update follows the man-page setreuid rule (simplified for setres*) | ✅ implemented (documented simplifications) |
| fs ids | `setfsuid setfsgid` | **No-op**, returns current euid/egid. Kernel returns *previous* fsuid; we don't track fsuid separately, so under the fsuid==euid invariant that's the same number. Silently ignored when disallowed, like the kernel | ✅ stub-by-design (see Risks) |
| Groups | `getgroups` | One group: `0` for fake-root, else egid. `size==0` → returns count 1; NULL list with size>0 → `-EFAULT` | ✅ implemented |
| Groups | `setgroups` | egid-root: no-op `0` (list not read/stored); else `-EPERM` | ✅ implemented |
| Capabilities | `capget` | V3: 2×u32, all-ones effective/permitted/inheritable for fake-root, zeros otherwise. V1/V2: 1 word. Unknown version `-EINVAL`, NULL hdr `-EFAULT`. pid ignored | ✅ implemented |
| Capabilities | `capset` | No-op `0` (version validated). Capabilities are fabricated, never real | ✅ implemented |
| `uname` | `uname` | Real kernel pass-through into scratch (filter sentinel, below), then patch: `nodename="archbox"`, `release="7.4.0-archbox"`, `version="#1 SMP PREEMPT_DYNAMIC archbox"`, `domainname="(none)"`; sysname/machine from kernel. Kernel error propagated | ✅ implemented |
| Privileged ops | `mount umount2 pivot_root delete_module init_module finit_module kexec_load kexec_file_load` | `-EPERM` (changed from skeleton `-ENOSYS`). Never faked-success, never real | ✅ implemented |
| Namespaces | `unshare setns` | `-EPERM`. Deliberately **not** fake-success: returning 0 would lie about isolation we don't have (and we have no `CLONE_NEWUSER` path) | ✅ implemented |
| Process creation | `clone3` | `-ENOSYS` (known-safe: glibc/musl fall back to `clone()`) | ✅ kept from skeleton |
| Filter mgmt | `seccomp` | `-EINVAL` (guests may not stack a second filter over ours) | ✅ implemented |
| `chroot` | `chroot` | Fake-root: no-op `0` (path is not honoured; pathshim/loader own paths). Else `-EPERM` | ✅ implemented |
| `prctl` subset | `PR_SET_NO_NEW_PRIVS(38) PR_SET_DUMPABLE(4) PR_CAPBSET_DROP(24) PR_SET_KEEPCAPS(8) PR_SET_SECUREBITS(28) PR_CAP_AMBIENT(47)` | `0`, no state modelled | ✅ implemented |
| `prctl` subset | `PR_GET_DUMPABLE(3) PR_GET_KEEPCAPS(7)` | `*arg2 = 0` if arg2 non-NULL, return 0 (kernel contract for these two) | ✅ implemented |
| `prctl` subset | `PR_GET_NO_NEW_PRIVS(39) PR_GET_SECUREBITS(27) PR_GET_SECCOMP(21)` | Return 0, **no store**. See “Number/semantics corrections” — for 39/27 the kernel returns the value in the return register and never dereferences arg2, so storing would crash canonical callers like `prctl(PR_GET_NO_NEW_PRIVS)` | ✅ implemented (kernel-correct) |
| `prctl` subset | `PR_CAPBSET_READ(23)` | `1` if `arg2 <= 40` (CAP_LAST_CAP), else `-EINVAL` | ✅ implemented |
| `prctl` other | everything else incl. `PR_SET_SECCOMP(22)` | `-EINVAL` | ✅ implemented |
| Signal protection | `rt_sigprocmask` | Guest set copied to scratch, SIGSYS bit (31 → bit 30) stripped, real syscall pass-through with cleaned set; oldset written by kernel to guest ptr. Query (`set==NULL`) is filter-ALLOWed straight to kernel. `sigsetsize != 8` → `-EINVAL` | ✅ implemented |
| Signal protection | `rt_sigaction` | Filter special-case on signum only: **every** SIGSYS call (installs and queries) traps; all other signals go straight to the kernel. Guest SIGSYS action is **sequestered** (stored separately, never installed — kernel disposition stays ours); any oldact (install or pure query) returns the previous sequestered action (or ours if none stored). `sigsetsize != 8` / bad signum → `-EINVAL` | ✅ implemented (SIGSYS-only sequester) |
| Device nodes | `mknod mknodat` | `-ENOSYS` (skeleton answer kept) | ⏳ TODO: `-EPERM` for device nodes, placeholder FIFO under rootfs/tmp |
| Mounts (fake success) | `mount umount2` | `-EPERM` now | ⏳ TODO: fake `0` for guest-local tmpfs/proc/shmem under `$ARCHBOX_ROOT` after pathshim rewriting, if a guest turns out to need it |
| `clone3` emulation | `clone3` | `-ENOSYS` fallback only | ⏳ TODO: translate `clone_args` → real `clone()` if a guest hard-requires clone3-only flags |

### Pass-through mechanism (uname, rt_sigprocmask)

Pass-through syscalls are themselves trapped, so a naive raw `svc` from the
handler would re-trap forever. Two mechanisms, belt and braces:

1. **Filter sentinel (primary).** `build_filter()` is built at install time
   from runtime addresses. Before the nr scan it ALLOWs exactly:
   `uname` with `arg0 == &g_uname_scratch`, and `rt_sigprocmask` with
   `arg1 == &g_sigmask_scratch` or `arg1 == NULL`. The nr scan (which still
   lists both nrs) traps everything else. `rt_sigaction` gets its own
   special case (trap iff `arg0 == SIGSYS`, else ALLOW).
2. **`__thread int t_in_passthrough` guard (safety net).** Set around the
   raw `svc` in `arch_raw_syscall6()`. If a pass-through still re-traps
   (e.g. the Android platform filter below ours traps `uname` and wins, or
   sentinel address mismatch), the nested handler answers `-ENOSYS` and
   skips that `svc` instead of recursing; the outer handler sees `-ENOSYS`
   as the raw result and propagates it. Degraded, but never a hang/stack
   overflow.

Filter jumps are emitted as placeholders and patched by label after all
sections are emitted (install-time only), replacing the skeleton's
hand-computed offsets.

### Number/semantics corrections vs the M1 brief

Verified against upstream `include/uapi/linux/prctl.h` (header macros win
in code via `<sys/prctl.h>`, literals are fallbacks only):

- `PR_GET_SECCOMP` is **21**, not 31 (31 = `PR_TASK_PERF_EVENTS_DISABLE`).
- `PR_GET_SECUREBITS` is **27**, not 48.
- `PR_GET_NO_NEW_PRIVS(39)` / `PR_GET_SECUREBITS(27)` return their value in
  the return register; arg2 is not a pointer. The brief's “write 0 to arg2”
  for these two would segfault canonical callers that pass no pointer.
  Implemented as: return 0, no store. (`PR_GET_DUMPABLE` /
  `PR_GET_KEEPCAPS` *do* store through arg2 and are implemented that way.)

## State across exec

Kernel credentials survive `execve` and are per-thread; ours are six cached
ints (`g_ruid…g_sgid`, default `0,0,0,0,0,0` = guest boots fake-root) plus
one cached string buffer `g_ids_env[96]` holding `ARCHBOX_IDS=r,e,s,rg,eg,sg`.

- **Install time (normal context only):** `arch_trap_install()` calls
  `arch_trap_reload_ids_from_env()` then `arch_trap_publish_ids_to_env()`.
  Reload precedence: valid `ARCHBOX_IDS` > `ARCHBOX_FAKE_UID` (+
  `ARCHBOX_FAKE_GID` twin) > defaults. Publish formats `g_ids_env` and
  (re)points the `environ` slot for `ARCHBOX_IDS` **at that static buffer**
  (calling `setenv()` only if the entry is entirely missing).
- **Handler:** setters mutate the six ints and call
  `sync_ids_env_cache()`, which reformats the *same* static buffer in place
  with hand-rolled formatting. `setenv()/unsetenv()/getenv()` are **not**
  async-signal-safe (they may allocate/lock) and are never called from the
  handler — the handler reads env-derived state only from the cache that
  install refreshed.
- **Persistence:** a guest `execve(path, argv, environ)` passes `environ`,
  whose `ARCHBOX_IDS` slot points at the live buffer, so the child image
  (whose shim constructor reinstalls the trap) re-reads the current ids.
  Fork without exec copies the cache (COW) — correct per-process semantics.

Known holes in that design (Tier-1 fixes, in the shim, not here):

- Guest code that `unsetenv("ARCHBOX_IDS")`, `clearenv()`, or builds a
  fresh envp from its own copy breaks the pointer. Fix: interpose `execve`
  in pathshim and call `arch_trap_publish_ids_to_env()` before exec
  (that's what the exported helper is for).
- Guest code that snapshots `getenv("ARCHBOX_IDS")` once at startup and
  reuses the string won't see handler mutations (it sees the buffer only
  if it re-reads `environ`).
- Multiple threads share one credential triple (kernel creds are
  per-thread). Programs doing per-thread `setuid` will see process-wide
  fake ids.

## Handler safety rules (maintained here)

- No `malloc`/stdio/`setenv`/`getenv`/locks in any handler path.
  Allowed: `write(2)` to the cached log fd (`log_fd` arg wins; else
  `ARCHBOX_TRAP_LOG_FD` parsed once at install; else disabled),
  `memcpy`/`strlen` (POSIX async-signal-safe list), raw `svc #0`.
- Identity mutation is plain 32-bit int stores to `sig_atomic_t` fields;
  `SIGSYS` is blocked while its handler runs, so a mutation cannot be
  interrupted by a nested trap on the same thread.
- Guest pointer dereferences (getresuid out-ptrs, `uname`/`capget`
  buffers, sigaction/sigset structs, `prctl` GET out-ptrs) fault in the
  handler instead of returning `-EFAULT` on a bogus pointer. There is no
  portable async-signal-safe way to probe guest memory; documented
  divergence, same class as the skeleton.

## Risks

- **Android platform filter stacking.** Filters compose by
  restrictiveness. A syscall the platform policy kills (or traps into a
  handler that isn't ours in some process) cannot be rescued by our
  `TRAP`. Conversely our sentinel ALLOWs only win if no lower filter
  returns something more restrictive for that nr — then the
  `t_in_passthrough` guard degrades `uname`/`rt_sigprocmask` to `-ENOSYS`
  for that caller instead of looping. Test on device per OEM/API level.
- **SIGSYS sequester side effects.** A guest-installed SIGSYS handler is
  stored, never invoked for trap-generated SIGSYS (by design — invoking
  it would break the trap). SIGSYS *queries* do trap (the filter
  special-cases on signum only) and report the sequestered guest
  action, so the guest sees a consistent fiction; the only tell is
  that the handler never runs. A `kill(SIGSYS)` from the guest will
  be interpreted by our handler as a trapped syscall with garbage
  register args — inherent to seccomp-trap designs without a
  supervisor.
- **fsuid/fsgid not modelled.** `setfsuid` is a no-op returning euid;
  file-access checks follow euid. Programs that drop fsuid to read
  files as another user won't get that behaviour (they also won't get
  the real Android uid either — everything is fake-root by default).
- **Fake-root is a guest-visible lie with a real kernel underneath.**
  `capget` says all capabilities, `setuid` succeeds to anything, but
  the real Android uid/caps are unchanged: real `mount` still fails
  (hence `-EPERM` fakes), real file ownership is the app's. Code that
  probes `/proc/self/status` Uids/CapEff will see the truth — Tier-1
  wants `/proc/self/*` faking (plan §M1) which is out of scope here.
- **`PR_SET_NO_NEW_PRIVS` inconsistency (brief-mandated).** Install sets
  the *real* flag (required for unprivileged seccomp) before the filter
  lands, so it is really 1; trapped `PR_GET_NO_NEW_PRIVS` nevertheless
  returns 0 per the brief. Harmless for guests, noted for honesty.
- **Header coverage.** Every nr is `#ifdef __NR_*`. If the NDK/glibc
  sysroot omits a macro (e.g. `__NR_setfsuid` on some bionic header
  sets), that syscall silently runs untrapped against the real kernel
  (real app uid leaking into the guest). Build check: grep the
  preprocessed `kTrapNrs` on the exact NDK 27 / guest-glibc sysroot
  before shipping; add explicit aarch64 fallbacks (getuid=174,
  uname=160, prctl=167, …) only if a gap is actually found.
- **exec survival still needs the shim.** Filter survives `execve`,
  handler doesn't. Without `libarchshim` reinstalling in the guest,
  the first trapped syscall kills the guest with default SIGSYS.
  Long-term, pure-errno answers (`clone3`, `EPERM` group) could move
  to `SECCOMP_RET_ERRNO`, which needs no handler at all.
- **Untested on device.** The BPF label/patch sequence was checked with
  a host-side model simulation (all sentinel/special-case/scan paths,
  including the nr-reload chaining between blocks), but that models
  the *intended* instruction stream, not the compiled C. BPF patch
  arithmetic as compiled, `pc += 4` skipping, aarch64 `svc` inline
  asm, TLS guard, and the `environ` repoint all need an on-device
  smoke test (guest `id`, `uname -a`, `capsh --print`, `su`-style
  setuid drops, `pacman -Syu` start).

## Integration (for whoever lands this in `app/`)

1. Drop `trap.c/.h` over `app/src/main/cpp/loader/trap.{c,h}` (API is a
   superset; `pathshim.c`'s constructor call site is unchanged).
2. `loader.c` env whitelist currently forwards `ARCHBOX_TRAP_LOG_FD`
   only. Add `ARCHBOX_IDS` and `ARCHBOX_FAKE_UID`/`ARCHBOX_FAKE_GID` to
   the whitelist (or have `execGuest` set them in the child env
   directly), and make sure the *initial* guest env carries
   `ARCHBOX_IDS` (even `"0,0,0,0,0,0"`) so `environ` repointing has an
   entry to point at — publish handles the missing case via setenv,
   but an explicit entry is cleaner.
3. The shim constructor already parses `ARCHBOX_TRAP_LOG_FD` and calls
   `arch_trap_install(fd)`; with this version it may pass `-1` and let
   install read the env itself. Keep passing the fd (explicit wins).
4. Rebuild both ways (NDK bionic compile-check + guest-glibc shim
   build, per `modules/native-loader/README-INTEGRATION.md`) and run
   the device smoke test above before trusting the filter patches.
