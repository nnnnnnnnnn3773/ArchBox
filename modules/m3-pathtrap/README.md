# m3-pathtrap — syscall-level path translation (staging)

Pure-string guest→host path translation for the planned manual-map
handler, written against the integrated loader sources
(`app/src/main/cpp/loader/trap.c` — seccomp SIGSYS handler trapping
**no path syscalls** today, `pathshim.c` — libc interposer for
dynamic guests, `trap.h` — identity state + `arch_trap_standin_path()`).
Nothing here is wired into the build; integrate by compiling
`pathtrap.c` into the manual-map handler TU and calling it from the
path-syscall cases (`openat`, `statx`/`newfstatat`, `access`/
`faccessat`, `readlink(at)`, `execve`, `mkdir`, `unlinkat`, `renameat`,
`symlinkat`, `linkat`, `utimensat`, `chdir`, `truncate`, … — one
`arch_guest_translate_path` / `arch_path_openat_resolve` call per path
argument, `arch_guest_untranslate_path` on path-valued results).

- `pathtrap.h` — API, `struct arch_guest_path_cfg`, return codes,
  callback contract, 20-case test-vector table.
- `pathtrap.c` — implementation. `strlen`/`memcpy` only, no malloc,
  no globals, no `errno`, no environment reads: safe to call from
  the SIGSYS handler (async-signal-safe-ish). Worst case is O(n²)
  byte shifting on `PATH_MAX`-sized strings.

## Why a second translator (vs `pathshim.c`)

`pathshim.c` rewrites paths in libc (`open`, `openat`, `stat`, … via
`dlsym(RTLD_NEXT)`) for `$ARCHBOX_ROOT` + `/etc,/usr,/var,/home,/tmp`.
That cannot help a **statically linked** (or `dlopen`-free manual-map)
guest: it never calls those wrappers, it issues raw `svc` syscalls.
The manual-map handler sees those syscalls, so translation moves
there. The shim **stays** for dynamic guests as defence in depth
(it also carries the Tier-1 `linkat` copy-fallback and reinstalls
the trap after `execve`); when both run, the second pass is a no-op
because already-under-root paths pass through unchanged.

| Aspect | `pathshim.c` (libc) | `pathtrap.c` (syscall handler) |
|---|---|---|
| Works for static binaries | No | **Yes** (raw syscalls) |
| Prefix set | `/etc,/usr,/var,/home,/tmp` | + `bin,lib,lib64,sbin,opt,root,boot,run`, `/`, `/proc/1`, `/proc/*/root`, `/proc/self/exe`, `/sys/fs/cgroup`, `/android/storage`, `/dev/fd` |
| `..` handling | None — kernel resolves, can escape above `$ARCHBOX_ROOT` (`/usr/../../etc`) | Lexical normalisation first, `".."` clipped at guest `/` (or at the rootfs boundary for dirfd joins) |
| Relative paths | Passed to kernel untouched (materialised only for `linkat`) | `arch_path_openat_resolve()`: `/proc/self/fd/<dirfd>` readlink + join + confine |
| `/proc,/sys` primary | Host passthrough, stand-in retry in shim | Host passthrough, stand-in retry **in handler** (helpers here; same output as `arch_trap_standin_path()`) |
| `/dev` devices | Passthrough (unlisted) | Explicit allowlist passthrough; `/dev/fd`→`/proc/self/fd` |
| Exemptions | `ARCHBOX_EXEMPT_PREFIX` env, checked per call | `cfg.exempt_prefixes` (same colon syntax), cached at install |
| Allocation | `malloc` per call | Caller buffers only |
| `getcwd`/`readlink` results | Not adjusted | `arch_guest_untranslate_path()` strips root / reverses storage |

## Configuration

Fill `struct arch_guest_path_cfg` **once at install** (normal
context — `getenv`/`getpid`/`readlink` allowed there), pass the same
struct to every handler call. The brief's `(guest_abs, out, cap)`
shape is kept as `arch_guest_translate_path_root(guest, rootfs,
canonical_root, host_exe, own_pid, out, cap)`.

- `rootfs` — host rootfs path (`$ARCHBOX_ROOT`).
- `canonical_root` — same dir, canonical spelling
  (`/data/user/0/<pkg>/…` when `rootfs` uses the `/data/data/…`
  alias). Both fields are checked in both spellings: a path under
  either spelling of either field is already-under-root.
- `host_exe` — host path reported for `/proc/self/exe` etc.
  (manual-map: the guest binary's host path in the rootfs).
  NULL → host `/proc` passthrough (opens the loader binary —
  wrong persona, still functional).
- `own_pid` — cached `getpid()`; enables `/proc/<pid>/exe`.
- `exempt_prefixes` — colon list, `ARCHBOX_EXEMPT_PREFIX` semantics.

## Rule table

Input is normalised first (collapse `//`, drop `.`, pop `..` clipped
at guest `/`; trailing `/` preserved). Rules in order;
R = rootfs, boundary = `/`:

| # | Guest path | Host result | Notes |
|---|---|---|---|
| 0 | under `exempt_prefixes`, or already under rootfs/canonical (either `/data/data`↔`/data/user/0` spelling) | unchanged | host path vouched for; prevents double-prefixing when shim + handler both run |
| 1 | `/dev/fd`, `/dev/fd/3` | `/proc/self/fd`, `/proc/self/fd/3` | Android `/dev/fd` may not exist/resolve the same way |
| 1 | `/dev/{null,zero,full,random,urandom,tty,ptmx,kgsl-3d0,ion,ashmem}`, `/dev/pts/*`, `/dev/dma_heap/*` | unchanged | allowlist; shadows any rootfs device nodes (mknod is trapped) |
| 2 | `/proc/1`, `/proc/1/cpuinfo` | `R/proc/1`, `R/proc/1/cpuinfo` | host pid 1 is Android init — wrong persona. On ENOENT/EACCES the handler retries the stand-in tree (below) |
| 3 | `/proc/self/exe`, `/proc/thread-self/exe`, `/proc/<own_pid>/exe` | `host_exe` | exact match only; other pids' `exe` falls to rule 6 |
| 3 | `/proc/self/root/etc/hosts`, `/proc/thread-self/root`, `/proc/<anypid>/root` | `R/etc/hosts`, `R`, `R` | suffix after `/root` preserved |
| 4 | `/sys/fs/cgroup`, `/sys/fs/cgroup/system.slice/x` | `R/run/archbox/cgroup`, `…/system.slice/x` | virtual writable cgroup dir (installer creates it); guest `/run/archbox/cgroup` (rule 7) lands on the same host dir |
| 5 | `/android/storage/DCIM/a.jpg` | `/storage/emulated/0/DCIM/a.jpg` | literal prefix swap: `/android/storage/emulated/0/x` → `/storage/emulated/0/emulated/0/x` |
| 6 | other `/proc/*`, `/sys/*` (not cgroup) | **unchanged (primary)** | host `/proc`/`/sys` are live and usually readable; **stand-in fallback only on ENOENT/EACCES**, handler-side via `arch_guest_standin_retry_wanted()` + `arch_guest_standin_retry_path()` (= `arch_trap_standin_path()` output for clean paths), original errno restored if the retry also fails — same contract as the shim |
| 7 | first segment `etc,usr,var,home,tmp,bin,lib,lib64,sbin,opt,root,boot,run`; also `/` itself | `R` + guest | the rootfs payload |
| 8 | anything else (`/data/…` outside rootfs, `/storage/…`, `/mnt/…`, non-allowlisted `/dev/…`, `/etcx`) | unchanged | fail-open, `pathshim` parity |

Failure: non-absolute/empty input → `ARCH_PT_EINVAL`;
output too small → `ARCH_PT_ENOSPC` (handler maps to
`-ENAMETOOLONG`; `out` untouched-or-partial, still NUL-terminated
when the initial copy fit).

### Untranslate (getcwd / readlink results)

| Host path | Guest result |
|---|---|
| exactly `host_exe` | `/proc/self/exe` |
| `R/etc/hosts` (or canonical/alias spelling) | `/etc/hosts` (strip matched prefix; `R` alone → `/`) |
| `R/run/archbox/cgroup/x` | `/run/archbox/cgroup/x` — **lossy**: does not reverse to `/sys/fs/cgroup/x`; rule 4 is many-to-one |
| `/storage/emulated/0/DCIM/a` | `/android/storage/DCIM/a` |
| anything else | unchanged |

### Dirfd-relative resolution + confinement

`arch_path_openat_resolve(dirfd, path, cfg, readlink_fn, ctx, out,
cap, dirbuf, dirbuf_cap)`:

- **Absolute** `path`: dirfd ignored, plain translate.
- **Relative** `path`: readlink `/proc/self/fd/<dirfd>` (or
  `/proc/self/cwd` for `AT_FDCWD` = −100) through the handler's raw
  readlink callback, join, normalise, one final translate pass
  (idempotent under-root; gives inherited host-`/` fds the shim's
  `resolve_link_side` treatment).
- **Confinement (NixBox-style clip, never an error):** when the
  resolved directory is inside the rootfs, `..` pops are clipped at
  the matched rootfs/canonical prefix — `../../etc/passwd` from
  `R/home` becomes `R/etc/passwd`, never host `/etc/passwd`. For
  host-space dirs (`/dev`, `/proc`, `/sys`, `/storage`, exempt,
  inherited host fds) the boundary is `/`: trusted space,
  kernel-identical result.
- **`ARCH_PT_EUNRESOLVED`** (handler falls back to replaying the
  original `(dirfd, path)`): callback missing/failing/truncated,
  target not absolute (`socket:[…]`, pipe, anon), or ` (deleted)`
  suffix. Confinement is then only the kernel dirfd pin — the same
  accepted fallback as `pathshim.c:resolve_dirfd_abs`. Empty path →
  `ARCH_PT_EINVAL` (AT_EMPTY_PATH handling stays with the handler).
- Known divergence: lexical `..` after a **symlink** component can
  differ from the kernel (`link→/usr/lib`, `link/../x` normalises to
  `/x`, kernel resolves `/usr/x`). Accepted: confinement requires
  the lexical view, NixBox makes the same trade.

## Handler integration sketch (not compiled here)

```c
/* install time (normal context): fill cfg once */
cfg.rootfs = getenv("ARCHBOX_ROOT");
cfg.canonical_root = getenv("ARCHBOX_CANONICAL_ROOT"); /* optional */
cfg.host_exe = guest_binary_host_path;
cfg.own_pid = getpid();
cfg.exempt_prefixes = getenv("ARCHBOX_EXEMPT_PREFIX");

/* readlink callback: raw svc, no libc (aarch64 __NR_readlink=78) */
static long pt_raw_readlink(void *ctx, const char *p, char *buf, size_t cap) {
    (void)ctx;
    return arch_raw_syscall6(__NR_readlink, (long)(uintptr_t)p,
                             (long)(uintptr_t)buf, (long)cap, 0, 0, 0);
}

/* openat(dirfd, gpath, flags, mode) case in the manual-map handler */
char host[4096], scratch[4096];
int rc = arch_path_openat_resolve(dirfd, gpath, &cfg, pt_raw_readlink,
                                  NULL, host, sizeof host,
                                  scratch, sizeof scratch);
long ret;
if (rc == ARCH_PT_EUNRESOLVED) {
    ret = arch_raw_syscall6(__NR_openat, dirfd, (long)(uintptr_t)gpath,
                            flags, mode, 0, 0); /* kernel dirfd pin */
} else if (rc == ARCH_PT_ENOSPC) {
    ret = -ENAMETOOLONG;
} else if (rc != ARCH_PT_OK) {
    ret = -EINVAL;
} else {
    ret = arch_raw_syscall6(__NR_openat, AT_FDCWD,
                            (long)(uintptr_t)host, flags, mode, 0, 0);
    if (ret < 0 && arch_guest_standin_retry_wanted(gpath, ret) &&
        arch_guest_standin_retry_path(cfg.rootfs, gpath,
                                      scratch, sizeof scratch) == ARCH_PT_OK) {
        long r2 = arch_raw_syscall6(__NR_openat, AT_FDCWD,
                                    (long)(uintptr_t)scratch,
                                    flags, mode, 0, 0);
        if (r2 >= 0) ret = r2; /* else keep the ORIGINAL errno */
    }
}
/* getcwd/readlink(path-valued) results: arch_guest_untranslate_path()
   before copying to the guest buffer (truncate like the kernel). */
```

Caveats for the integrator: no filter sentinels exist yet for the
path syscalls (that is the manual-map handler's filter work — this
module is only the translation core); the readlink pass-through
needs the handler's usual re-entry guard if the platform filter
also traps `readlink`; `AT_EMPTY_PATH`, `openat2`, `statx` and
`execve` argument translation are handler cases, not helpers here;
symlink *targets* stored by guests are not rewritten (same limit as
`pathshim.c`).

## Test vectors

Verified on host (clang, `-Wall -Wextra -Werror`) with a throwaway
harness: cfg `rootfs=/data/data/com.archbox/rootfs`,
`canonical_root=/data/user/0/com.archbox/rootfs`,
`host_exe=/data/data/com.example/files/guestbin`, `own_pid=4242`
(R = rootfs). 20 primary cases — also tabulated in `pathtrap.h`:

| # | Guest | Host |
|---|---|---|
| 1 | `/dev/null` | `/dev/null` |
| 2 | `/dev/fd/3` | `/proc/self/fd/3` |
| 3 | `/dev/pts/2` | `/dev/pts/2` |
| 4 | `/proc/self/exe` | `host_exe` |
| 5 | `/proc/thread-self/exe` | `host_exe` |
| 6 | `/proc/4242/exe` | `host_exe` |
| 7 | `/proc/9999/exe` | `/proc/9999/exe` |
| 8 | `/proc/self/root/etc/hosts` | `R/etc/hosts` |
| 9 | `/proc/4242/root` | `R` |
| 10 | `/proc/1/cpuinfo` | `R/proc/1/cpuinfo` |
| 11 | `/sys/fs/cgroup/system.slice/x` | `R/run/archbox/cgroup/system.slice/x` |
| 12 | `/android/storage/DCIM/a.jpg` | `/storage/emulated/0/DCIM/a.jpg` |
| 13 | `/data/user/0/com.archbox/rootfs/etc/hosts` | unchanged |
| 14 | `/data/data/com.archbox/rootfs/etc/hosts` | unchanged |
| 15 | `/etc/hosts` | `R/etc/hosts` |
| 16 | `/usr/lib/libc.so` | `R/usr/lib/libc.so` |
| 17 | `/run/archbox/cgroup` | `R/run/archbox/cgroup` |
| 18 | `/proc/version` | `/proc/version` |
| 19 | `/sys/kernel/debug` | `/sys/kernel/debug` |
| 20 | `/usr/bin/../lib/x` | `R/usr/lib/x` |

Supplementary harness checks (same cfg): `/../etc/passwd` →
`R/etc/passwd` (guest-root clip), `/` → `R`, `/etcx` passthrough,
`/dev/kgsl-3d0` passthrough, `/proc/1` → `R/proc/1`,
untranslate: `R/etc/hosts`→`/etc/hosts`, canonical `…/usr/bin`→
`/usr/bin`, `/storage/emulated/0/DCIM/a`→`/android/storage/DCIM/a`,
`host_exe`→`/proc/self/exe`, `R`→`/`;
join/resolve via a fake readlink callback: `R/home` + `../../etc/passwd`
→ `R/etc/passwd` (boundary clip), `/storage/emulated/0/DCIM` +
`../Download/x` unchanged host result, `AT_FDCWD` cwd `R/usr` +
`bin/sh` → `R/usr/bin/sh`, deleted-dir target → `ARCH_PT_EUNRESOLVED`;
stand-in: `R/usr/lib/archbox-standin/proc/1/cpuinfo`, wanted-gate
true for `(/proc/x, -ENOENT)`/`(/sys/x, -EACCES)`, false for
`(/etc/x, -ENOENT)`; errors: relative guest → `ARCH_PT_EINVAL`,
4-byte buffer → `ARCH_PT_ENOSPC`.
