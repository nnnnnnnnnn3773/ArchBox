# M3 ld.so research — why Arch glibc guest dies with SIGSYS before LD_PRELOAD constructors

Context (given by spawning session; not re-verified here): Arch glibc aarch64
`/bin/true` via `ld-linux` dies with SIGSYS (31) under Android app seccomp on
vivo V2352A / Android 16, even with our own seccomp filter disabled, and before
an `LD_PRELOAD` diagnostic shim constructor prints anything. Read-only web
research only; no device commands run, nothing outside this file written.

Evidence tags: **[AOSP-VERIFIED]** read directly in AOSP `android-16.0.0_r4`
tag sources · **[GLIBC-VERIFIED]** read directly in glibc master source ·
**[REPORTED]** third-party on-device reports · **[UNVERIFIED]** plausible but
not checked on this device · **[DISPUTED]** sources disagree.

## 1. Ranked candidates for this death

| # | syscall (nr) | verdict | evidence |
|---|---|---|---|
| 1 | `set_robust_list` (99) | **Most probable killer.** Unconditional call in `__tls_init_tp()`, before rseq, before preload constructors; absent from every AOSP allowlist → `SECCOMP_RET_TRAP` → SIGSYS. Multiple device reports name exactly this nr as the first SIGSYS (strace: `set_robust_list --- SIGSYS {si_code=SYS_SECCOMP, si_syscall=__NR_set_robust_list}`). | [AOSP-VERIFIED] absence + [GLIBC-VERIFIED] site/order + [REPORTED] |
| 2 | `rseq` (293) | **Co-prime suspect.** Same function, immediately after #1; also absent from AOSP allowlists → TRAP. Would be the killer if #1 somehow passed. Tunable can disable it (§3) but that still leaves #1 executing first. | [AOSP-VERIFIED] + [GLIBC-VERIFIED] + [REPORTED] (DSH pitfalls, fexdroid N-002/N-009) |
| 3 | `faccessat2` (439) | Possible only if vivo policy lags AOSP android-16. glibc `access()` probes it first and falls back on ENOSYS; ld.so may call `access` during path search. AOSP android-16 tag *allows* it, so this needs a vivo policy older/narrower than the tag. | [AOSP-VERIFIED]=allow at tag; device behaviour [UNVERIFIED] |
| 4 | `clone3` (435) | Unlikely for `/bin/true` startup: ld.so is single-threaded; glibc only tries clone3 at `pthread_create` (with clone fallback on ENOSYS) and malloc arena creation under contention. Allowed at android-16 tag (was omitted in android-14 [REPORTED]). Becomes relevant at first guest thread. | [AOSP-VERIFIED] allow at tag; [REPORTED] version history |
| 5 | `getuid` family (174-177, 148, 150) | **Ruled out under AOSP policy** (allowlisted; only the *setters* are blocklisted). Modern glibc does not even syscall for AT_SECURE — ids come from auxv (§3). Local note in `E:\linux arm\app\src\main\cpp\loader\trap.c:188` ("ld.so's early getuid() hit a handler-less trap") refers to *our* trap dying on exec handler loss; whether guest ld.so actually calls getuid early is **[UNVERIFIED]** and inconsistent with current glibc source. | [AOSP-VERIFIED] + [GLIBC-VERIFIED] |
| 6 | `getrandom` (278), `prctl` (167, any option), `uname` (160), `set_tid_address` (96) | **Ruled out under AOSP policy**: all allowlisted, no arg filtering in the generated filter. Early stack-canary/pointer-guard bytes come from the `AT_RANDOM` auxv entry, no syscall needed. `set_tid_address` is the first call in `__tls_init_tp` and must have succeeded for execution to reach #1/#2. | [AOSP-VERIFIED] + [GLIBC-VERIFIED] |

Not candidates for *this* death (no caller during `/bin/true` ld.so startup,
but trapped by AOSP policy and relevant later): `io_uring_*` (425-427),
`futex_waitv` (449), `cachestat` (451), `map_shadow_stack` (453),
`set_mempolicy` (237) family, SysV IPC (186-197). See §2/§5.

## 2. Android app seccomp policy

### 2.1 Mechanism [AOSP-VERIFIED]

- Policy is generated: final app allowlist = `SYSCALLS.TXT`
  − `SECCOMP_BLOCKLIST_COMMON.TXT` − `SECCOMP_BLOCKLIST_APP.TXT`
  + `SECCOMP_ALLOWLIST_COMMON.TXT` + `SECCOMP_ALLOWLIST_APP.TXT`
  (`platform/bionic/libc/Android.bp`, `seccomp_syscalls_sources_app`;
  generated `arm64_app_policy.cpp` via `genseccomp.py`).
- `platform/bionic/libc/seccomp/seccomp_policy.cpp`: `Disallow()` pushes
  `SECCOMP_RET_TRAP`, and `_set_seccomp_filter()` appends `Disallow(f)` as the
  default after the generated allow filter. **There is no ENOSYS/EPERM tier in
  the AOSP app policy**: a syscall is either ALLOW, or TRAP → SIGSYS.
  ENOSYS only occurs if a syscall is allowlisted but the kernel predates/
  lacks it (`ni_syscall`).
- One stacked exception: a second range-check filter allows
  `setresuid`/`setresgid` only with uid/gid args inside the app's range
  (`ValidateSetUidGid`); out-of-range → TRAP. (Matches
  `SECCOMP_BLOCKLIST_APP.TXT` android-16: `setresgid` listed, `setresuid`
  deliberately not.)
- Stacked-filter precedence (kernel, seccomp(2) man page): actions resolve
  by precedence `KILL_PROCESS > KILL_THREAD > TRAP > ERRNO > USER_NOTIF >
  TRACE > LOG > ALLOW`. **Our own filter can never soften Android's TRAP to
  ERRNO** — most restrictive wins. Only a SIGSYS handler (if deliverable),
  a ptrace tracer, or patched guest code can convert it.

Sources:
https://android.googlesource.com/platform/bionic/+/refs/tags/android-16.0.0_r4/libc/seccomp/seccomp_policy.cpp ·
https://gitgud.io/aosp/platform/bionic/-/raw/android-16.0.0_r4/libc/SYSCALLS.TXT ·
…/SECCOMP_ALLOWLIST_COMMON.TXT · …/SECCOMP_BLOCKLIST_APP.TXT ·
https://man7.org/linux/man-pages/man2/seccomp.2.html

### 2.2 Per-syscall policy (AOSP android-16 tag, arm64) [AOSP-VERIFIED by direct file read]

ALLOW (in `SYSCALLS.TXT` lp64/all, or allowlist_common at tag):
`getuid/geteuid/getgid/getegid` (174/175/176/177), `getresuid` (148),
`getresgid` (150), `getgroups` (158), `prctl` (167, **all options** — the
generated filter checks nr only), `uname` (160), `set_tid_address` (96),
`getrandom` (278), `clone` (220), `futex` (98), `memfd_create` (279),
`pidfd_open` (434) + `pidfd_send_signal` (424), `close_range` (436),
`statx` (291), `membarrier` (283, allowlist_common), `userfaultfd` (282,
allowlist_common), legacy AIO `io_setup…io_cancel` (0-4, allowlist_common),
`execveat` (281, allowlist_common), `clone3` (435, allowlist_common),
`openat2` (437, allowlist_common), `faccessat2` (439, allowlist_common),
`landlock_*` (444-446, allowlist_common), `fchmodat2` (452, allowlist_common),
`*xattrat` (463-466, allowlist_common), `mseal` (462, SYSCALLS lp64),
core loader set (`openat` 56, `read` 63, `mmap` 222, `mprotect` 226, `brk`
214, `newfstatat` 79, …).

TRAP → SIGSYS (absent from SYSCALLS + both allowlists at tag; verified by
grep of the fetched tag files — none of these names appear):
`set_robust_list` (99), `get_robust_list` (100), `rseq` (293),
`io_uring_setup/enter/register` (425/426/427), `futex_waitv` (449),
`futex_wake/wait/requeue` (454/455/456), `cachestat` (451),
`map_shadow_stack` (453), `set_mempolicy` (237) / `get_mempolicy` (236) /
`mbind` (235) / `migrate_pages` (238) / `move_pages` (239) /
`set_mempolicy_home_node` (450), SysV IPC 186-197 (`msgget…shmdt`),
POSIX mq 180-185, keyring 217-219, `name_to_handle_at` (264) /
`open_by_handle_at` (265), `mount_setattr` (442), `statmount/listmount`
(457/458), `process_mrelease` (448), `memfd_secret` (447).

TRAP → SIGSYS via blocklist (same outcome; listed for handler design):
setters `setuid/setgid/setreuid/setregid/setresgid/setfsuid/setfsgid/
setgroups` (and range-trapped `setresuid`), `mount` (40), `umount2` (39),
`chroot` (51), `acct` (89), `syslog` (116), `init_module` (105),
`delete_module` (106), `reboot` (142), `sethostname` (161),
`setdomainname` (162), `adjtimex` (171), `clock_adjtime` (266),
`clock_settime` (112), `settimeofday` (170), `swapon/swapoff` (224/225).

**[DISPUTED] version/OEM variance:** `pivot_root` (41) is in
allowlist_common (lp64) at the tag, and `unshare` (97)/`setns` (268) are in
SYSCALLS unblocklisted — yet proot's source comment says the Android parent
"commonly installs a seccomp filter that traps
mount/umount/pivot_root/unshare/setns with SIGSYS"
(https://raw.githubusercontent.com/termux/proot/master/src/tracee/seccomp.c).
fexdroid N-002 similarly lists `landlock` as SIGSYS-trapping while citing
main, where the tag allowlists it. Treat per-device policy as
**[UNVERIFIED] until probed on the vivo** (§6); AOSP tag ≠ vivo build.
## 3. glibc timing: what runs before LD_PRELOAD constructors [GLIBC-VERIFIED]

Dynamic-startup order (glibc master; same shape in 2.35–2.44):

1. `_dl_sysdep_start` (`sysdeps/unix/sysv/linux/dl-sysdep.c`): parse auxv
   (`AT_SECURE`, `AT_RANDOM`, `AT_UID/AT_EUID/…` all from the kernel-provided
   auxv — **no getuid-family syscalls**; `__libc_init_secure` was removed in
   2.35), `dl_hwcap_check()` (auxv only), `__tunables_init(_environ)` —
   **GLIBC_TUNABLES is parsed here, before everything below** — `__brk(NULL)`.
2. `dl_main` (`elf/rtld.c`): load main + deps + preloads
   (`openat/mmap/read/newfstatat/close/mprotect` — all allowlisted), then
   `init_tls()` → `call_tls_init_tp()` → **`__tls_init_tp()`**
   (`sysdeps/nptl/dl-tls_init_tp.c`), in this exact order:
   `set_tid_address` (96, allowed) → **`set_robust_list` (99, TRAP)** →
   **`rseq` (293, TRAP unless `glibc.pthread.rseq=0`)**. Then
   `security_init()` (canary/pointer guard from `_dl_random` = AT_RANDOM
   bytes, no syscall).
3. Relocations (`_dl_relocate_object`, incl. aarch64 IRELATIVE/IFUNC —
   resolvers use AT_HWCAP from auxv), `_dl_call_libc_early_init` →
   `__libc_early_init` (`elf/libc_early_init.c`: ctype, pthread early init,
   `__getrandom_early_init`, `__ptmalloc_init` — main-arena `brk/mmap` only,
   **no clone/clone3** in the single-threaded path).
4. Only now `_dl_init` runs constructors in dependency order — **LD_PRELOAD
   shim constructors run here**, i.e. after steps 1–3. A shim that installs a
   SIGSYS handler or interposes libc functions is therefore unreachable for
   the step-2 syscalls. This exactly matches the observed "shim never
   printed".

Notes:
- `[DISPUTED]` One third-party project (camoufox-termux-native README)
  claims "`glibc.pthread.rseq=0` does not help — ld.so self-registers rseq
  before tunables are parsed". Upstream source contradicts this:
  `__tunables_init` (step 1) precedes `TUNABLE_GET(rseq)` in
  `__tls_init_tp` (step 2), and `rseq_register_current_thread` is
  tunable-gated (`sysdeps/unix/sysv/linux/rseq-internal.h`). Caveat: in
  AT_SECURE mode ld.so strips `GLIBC_TUNABLES` from the environment
  (CVE-2023-4911 hardening) — not our case (app uid == euid, AT_SECURE=0).
  Either way the tunable cannot save us: `set_robust_list` has no tunable
  and executes first.
[GLIBC-VERIFIED] Both calls are best-effort in glibc: failure of
  `set_robust_list` just clears `__nptl_set_robust_list_avail`; rseq failure
  sets `cpu_id = RSEQ_CPU_ID_REGISTRATION_FAILED` and `_rseq_size = 0`.
  Returning **-ENOSYS is the designed fallback contract** — this is why
  proot/Termux/fexdroid all convert these to ENOSYS/nop (§4).
- `faccessat2`: glibc `access()`/`faccessat()` try `faccessat2` and fall
  back to `faccessat` on ENOSYS **only if the error is returned**; a TRAP
  kills before fallback logic runs. Whether ld.so calls `access` before
  step 2 for this `/bin/true` invocation path is **[UNVERIFIED]**.

## 4. How Termux / proot guests survive [REPORTED + primary code]

Three distinct strategies exist in the wild; none is available to an
unpatched stock glibc guest exec'd directly:

1. **proot (ptrace tracer).** The tracer is a separate native (bionic)
   process; the guest's SIGSYS seccomp delivery becomes a signal-delivery
   stop in the tracer, which swallows it (`handle_seccomp_event`,
   `src/tracee/seccomp.c`). Default case — explicitly including
   `PR_set_robust_list` — is `set_result_after_seccomp(tracee, -ENOSYS)`;
   other nrs get rewritten (openat2→openat, fork→clone, statx emulated,
   mount-family faked). The tracer is immune to the tracee's signal mask.
   https://github.com/termux/proot/blob/master/src/tracee/seccomp.c
2. **Termux patched glibc (termux-pacman/glibc-packages).** The packaged
   glibc suppresses NPTL robust-list registration on Android and provides
   Android-backed SysV shm (`libandroid-shmem`); `rseq` is handled by the
   same class of patch. Corroborated by termux-glibc-compat README
   ("suppresses NPTL robust-list registration on Android"):
   https://raw.githubusercontent.com/huntergdavis/termux-glibc-compat/main/README.md
   and fexdroid's own glibc patch 0001 (nop `set_robust_list` svc site,
   rseq removed, `faccessat` direct instead of `faccessat2`):
   https://raw.githubusercontent.com/cobrabm12/fexdroid/main/NOTES.md (N-009).
   An LD_PRELOAD cannot substitute: the trapping calls happen in ld.so
   before any preload constructor (§3).
3. **In-process SIGSYS→ENOSYS net (emulators).** arm64emu-user installs a
   SIGSYS handler that converts forwarded trapped host syscalls to -ENOSYS
   ("the pidfd calls… `set_robust_list`/`get_robust_list` are answered from
   per-thread emulator state");
   https://raw.githubusercontent.com/sylirre/arm64emu-user/main/docs/android-termux.md
   Caveat [REPORTED, mechanism UNVERIFIED]: fresh guest threads run with
   signals blocked during early pthread setup, so an in-process handler may
   not be deliverable for `pthread_create`-time `set_robust_list`/`rseq` —
   fexdroid N-009 and DroidDeck both found glibc dies at first
   `pthread_create` despite a handler. Patching the guest libc svc sites
   (camoufox `patch_glibc_seccomp.py`: `set_robust_list`→`nop`,
   `rseq`→`movn w0,#0`) or ptrace avoids this entirely.

## 5. Implications for the manual-map handler answer table

Confirmed gaps in local code: `E:\linux arm\app\src\main\cpp\loader\trap.c`
has **no** `set_robust_list`/`rseq` handling at all (grep: only `clone3`
ENOSYS exists, line 178/1099/1439; see `E:\linux arm\docs\m1-trap.md`).
For a manual-map design (handler installed in-process *before* guest ld.so
runs, so it survives — unlike the execve path), the handler must answer,
at minimum, before any constructor runs:

| nr | syscall | answer | why / fallback contract |
|---|---|---|---|
| 99 | `set_robust_list` | **-ENOSYS** | glibc sets avail=false; proven by proot default. Never fake success (kernel would never clean up; a fake 0 also "works" in proot only because proot tracks it — prefer ENOSYS). |
| 293 | `rseq` | **-ENOSYS** | glibc sets REGISTRATION_FAILED, `_rseq_size=0`. (Or set `GLIBC_TUNABLES=glibc.pthread.rseq=0` in guest env *and* still answer 99.) |
| 100 | `get_robust_list` | -ENOSYS | proot default. Caveat: some apps (Steam IPC) abort on ENOSYS — later, a per-thread fake head (tgcompat `libtgcompat-robust.so` precedent) if needed. |
| 439 | `faccessat2` | -ENOSYS | glibc falls back to `faccessat` (48). Include despite AOSP-16 allowlist — vivo variance. |
| 437 | `openat2` | -ENOSYS | probe-fallback contract (proot rewrites to openat; ENOSYS is the simpler safe answer). |
| 435 | `clone3` | -ENOSYS | already in local trap table; glibc `pthread_create` falls back to `clone`. Keep regardless of OEM variance. |
| 425-427 | `io_uring_*` | -ENOSYS | probe-fallback contract everywhere (liburing feature-detects). |
| 449, 454-456 | `futex_waitv/wake/wait/requeue` | -ENOSYS | glibc futex wrappers fall back to `futex` (98, allowed). |
| 451 / 453 | `cachestat` / `map_shadow_stack` | -ENOSYS | feature probes; ENOSYS = "kernel too old" is the expected answer shape. |
| 237,236,235,238,239,450 | `set/get_mempolicy`, `mbind`, `migrate/move_pages`, `set_mempolicy_home_node` | -ENOSYS | NUMA probes in libnuma/glibc tolerate ENOSYS **[UNVERIFIED per-caller]**. |
| 282 | `userfaultfd` | -ENOSYS *if trapped* | AOSP allows it; tgcompat precedent: return ENOSYS to restore the documented fallback instead of dying. |
| 186-197 | SysV IPC (`msgget…shmdt`) | -ENOSYS in handler, **or** route to existing sysv shim | Local `E:\linux arm\app\src\main\cpp\sysv\sysv_shim.c` already implements userspace SysV; ENOSYS is the correct answer only if the shim is not linked into this path. |
| 264/265, 444-446, 430-433,442,457,458 | `name_to_handle_at`, landlock, fsopen-family, `statmount` | -ENOSYS | probe-fallback contract; mount-family *actions* stay -EPERM per existing local policy — distinguish probe (ENOSYS) from privileged op (EPERM). |

Design constraints for the manual-map handler:
- It must be armed **before** the guest ld.so's first syscall (manual-map
  in-process: install then jump to ld.so entry). Installed after execve it
  is already too late — handlers reset on exec, filters do not (existing
  local lesson, trap.c:186-192).
- Check `si_code == SYS_SECCOMP` and use `si_syscall`; do not blindly
  swallow guest-raised `kill(SIGSYS)`.
- Handler must skip the `svc` (PC is already past it at delivery) and set
  `x0 = -ENOSYS` — async-signal-safe, no libc calls (matches existing
  trap.c handler rules).
- **Thread caveat [REPORTED]:** the same ENOSYS answers may not be
  deliverable on freshly cloned guest threads (signals blocked during
  `pthread_create` setup). Plan B for threaded guests: patch the guest
  `libc.so.6`/`ld-linux` svc sites for nr 99/293 at install time
  (camoufox/fexdroid method), or accept a ptrace supervisor for threaded
  workloads. Main-thread startup (this death) is rescuable by the handler;
  thread creation may not be.
- Do **not** waste effort on a stacked `SECCOMP_RET_ERRNO` filter for
  Android-trapped nrs: TRAP outranks ERRNO (§2.1).

## 6. Cheap discriminator tests (for the parent, on device)

1. **nr probe matrix**: tiny bionic helper, fork per nr (99, 293, 100, 439,
   437, 435, 425, 449, 451, 453, 237, 282, 186, 264, 444), raw `svc` with
   harmless args in child, parent records `WIFSIGNALED/SIGSYS` vs returned
   `-ENOSYS/-EPERM`. This settles vivo policy per nr in one run — do not
   trust the AOSP tag for the vivo build. [UNVERIFIED until run]
2. **Tunable A/B**: launch guest with `GLIBC_TUNABLES=glibc.pthread.rseq=0`.
   Expected under my ranking: still dies (at nr 99, which precedes rseq).
   If it suddenly lives, ranking is wrong and rseq-first ordering applies
   for this glibc build — equally valuable signal.
3. **Handler-first test**: manual-map (or ptrace-catch, camoufox
   `catch_syscall.c` pattern) and log `si_syscall` of the first SIGSYS.
   Predicted: 99.

## 7. Open unknowns

- Vivo V2352A actual seccomp policy vs AOSP android-16 tag (OEM may lag on
  clone3/openat2/faccessat2/landlock additions, or add RET_ERRNO tiers).
  **[UNVERIFIED]**
- Exact guest glibc version in the pinned Arch rootfs (Arch ARM ships
  2.43+r22; x86 Arch 2.44 — which one is pinned locally was not checked).
  Ordering in §3 is stable across 2.35–2.44, but `__getrandom_early_init`
  behaviour (vDSO vs syscall) varies by version. **[UNVERIFIED]**
- Whether guest ld.so calls `access()`/`faccessat2` before `__tls_init_tp`
  on this invocation path (§3 note). **[UNVERIFIED]**
- Blocked-signal thread-creation caveat mechanism (§4.3/§5): two
  independent reports, kernel mechanism not independently verified here.
  **[REPORTED]**
- `set_mempolicy`-family ENOSYS tolerance per caller (libnuma). **[UNVERIFIED]**
- Local trap.c comment attributing an earlier `/bin/true` SIGSYS death to
  "ld.so's early getuid()" (trap.c:188-190): not reproduced in current
  glibc source for the dynamic path; possibly pre-2.35 `__libc_init_secure`
  or a shim-constructor call. Does not affect the ranking (getuid family is
  AOSP-allowlisted) but should be re-checked if probes contradict §2.2.

## Sources (short)

AOSP (tag android-16.0.0_r4): bionic `libc/seccomp/seccomp_policy.cpp`,
`libc/SYSCALLS.TXT`, `libc/SECCOMP_ALLOWLIST_COMMON.TXT`,
`libc/SECCOMP_ALLOWLIST_APP.TXT`, `libc/SECCOMP_BLOCKLIST_APP.TXT`,
`libc/SECCOMP_BLOCKLIST_COMMON.TXT`, `libc/Android.bp` — via
https://android.googlesource.com/platform/bionic/+/refs/tags/android-16.0.0_r4/libc/
(mirror reads via gitgud.io/aosp/platform/bionic raw paths used above).
glibc (master): `sysdeps/nptl/dl-tls_init_tp.c`,
`sysdeps/unix/sysv/linux/rseq-internal.h`,
`sysdeps/unix/sysv/linux/dl-sysdep.c`, `elf/rtld.c`, `elf/libc_early_init.c`,
`csu/libc-start.c` — https://raw.githubusercontent.com/bminor/glibc/master/…
Kernel numbers: https://raw.githubusercontent.com/torvalds/linux/master/tools/include/uapi/asm-generic/unistd.h ·
seccomp precedence: https://man7.org/linux/man-pages/man2/seccomp.2.html
Field reports/code: termux/proot `src/tracee/seccomp.c` ·
huntergdavis/termux-glibc-compat README · cobrabm12/fexdroid NOTES.md
(N-002, N-009, N-017) · Thr45hx/camoufox-termux-native README ·
sylirre/arm64emu-user `docs/android-termux.md` · yhm080315-sudo/dsh-android
`docs/PITFALLS.md` §1 — URLs in §2–§4.
Local: `E:\linux arm\app\src\main\cpp\loader\trap.c` (lines 177-199, 186-192),
`E:\linux arm\docs\m1-trap.md`.
