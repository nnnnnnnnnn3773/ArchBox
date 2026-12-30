# m2-trap-tier1 — staging notes

Evolved staging copies of the integrated loader sources
(`app/src/main/cpp/loader/trap.c/.h`, `pathshim.c`, Tier-0 + Tier-1
identity trap), written clean-room against the integrated files and
`modules/native-loader/README-INTEGRATION.md`. Nothing here is wired
into the build yet; integrate by replacing the three loader files
with the staging copies (layout mirrors `loader/`), then rebuild the
guest-glibc shim as described in the integration README.

| File | What it is |
|---|---|
| `trap.c` | Full modified Tier-0 trap + Hunks T1/T3/T4 (below) |
| `trap.h` | Full modified header: stand-in helper decl, comment updates |
| `pathshim.c` | Full modified shim: stand-in retry, `lstat`/`fstatat`, `link`/`linkat` copy-fallback |
| `trap_tier1.c` | Patch-notes: per-hunk map + exact trap.c snippets. **Not a TU** for the build (empty TU, `#if 0` body; safe to compile, pointless to link) |

## What changed, file by file

### `trap.h`
- `#include <stddef.h>` for `size_t`.
- New declaration `int arch_trap_standin_path(root, guest_path, out, out_cap)`
  with the purity contract (see below).
- Comments: legacy nr-only table now says mknod/mknodat answer
  `-ENOSYS` there but are intercepted by the real handler first.

### `trap.c`
- **T1 — pure helper** (common region, all ABIs):
  `arch_trap_standin_path()` returns 0 and writes
  `<root>/usr/lib/archbox-standin<guest_path>` only for absolute
  `/proc`/`/sys` paths at a `/` boundary; `-1` otherwise / on
  overflow. No globals, no getenv/malloc/filesystem, errno
  untouched. Root `/` normalises to `/usr/lib/archbox-standin/...`.
- **T3 — mknod/mknodat handler** `handle_mknodat()` (+ `handle_mknod()`
  for the old shape, alias-guarded):
  - `S_IFCHR`/`S_IFBLK` + fake-root (cached euid==0): creates a
    **regular empty file** via raw `openat(O_CREAT|O_EXCL|O_WRONLY,
    mode&07777)`, closes it, returns 0. It is *not* a device node.
  - char/block + non-root: `-EPERM`. Regular/no-type: created for
    any guest (kernel-legal). FIFO: `-ENOSYS` (unchanged; needs a
    filter-sentinel pass-through — follow-up, see `trap_tier1.c`).
    Socket/other: `-EINVAL`. `dev` ignored; `EEXIST`/`EACCES` etc.
    come straight from the raw openat.
- **T4 — dispatch**: handler gains `__NR_mknodat`/`__NR_mknod`
  branches. Filter and `kTrapNrs` **unchanged** (both nrs were
  already trapped); openat is untrapped by our filter, so the raw
  creation needs no sentinel, only the `t_in_passthrough` guard.
- Async-signal-safety: handler additions use only cached state,
  `arch_raw_syscall6`, and the pure helper pattern already in the
  file. No malloc/stdio/getenv introduced in handler context.

### Decision: stand-in retry is in `pathshim.c`, not the trap handler
Tier-0 `trap.c` traps **no** path syscalls and does **no** path
translation (verified: no open/openat/stat/access/newfstatat in
`kTrapNrs`; sentinels exist only for uname/rt_sigprocmask). Per the
brief's conditional, the `/proc`+`/sys` ENOENT/EACCES retry is
therefore implemented at shim level, using the pure trap.c helper.
A handler-side retry is listed as a follow-up in `trap_tier1.c`
(new trap nrs + sentinels + cached root at install).

### `pathshim.c`
- **Stand-in retry** for `open`, `openat`, `stat`, `lstat` (new),
  `fstatat` (new), `access`: on first-try `ENOENT`/`EACCES` for an
  absolute, non-exempt `/proc/...`/`/sys/...` guest path, retry
  once under `$ARCHBOX_ROOT/usr/lib/archbox-standin/` + guest path.
  If the retry fails, the **original** errno is restored.
  `ARCHBOX_EXEMPT_PREFIX` paths never retry. Unset `ARCHBOX_ROOT`
  disables everything (also keeps the trap install gate unchanged).
- **`link`/`linkat` copy-fallback** (Android forbids hard links for
  apps, so the real `linkat` is used only for non-file types):
  - Both sides resolved through the existing rewriter first.
  - Symlink source (no `AT_SYMLINK_FOLLOW`): `readlinkat` +
    `symlinkat` recreate at destination, verbatim target,
    best-effort `utimensat(AT_SYMLINK_NOFOLLOW)` times.
  - Regular source (or followed symlink to a regular file): copy
    bytes via `openat`/`O_EXCL` create, `fchmod(st_mode & 07777)`,
    `utimensat(atime/mtime)`; partial copies are `unlinkat`ed.
    Opened with `O_NOFOLLOW` unless following (TOCTOU guard).
  - Dir/fifo/device/socket: real `linkat` pass-through (kernel
    `EPERM`/`EINVAL` propagate). Unknown flags: `-EINVAL`
    (kernel-like). `AT_EMPTY_PATH`: pass-through, unresolved.
  - **dirfd-relative resolution**: relative sides are materialised
    via `readlink("/proc/self/fd/<dirfd>")` (`/proc/self/cwd` for
    `AT_FDCWD`), joined, and run through `rewrite_path()`; only a
    guest-prefix hit outside the root switches to the rewritten
    absolute form — otherwise the race-free `(dirfd, relative)`
    pair is kept for the kernel. Limits: non-path fds
    (socket/pipe/memfd), deleted dirs (`" (deleted)"` → fallback,
    dirfd still valid), fd-reuse race between readlink and use,
    no lexical `.`/`..` collapsing (kernel resolves the join).

## Test commands (device, guest shell via the loader)

Setup: place stand-in fixtures in the rootfs before starting the
guest, e.g. on the host side:

```sh
mkdir -p "$ROOTFS/usr/lib/archbox-standin/proc" \
         "$ROOTFS/usr/lib/archbox-standin/sys/kernel"
printf 'Linux version standin\n' > "$ROOTFS/usr/lib/archbox-standin/proc/version"
printf 'standin\n' > "$ROOTFS/usr/lib/archbox-standin/sys/kernel/hostname"
```

Note: Android's own `/proc/version` exists and usually reads fine,
so it **shadows** the stand-in by design (retry only on
ENOENT/EACCES). To exercise the retry, pick a host-missing path,
e.g. `/proc/archbox-version` with a stand-in fixture of that name:

```sh
# 1) linkat copy-fallback: regular file (bytes+mode+times, fresh inode)
printf 'hello\n' > foo; chmod 640 foo; touch -d '2001-02-03 04:05:06' foo
link foo bar && stat -c '%a %Y %i' foo bar   # mode+mtime match, inode differs
cat bar                                      # hello
link foo bar                                 # EEXIST, both names kept

# 2) linkat copy-fallback: symlink recreated as symlink
ln -s foo slink; link slink slink2 && ls -l slink2   # -> foo
ln -s foo slink3; link --follow slink3 foo2 2>/dev/null || true  # (busybox may lack --follow; use a test binary)

# 3) stand-in retry (host-missing + stand-in present)
cat /proc/archbox-version                    # stand-in contents
ls /sys/kernel/hostname 2>&1 || true          # host /sys/kernel/hostname may exist; ENOENT applies per-device
stat /proc/version                           # host file wins (documented shadowing)

# 4) mknod fake-root behaviour (guest boots fake-root by default)
mknod /tmp/nulltest c 1 3 && ls -l /tmp/nulltest   # regular empty file, NOT char device
# non-root case: relaunch the guest with ARCHBOX_FAKE_UID=1000 in its env, then:
# mknod /tmp/nulltest2 c 1 3  -> EPERM
mkfifo /tmp/fifo1 || true                      # still ENOSYS/EINVAL-class failure (documented TODO)

# 5) regression: existing rewriting still works
cat /etc/hosts                                 # from $ARCHBOX_ROOT/etc/hosts
```

Compile check (NDK r27, no Gradle), from a copy of the three files:

```powershell
& $ndk\toolchains\llvm\prebuilt\windows-x86_64\bin\clang.exe `
  --target=aarch64-linux-android26 -std=c11 -Wall -Wextra -c `
  -I. trap.c pathshim.c trap_tier1.c
```

## Risks / known divergences

- **Copy ≠ hard link**: fresh inode, `nlink==1`, no shared writes,
  no xattrs/ACLs/ownership propagation, sparse files become dense,
  and `O_EXCL` creation means copy-vs-target races differ subtly
  from `linkat`. Guests relying on inode identity (`st_nlink`,
  `st_ino` equality) will notice.
- **Symlink targets copied verbatim**: absolute guest targets
  (`/usr/lib/...`) point at the Android host root when the kernel
  resolves them, not the rootfs. Translating targets would break
  relative-target layouts; left as a documented limit.
- **Stand-in shadowing**: readable host `/proc`/`/sys` entries win;
  the stand-in only appears after host `ENOENT`/`EACCES`. Some
  host entries return kernel/Android data that the guest fake
  identity (uname, ids) claims is something else — inconsistency
  is inherent to the no-chroot design, not new here.
- **Write-to-proc surprise**: `open("/proc/x", O_CREAT|O_WRONLY)`
  where the host fails and a stand-in *directory* exists will
  create a regular file inside the stand-in tree.
- **`/proc/self/fd` resolution limits**: see the `resolve_dirfd_abs`
  comment — deleted dirs, anon fds, and the readlink→use race all
  fall back to (dirfd, relative), which is correct but unrewritten.
- **mknod FIFO still fails** (`-ENOSYS`): guests calling `mkfifo`
  under a fake-root build system will still trip; needs the
  sentinel pass-through sketched in `trap_tier1.c`.
- **Fake device files are regular files**: reads give EOF, writes
  grow a disk file, `ioctl` fails — tools probing `/dev/null`
  semantics via the fake node get wrong answers silently.
- **Handler pointer dereference** (pre-existing Tier-0 property,
  unchanged): bogus guest path pointers fault in-handler instead
  of returning `-EFAULT` for the mknod path-pointer case — the
  kernel validates the pointer for the raw openat, but a null
  path is passed through and returns the kernel's `-EFAULT`
  faithfully; unmapped-but-nonnull pointers fault as before.
- **Not built/tested here**: staging only, no Gradle run, no
  device run. First integration step is the compile check above,
  then the device commands above on a real aarch64 device.
