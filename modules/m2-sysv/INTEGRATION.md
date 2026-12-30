# Integration patch-notes — SysV shm into Tier-0 trap

Staging only: nothing here is applied. Line references are to the
integrated `E:\linux arm\app\src\main\cpp\loader\trap.c` as read for
this module (1607 lines; `arch_sigsys_handler` at line 1163,
`kTrapNrs[]` at line 116, `build_filter` at line 1300,
`arch_trap_install` at line 1504) and `trap.h`.

Copy `sysvshm.c`/`sysvshm.h` next to `trap.c` in the loader tree
(`app/src/main/cpp/loader/`), then apply patches 1–7 below.

## Patch 1 — include (`trap.c`, aarch64 section)

With the other normal includes at the top of the aarch64 branch
(next to `<sys/syscall.h>`), add:

```c
#include "sysvshm.h"
```

Header only declares functions/constants; it is safe to include
beside the handler code even though trap.c's own handlers are
normally kept allocation-free (sysvshm.c documents why its entry
points are the deliberate exception).

## Patch 2 — trap set (`kTrapNrs[]`, after the Tier-0 signal block)

```c
    /* M2 SysV shm (file-backed, sysvshm.c) */
#ifdef __NR_shmget
    __NR_shmget,
#endif
#ifdef __NR_shmat
    __NR_shmat,
#endif
#ifdef __NR_shmctl
    __NR_shmctl,
#endif
```

No numbers. (`29` is the x86-64 `__NR_shmget`; on aarch64 the
asm-generic macro resolves to a different value, and the trap
builds for whatever host header is present. A header lacking a
macro leaves that nr untrapped = fail-open to a kernel that will
answer -ENOSYS, exactly like the existing entries.)

`__NR_shmdt` does **not** need trapping: `shmdt` is a pure
user-space library call in glibc and musl (it wraps `munmap` plus
bookkeeping and issues no syscall of its own). The emulation's
`arch_sysv_shmdt()` must therefore be reached from the *shim*
path (`sysv_shim.c`), and in the trap path the guest libc's own
`munmap` of the attached range is what actually unmaps — but then
the on-disk refcount would never be decremented. Consequence,
documented in README: **the trap path alone cannot maintain the
refcount across `shmdt()`** for a guest whose libc implements
`shmdt` in user space over a trap-attached mapping. Mitigation
options, in order of preference:

1. Dynamic guests: `sysv_shim.c` in the same `libarchshim.so`
   intercepts `shmdt` at the PLT (patch 7, option A). Trap covers
   raw `syscall(SYS_shmget)` callers; shim covers libc callers.
   This is the intended integrated deployment.
2. Static guests: the guest-side reinstall stub (see "Static
   guest prerequisite" below) must interpose `shmdt` itself.

Do not add `__NR_munmap` to the trap set to chase this: `munmap`
has no segment identity, and trapping it would break the
handler's own `munmap` in `arch_sysv_shmdt` (see "Sentinel/PC"
below).

## Patch 3 — filter capacity (`build_filter` / `arch_trap_install`)

No code change needed, but recount before merging: adding the 3
scan entries takes `kTrapNrs` from 37 to 40. `build_filter`'s
`need` becomes 40 + 7 + 5 + 6 + 10 = 68 instructions, still under
the static `filter[96]` in `arch_trap_install`; emitted patches
become 55, still under `patches[128]`. If a future patch pushes
either bound, `build_filter` returns 0 and install degrades to
"no filter" (return 1) — loud in the trap log, not silent.

## Patch 4 — export fake ids (`trap.c` + `trap.h`)

trap.c today keeps `g_euid`/`g_egid` file-static with no getter
(lines 242–243, helpers at 509–510). sysvshm.c declares weak
`arch_trap_fake_euid()`/`arch_trap_fake_egid()`; add the strong
definitions next to `id_privileged_uid()` (handler-safe: a plain
`sig_atomic_t` read, mirroring `handle_identity`):

```c
uid_t arch_trap_fake_euid(void) { return (uid_t)g_euid; }
uid_t arch_trap_fake_egid(void) { return (uid_t)g_egid; }
```

and declare both in `trap.h`. Until this lands, sysvshm falls
back to the uid/gid cached at install time, which (patch 6 order)
is the *real* host uid, not the fake one — IPC_STAT would then
report a uid that disagrees with trapped `geteuid()`.

## Patch 5 — dispatcher (`arch_sigsys_handler`, before the final `else`)

```c
#ifdef __NR_rt_sigprocmask
    } else if (nr == __NR_rt_sigprocmask) {
        ret = handle_rt_sigprocmask(a);
#endif
#ifdef __NR_shmget
    } else if (nr == __NR_shmget) {
        ret = arch_sysv_shmget((key_t)a[0], (size_t)a[1], (int)a[2]);
#endif
#ifdef __NR_shmat
    } else if (nr == __NR_shmat) {
        ret = arch_sysv_shmat_raw((int)a[0], (const void *)(uintptr_t)a[1],
                                  (int)a[2]);
#endif
#ifdef __NR_shmctl
    } else if (nr == __NR_shmctl) {
        ret = arch_sysv_shmctl((int)a[0], (int)a[1],
                               (void *)(uintptr_t)a[2]);
#endif
    } else {
        ret = arch_trap_default_answer(...);
    }
```

`arch_sysv_shmget`/`arch_sysv_shmctl` already return kernel-style
`-errno`, and `arch_sysv_shmat_raw` returns `(long)ptr` or
`-errno` — plant-ready for `regs[0]`, same as the existing
handlers. Do **not** call the libc-shaped `arch_sysv_shmat` here:
it reports failure as `MAP_FAILED`+`errno`, which would plant a
pointer-sized value in x0 instead of `-errno`.
Do **not** add these nrs to `arch_trap_default_answer` either:
that table is explicitly for arg-free answers (trap.h lines
55–68) and identity setters already set the precedent of being
dispatched in the handler only.
Do **not** set `t_in_passthrough` around these calls (next
section).

## Patch 6 — install (`arch_trap_install`, normal context)

After `arch_trap_publish_ids_to_env()` and before the sigaction/
filter installation (so the root path, directory creation, and
`getuid` cache all happen in normal context, pre-filter):

```c
    /* M2 SysV shm: cache ARCHBOX_ROOT + create dev/shm now. Failure
     * is non-fatal: the three syscalls then answer -ENOSYS. */
    (void)arch_sysv_install();
```

## Patch 7 — build (`app/src/main/cpp/CMakeLists.txt`)

Current targets linking trap.c: `archpty` (line 25), `archloader`
(line 32), `archshim` (line 38, with `loader/pathshim.c`).

- Minimum (trap only): add `loader/sysvshm.c` to `archloader`,
  `archpty`, and `archshim`.
- Option A (recommended, integrated guest shim): also add
  `sysv_shim.c` to `archshim` only. One `libarchshim.so` then
  provides path rewriting + trap reinstall + `shm*` PLT
  interposition; trap covers raw-syscall guests, shim covers
  libc guests (and its `shmdt`, per patch 2).
- Option B (shim only): separate
  `add_library(archsysvshim SHARED sysv_shim.c sysvshm.c)` and
  preload it instead; trap.c unchanged. Dynamic glibc guests
  only; simplest deployment, no seccomp involvement at all.

## Sentinel / PC-range implication (why no filter change is needed)

Tier-0's filter has two pass-through mechanisms, neither of which
applies to shmat's internal `mmap`:

1. **Arg sentinel** (uname: `arg0 == &g_uname_scratch`;
   rt_sigprocmask: `arg1 == &g_sigmask_scratch`). Cannot be used
   for `mmap`: there is no scratch pointer involved, and an
   arg-value ALLOW would equally ALLOW a guest's own identical
   `mmap` — pointless, because…
2. **PC range**: the filter never inspects
   `seccomp_data.instruction_pointer`, and the handler's text
   address range is not known at `build_filter` time (ASLR/PIE
   load base). A PC-range ALLOW would need the load base plumbed
   in at install.

…neither is needed: the syscalls sysvshm issues from handler
context (`open`, `mmap`, `munmap`, `flock`, `ftruncate`, `unlink`,
`fstat`, `read`, `write`, `getpid`, `sched_yield`) are **not in
`kTrapNrs`**, so the filter ALLOWs them straight to the kernel and
they cannot re-trap into `arch_sigsys_handler`. The safety rule
is therefore: **never add sysvshm's constituent syscalls to the
trap set.** If a platform filter above ours does trap `mmap`,
the nested SIGSYS lands in the dispatcher with
`t_in_passthrough == 0`, falls to `arch_trap_default_answer`
(`-ENOSYS`), the nested frame skips its `svc`, and the handler's
`mmap` wrapper fails cleanly — the same documented degradation
as the non-SIGSYS `rt_sigaction` branch (trap.c lines 991–1001),
not a recursion.

## Static guest prerequisite

The trap path presumes the SIGSYS handler is installed *inside
the guest process*. Per trap.h, signal dispositions reset on
exec, so the loader's pre-exec install covers only straddlers;
dynamic guests get the reinstall from `libarchshim`'s
constructor. A statically linked guest has no interpreter to
preload that constructor — it needs a guest-side stub statically
linked with `trap.c`+`sysvshm.c` whose constructor reinstalls
(this is a pre-existing Tier-0 limitation for *every* trapped
syscall, not SysV-specific). Setuid dynamic guests: the dynamic
loader ignores `LD_PRELOAD`, so the same stub (or a
trap-only `libarchshim` reached via the loader's mechanisms)
must provide the reinstall; `sysv_shim.c` alone cannot.

## IPC_STAT ABI watch-item

In the trap path the guest's raw `shmctl` expects the *kernel's*
`struct shmid_ds` (asm-generic `ipc64` layout), while sysvshm.c
fills the `struct shmid_ds` from the build headers (bionic in the
`archshim` build). The fields used are the common subset, but
`sizes/offsets` of e.g. `shm_segsz`/timestamps differ between
some libc and kernel layouts. Device test: `tests/shm_roundtrip.c`
asserts `shm_segsz`, `mode`, `uid`, `shm_nattch` through both
paths; if the trap path disagrees, give sysvshm.c a
kernel-ABI struct variant for the trap build (shim build keeps
the libc struct — there the layout matches by construction).

## Verification checklist for the integrator

1. `grep -n "29\|195\|196\|197" sysvshm.c trap.c` — no literal
   shm numbers anywhere; only `__NR_*` in trap.c, only named
   constants (`IPC_CREAT`, `SHM_RND`, …) in sysvshm.c.
2. `nm -D libarchshim.so | grep arch_trap_fake` — strong symbols
   (patch 4) resolved; in a sysvshm-only build they stay weak/`U`.
3. Re-run trap.c's filter model (the host BPF simulation noted at
   build_filter) plus the 3 new scan entries: 68 ≤ 96 slots,
   55 ≤ 128 patches.
4. On device: `tests/shm_roundtrip.c` PASS via LD_PRELOAD shim,
   then PASS via trap-backed guest; X11 MIT-SHM client attaches
   (`XShmAttach` returns without ENOSYS) against the test X server.
