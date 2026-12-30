# M2 SysV — file-backed SysV shared memory for ArchBox guests

Clean-room emulation of the SysV IPC shared-memory calls
(`shmget`/`shmat`/`shmctl`/`shmdt`) on plain files. Written from
SysV semantics knowledge (shmget(2)/shmat(2)/shmctl(2) contracts);
the file-backed approach and on-disk layout are this module's own.

Why: Android kernels ship without `CONFIG_SYSVIPC`. The guest X11
client's MIT-SHM extension (`XShmAttach` → `shmget`/`shmat`)
therefore fails with `ENOSYS` before it can draw anything. This
module gives the guest the four calls without a kernel feature.

## Files

| File | Role |
|---|---|
| `sysvshm.h` | Core API (kernel-style `-errno` returns), limits, weak fake-id declarations |
| `sysvshm.c` | Core emulation: files under `$ARCHBOX_ROOT/dev/shm/` |
| `sysv_shim.c` | `LD_PRELOAD` interposer for dynamic glibc guests (no `RTLD_NEXT`) |
| `INTEGRATION.md` | Exact trap.c/trap.h/CMake patches (not applied; staging) |
| `tests/shm_roundtrip.c` | Guest-compiled device test (source only; built on/for the guest) |

## Deployment: two front-ends, one core

- **Shim (simpler, dynamic guests).** Preload `sysv_shim.c`+
  `sysvshm.c` as a `.so`. `shmget`/`shmat`/`shmctl`/`shmdt` are
  intercepted at the PLT and answered by the core directly. No
  seccomp, no signal handler, and `struct shmid_ds` matches the
  guest libc's by construction (same headers). Requires a dynamic
  guest whose loader honours `LD_PRELOAD`.
- **Trap (static / setuid guests).** patches in `INTEGRATION.md`
  add `__NR_shmget`/`__NR_shmat`/`__NR_shmctl` to Tier-0's
  `kTrapNrs` and dispatch them in `arch_sigsys_handler` to the
  same core. Covers raw `syscall()` callers too. Two honest gaps:
  `shmdt` issues no syscall in glibc/musl, so its refcount
  bookkeeping needs the shim's PLT interposition (or a guest-side
  stub); and a static guest needs the same in-guest handler
  reinstall every Tier-0 syscall needs (dispositions reset on
  exec — see `trap.h`). Recommended integrated build:
  `libarchshim.so` carrying pathshim + trap + sysvshm + sysv_shim
  (INTEGRATION.md patch 7, option A).

## On-disk layout (`$ARCHBOX_ROOT/dev/shm/`)

`ARCHBOX_ROOT` is read once by `arch_sysv_install()` (normal
context, at trap install / shim construction) and cached; the
handler path never calls `getenv`.

| Name | Meaning |
|---|---|
| `.sysv-<id>` | Segment data, `ftruncate`d to the creation size at `shmget` (sparse until touched) |
| `.sysv-<id>.meta` | One line: `key= uid= gid= mode= maker= last= removed= created=`; mode is the decimal form of the 0777 bits |
| `.sysv-<id>.pid` | Maker pid (duplicates `.meta` `maker=` for tooling) |
| `.sysv-<id>.ref` | Attachment counter, read-modify-written under `flock()` |
| `.sysv-k<8 hex>` | Key → id index for keyed segments, claimed `O_EXCL`; contents are the decimal id |
| `.sysv-seq` | Next-id counter under `flock()` (monotonic ids; see Limits) |

Creation order is data → meta → ref → index, so any process that
finds an index entry finds a complete segment. `IPC_RMID` sets
`removed=1` in `.meta`, unlinks the key index, and unlinks the
files only when the refcount is already 0; the last `shmdt`
performs the deferred unlink. Attach-after-`RMID` by id stays
legal (kernel semantics), and the key is immediately reusable.

`arch_sysv_sweep_dead_makers()` (normal context only) reclaims
segments whose maker pid is dead (`kill(pid,0)` → `ESRCH`) **and**
whose refcount is 0, plus orphan data files with no `.meta`.
Segments with live attachments are never swept — SysV segments
outlive their creator by design.

## Semantics vs POSIX shared memory

| Aspect | This module (SysV) | POSIX `shm_open`+`mmap` |
|---|---|---|
| Discovery | Integer key (`ftok`/`IPC_PRIVATE`) → id via `.sysv-k*` index | Path name under `/dev/shm` |
| Creation | `shmget(key,size,IPC_CREAT)`; size fixed at creation, later lookups with larger size → `EINVAL` | `open(O_CREAT)` + `ftruncate` any time before attach |
| Attach | `shmat` = `mmap(MAP_SHARED)` of the data file + refcount++ | `mmap(MAP_SHARED)` (no kernel refcount visible to userland) |
| Removal | `IPC_RMID`: unlinks name now, storage at last detach | `shm_unlink`: same deferred shape, explicit |
| Lifetime | Persists after creator death until RMID + last detach | Same, via open fd/mapping |
| Permissions | Stored mode (default `0600` when caller passes 0 bits); owner/fake-root enforced in the core | Filesystem mode on the host file (also `0600` here) |
| Metadata | `IPC_STAT` → `struct shmid_ds` (`shm_segsz`, `shm_nattch`, `shm_cpid`/`lpid`, times) | `fstat` |
| Cross-process | Any guest process with the id/key + permission | Any process opening the path |

`IPC_SET` is a validated no-op (existence + ownership checked,
nothing changes). `IPC_INFO`/`SHM_INFO`/`SHM_STAT`/`SHM_LOCK`/
`SHM_UNLOCK` → `ENOSYS`. `SHM_REMAP` → `EINVAL`. `SHM_EXEC` is
accepted and ignored. `SHM_RDONLY` opens the data file read-only;
read/write attaches check the stored mode bits by class
(owner/group/other), with fake-root (euid 0) always passing.

## Limits and divergences

- Segment size cap `ARCH_SYSV_MAX_SEGSZ` = 256 MiB (sparse file;
  cap is a sanity bound, not a reservation). Creation size 0 is
  rounded up to one 4096-byte page (`ARCH_SYSV_MIN_SEGSZ`);
  addresses must be 4096-aligned for flag-less `shmat`.
- Per-process attach table: 64 live attachments (`ENOSPC` beyond).
- Ids are monotonic via `.sysv-seq` (`O_EXCL` data-file claim is
  the real uniqueness guarantee), avoiding immediate id reuse/ABA.
  Past `ARCH_SYSV_ID_MAX` the counter wraps and rescans.
- `fork()`: the attach table is copied, so parent+child both
  detaching one inherited mapping decrements twice for one
  increment. Tests therefore re-`shmat` in the child (balanced);
  real code that detaches an inherited mapping in both processes
  will undercount and may unlink early. `exec` leaks the count
  (mappings vanish, refcounts don't) — recoverable only via
  `IPC_RMID`+sweep once attachments truly die.
- Fake identity: `IPC_STAT` uid/gid come from the weak Tier-0
  getters `arch_trap_fake_euid()`/`arch_trap_fake_egid()` when
  trap.c provides them (INTEGRATION.md patch 4), else the
  install-time cached host uid/gid, else a live `getuid()` that
  must never be reached from handler context (it is trapped).
- Index publish race: an `O_EXCL`-claimed but not-yet-written
  `.sysv-k*` file reads as `-EAGAIN` after bounded yielding
  retries instead of being mistaken for corruption.
- Sweep pid-reuse: a recycled pid reads as "alive"; leaked
  segments then survive until explicit `IPC_RMID`.
- Trap-path `IPC_STAT` struct ABI: see INTEGRATION.md watch-item
  (kernel `shmid_ds` vs build-header `shmid_ds` on device).

## Handler-context safety

Tier-0 handlers are pure integer work on cached state; this core
deliberately stretches that: it issues real syscalls from signal
context. The argument, in one paragraph: every libc call the core
can reach (`open`, `mmap`, `munmap`, `flock`, `ftruncate`,
`unlink`, `fstat`, `read`, `write`, `getpid`, `sched_yield`) is a
thin syscall wrapper for a syscall whose number is **not** in
`kTrapNrs`, so the filter ALLOWs it and it cannot re-trap; the
core uses no malloc/stdio/`snprintf`/`getenv`/stdio locks (hand-
rolled formatting like trap.c), claims attach-table slots with
atomics (no mutex a signal could deadlock against), and takes no
lock across calls (per-operation `flock` on short-lived fds).
`flock`/`ftruncate` are not on POSIX's async-signal-safe list —
glibc/musl wrappers are single syscalls with no user-space state,
which is the practical basis here, same class of assumption as
trap.c's `write()`. Details and the sentinel/PC-range analysis:
`INTEGRATION.md`.

## Device tests

Guest build (aarch64, glibc or musl toolchain):

```sh
# shim path
aarch64-linux-gnu-gcc -O2 -shared -fPIC -o libarchsysvshim.so \
    sysv_shim.c sysvshm.c -pthread
aarch64-linux-gnu-gcc -O2 -o shm_roundtrip tests/shm_roundtrip.c

# on device, inside the guest rootfs environment:
ARCHBOX_ROOT=$PWD/root LD_PRELOAD=$PWD/libarchsysvshim.so \
    ./shm_roundtrip /tmp/archbox-shm-key
```

Expected: every line `PASS:`, final `PASS: 0 failure(s)`, exit 0.
The test covers private+keyed create, `EEXIST`/`ENOENT`/`EINVAL`
edges, `IPC_STAT` fields (size/mode/uid/nattch), fork child
attach-read-write, and `IPC_RMID`-while-attached with
attach-by-id afterwards. Its uid check (`stat uid == geteuid()`)
only passes with INTEGRATION.md patch 4 applied in trap builds —
in shim-only builds both sides are the real host uid and it
passes trivially; in trap builds without patch 4 it is expected
to fail and thereby prove the patch is needed. MIT-SHM check:
start the guest X server + an `XShmAttach` client (e.g. `x11perf`
or the desktop client) and confirm no `ENOSYS` on attach; segment
files should appear under `$ARCHBOX_ROOT/dev/shm/` while attached.
