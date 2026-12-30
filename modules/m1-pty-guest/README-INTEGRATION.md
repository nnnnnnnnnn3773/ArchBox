# m1-pty-guest — guest PTY exec (ld-linux) integration

Execs a *guest* program on a PTY through the guest's own dynamic linker,
instead of exec'ing a host binary. `NativePty.forkExecOnPty` (`modules/terminal`)
execs `argv[0]` directly on the host, which fails for a guest `/bin/bash`:
its interpreter (`PT_INTERP`, e.g. `/lib/ld-linux-aarch64.so.1`) and libraries
only exist inside the rootfs. This module builds, in C:

```text
execve(<rootfs>/lib/ld-linux-aarch64.so.1,
       [<rootfs>/lib/ld-linux-aarch64.so.1, --library-path,
        <rootfs>/usr/lib:<rootfs>/lib,
        <rootfs><guestProgramAbsPath>, args...],
       env)
```

ld-linux then loads `<rootfs><guestProgramAbsPath>`, synthesises the guest
program's `argv[0]` from that path, and passes `args...` after it — so
`args` **excludes** the guest `argv[0]` (e.g. `["-l"]` for a login shell).
The child PTY setup mirrors the `pty.c` sequence (close master →
`setsid()` → open slave → `TIOCSCTTY` → `dup2` 0/1/2 → close other fds →
`chdir` → optional trap hook → exec), including the CLOEXEC error pipe:
the parent returns the
pid only once `execve` has succeeded, else `-1` with the child reaped.

## Files

| File | What |
|---|---|
| `pty_guest.c` | JNI `forkExecGuestOnPty`, derived from `modules/terminal/native/pty.c`. Additive only: it does **not** duplicate `pty.c`'s other entry points, so it can merge into `libarchpty` next to `pty.c` (its helpers are file-static). Do not use it *instead of* `pty.c` — `createPty`/`readMaster`/… still come from there. |
| `GuestPtyLauncher.kt` | `com.archbox.terminal.GuestPtyLauncher` (`external fun forkExecGuestOnPty` + `forkExecGuest` convenience) and pure-Kotlin `GuestArgvBuilder` (no native load, host-JVM testable; unit-test-style examples in its KDoc). |
| `README-INTEGRATION.md` | This file. |

JNI symbols exported by `pty_guest.c` (same implementation):

| Symbol | Role |
|---|---|
| `Java_com_archbox_terminal_GuestPtyLauncher_forkExecGuestOnPty` | Canonical — matches the Kotlin object, so `GuestPtyLauncher` resolves with no `RegisterNatives`. |
| `Java_com_archbox_terminal_NativePty_forkExecGuestOnPty` | Alias, kept so the entry point is also reachable under the `NativePty_` prefix if a later refactor binds it from that class. |

## Build integration

NDK 27, C11, `aarch64-v8a` (the guest ld-linux path is aarch64-specific;
nothing else in the file is). Pick **one** of the two CMake options.

### Option A — standalone `libarchptyguest.so`

In the app module's `CMakeLists.txt` (or the wrapper it points at):

```cmake
# Adjust ARCHBOX_ROOT to the repo root (the directory containing modules/).
set(ARCHBOX_ROOT ${CMAKE_CURRENT_SOURCE_DIR}/../../../..)

add_library(archptyguest SHARED
    ${ARCHBOX_ROOT}/modules/m1-pty-guest/pty_guest.c)
target_compile_features(archptyguest PRIVATE c_std_11)
find_library(log-lib log)
target_link_libraries(archptyguest ${log-lib})
target_compile_options(archptyguest PRIVATE -Wall -Wextra -O2)
```

### Option B — merge into the existing `libarchpty`

Add `pty_guest.c` to the existing `archpty` target's sources (alongside
`pty.c`, not instead of it — e.g. whatever wrapper already does
`add_subdirectory(.../modules/terminal/native)`):

```cmake
target_sources(archpty PRIVATE
    ${ARCHBOX_ROOT}/modules/m1-pty-guest/pty_guest.c)
# archpty already sets C11 + links log; no other change needed.
```

`GuestPtyLauncher`'s `init` handles both: it tries
`System.loadLibrary("archptyguest")` and falls back to
`System.loadLibrary("archpty")`, so no Kotlin change is needed between
the options (if both libraries are built, `archptyguest` wins).

### Kotlin sources / Gradle

```gradle
android {
    ndkVersion = "27.x"
    defaultConfig { ndk { abiFilters "aarch64-v8a" } }
    sourceSets {
        main { kotlin.srcDir("$rootDir/modules/m1-pty-guest") } // or copy GuestPtyLauncher.kt in
    }
}
```

No new dependencies and no permissions: `GuestPtyLauncher.kt` is
stdlib-only, and `GuestArgvBuilder` is plain JVM Kotlin.

## TermSession changes needed

`TermSession` currently hard-calls `NativePty.forkExecOnPty(...)` in its
`init` (`app/.../terminal/TermSession.kt`). The minimal change is a
launcher-lambda constructor parameter defaulting to the host behaviour,
so existing call sites are untouched:

```diff
 class TermSession(
     command: List<String>,
     env: Map<String, String> = emptyMap(),
     cwd: String,
     rows: Int = 24,
     cols: Int = 80,
     var onExit: ((exitCode: Int) -> Unit)? = null,
+    private val execOnPty: (masterFd: Int, slaveName: String,
+                            argv: Array<String>, env: Array<String>,
+                            cwd: String) -> Int = NativePty::forkExecOnPty,
 ) : Closeable {
     // ... in init, replaces the direct NativePty.forkExecOnPty(...) call:
-        val childPid = NativePty.forkExecOnPty(
+        val childPid = execOnPty(
             masterFd = masterFd,
             slaveName = slaveName,
             argv = command.toTypedArray(),   // guest-view argv; guest launcher ignores it
             env = envArray,                  // TermSession's merged TERM/PATH/HOME + caller env
             cwd = cwd,
         )
```

Guest call site — capture the validated spec, forward the session's
merged `envArray` (don't rebuild env in the lambda, or TERM/PATH/HOME
handling diverges):

```kotlin
val rootfs = guestRootfsDir.absolutePath
val spec = GuestArgvBuilder.build(rootfs, "/usr/bin/bash", args = listOf("-l"))

// Construct OFF the main thread (blocks until exec succeeds), as today.
val session = withContext(Dispatchers.IO) {
    TermSession(
        command = listOf("/usr/bin/bash", "-l"), // guest-view; used for require()/errors
        cwd = rootfs,                            // host dir the child chdirs into pre-exec
        rows = 24, cols = 80,
        onExit = { code -> /* waiter thread: hop to Main */ },
        execOnPty = { masterFd, slaveName, _, envArray, cwdHost ->
            GuestPtyLauncher.forkExecGuestOnPty(
                masterFd = masterFd,
                slaveName = slaveName,
                rootfsPath = spec.rootfsPath,
                guestProgramAbsPath = spec.guestProgramAbsPath,
                args = spec.argsArray(),
                env = envArray,
                cwdHostPath = cwdHost,
            )
        },
    )
}
```

Notes:

- `command` keeps the guest view (`/usr/bin/bash`, not the host
  rootfs-prefixed path); only its non-emptiness and error messages use it.
  The real guest argv layout is pinned by `GuestArgvBuilder` (and rebuilt
  in C) — `argvArray()` on the spec is for tests/logging, not for exec.
- Nothing else in `TermSession` changes: reader/waiter threads, resize,
  signals and close escalation all operate on the master fd / pid as before.
- A missing ld-linux or guest program surfaces exactly like today's exec
  failure: `forkExecGuestOnPty` returns `-1`, `TermSession` throws
  `IllegalStateException`, details (errno + ld/program paths) in logcat
  under tag `archpty`.

## Trap-install hook (archloader, later)

`pty_guest.c` declares

```c
__attribute__((weak)) void guestTrapInstall(void);
```

and calls it in the child immediately before `execve` — after
`setsid`/`TIOCSCTTY`/`dup2`/fd-cleanup/`chdir`, before the guest image
replaces the process. If no linked library defines the symbol it resolves
to null and the call is skipped, so today's build is a no-op. When the
archloader trap lands, define it (default visibility) in a source added
to the `archptyguest`/`archpty` target; no change to `pty_guest.c` is
needed. Contract for the definition: post-fork/pre-exec context — keep it
async-signal-safe, no JNIEnv/Java refs, no reliance on inherited fds
(they are already closed except 0/1/2 and the error pipe).

## Fallback: ld-linux is a symlink

`execve` follows symlinks, so `<rootfs>/lib/ld-linux-aarch64.so.1` being a
symlink needs no C-side handling **provided the link stays inside the
rootfs**. The trap is an *absolute* symlink (common in distro rootfses):
`…/lib/ld-linux-aarch64.so.1 -> /usr/lib/ld-linux-aarch64.so.1`. The kernel
resolves absolute targets in the **host** namespace (there is no chroot
here), i.e. host `/usr/lib/…`, which does not exist on Android → exec
fails `ENOENT` and the launcher returns `-1`.

Fallback, at rootfs-preparation time (once, not per launch): make the
link rootfs-relative, or point it straight at the real file under the
rootfs, e.g. inside the rootfs:

```sh
ln -sf ld-2.39.so lib/ld-linux-aarch64.so.1            # same-dir relative
# or: ln -sf ../usr/lib/ld-linux-aarch64.so.1 lib/ld-linux-aarch64.so.1
```

Relative symlinks resolve relative to the link's directory, so they stay
under `<rootfs>` from the host's point of view and `execve` just works.
Preflight before launching (integrator code, not in the builder):

```kotlin
val ld = File(spec.ldLinuxPath)
require(ld.isFile) { "guest ld-linux missing/not-a-file: ${ld.absolutePath} " +
    "(fix absolute symlinks to be rootfs-relative - see README)" }
```

If a distro puts the linker somewhere else entirely (`/usr/lib/…`,
`/lib64/…`), fix it the same way: symlink `<rootfs>/lib/ld-linux-aarch64.so.1`
to the real file under the rootfs. The C path is fixed by design; a
configurable ld-relative-path parameter is the follow-up if rootfses turn
out to vary.

## Limitations

- **No filesystem isolation.** This changes only how the program is
  loaded (guest ld-linux + `--library-path`). There is no chroot, mount
  namespace or proot here: the guest still sees host paths (`open("/etc/…")`
  is the host's), and the child starts in the *host* `cwdHostPath`. Combine
  with the namespace/proot layer for a real guest filesystem view; the PTY
  and this exec step are unchanged by that layer.
- **Host paths must be absolute.** `rootfsPath` and `cwdHostPath` are
  host paths (no guest interpretation, no `~`); `guestProgramAbsPath` is
  guest-absolute. Relative values are rejected (`-1` in C,
  `IllegalArgumentException` in the builder).
- **aarch64 only:** guest ld-linux path and host ABI must both be aarch64.
- **Fixed library path:** exactly `<rootfs>/usr/lib:<rootfs>/lib`, in that
  order (matches the requested layout; ld.so's default search plus
  `DT_NEEDED` runpaths still apply after it).
- Strings cross JNI as modified UTF-8 C strings; embedded NULs in
  args/env/paths are rejected by `GuestArgvBuilder` (the C side would
  otherwise pass the encoding through silently).

## Quick sanity check

On an aarch64 device with a prepared rootfs: start a session via the
guest call site above and confirm `echo hello` round-trips and the guest
bash starts cleanly (no "cannot run binary" / interpreter errors, no
loader noise). Then temporarily
point `rootfsPath` at an empty directory: construction should fail fast
with the logcat `forkExecGuestOnPty: child setup/exec failed errno=2 …`
line and no leaked zombie (`TermSession` throws, master fd closed).
