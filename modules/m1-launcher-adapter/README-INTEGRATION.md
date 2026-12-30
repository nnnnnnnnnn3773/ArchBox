# m1-launcher-adapter — integration

`GuestLauncher` implementation on top of `NativeLoader` (`libarchloader.so`),
in **pipes mode**. Package `com.archbox.session.adapter`, sources in
`src/main/java/com/archbox/session/adapter/`:

| File | Role |
|---|---|
| `NativeGuestLauncher.kt` | `GuestLauncher` over `NativeLoader.execGuest/killGuest/waitGuest/lastError`; owns the pid → streams registry and reader threads. Also `GuestExecException`. |
| `PipeStreams.kt` | Close-safe parent-end stream wrappers (`GuestPipeInputStream`/`GuestPipeOutputStream`), `GuestStreams` (the three parent ends of one guest), internal pipe factory + child-end handles. |

No Android UI. No new dependencies: Android framework only
(`ParcelFileDescriptor.createPipe`, `Os.close`; minSdk 26 is fine), plus the
existing app-side `com.archbox.NativeLoader` and `com.archbox.session.GuestLauncher`
(guest-session module). Coroutines are **not** used by this adapter — the
blocking calls are the `GuestLauncher` contract itself; `GuestSessionManager`
already dispatches them on IO.

## Pipes mode vs PTY mode (read first)

This adapter attaches guest stdio to **anonymous pipes**: no PTY, no line
discipline, no job control, `isatty()` is false in the guest. It is the right
path for **provisioning and non-interactive commands** (`pacman`, `systemctl
enable`, init scripts, one-shot tools that read commands from stdin).

Interactive terminal sessions (`manager.startShell()` / a guest app's UI)
belong to the **PTY launcher (m1-pty-guest agent)**, which attaches the same
loader to a PTY slave instead. `GuestSessionManager` takes a single
`GuestLauncher`, so pick per deployment: this adapter alone for
provisioning-only use, or the PTY adapter for the interactive session
(provisioning then runs through it too — pipe-vs-PTY is invisible to the
manager). Do not wire this adapter to the terminal UI expecting job control.

## Wiring

```kotlin
val rootfs = File(filesDir, "rootfs")

val launcher = NativeGuestLauncher(
    rootfs = rootfs,                                   // File convenience ctor (or rootfsPath = rootfs.absolutePath)
    onStdout = { pid, chunk ->                         // reader-thread callbacks, optional
        logBuffer.append(pid, chunk)                   // chunk is a fresh copy per read; safe to retain
    },
    onStderr = { pid, chunk -> logBuffer.append(pid, chunk) },
    closeStdinOnExec = true,                           // provisioning through the manager: see "stdin" below
    logger = { message -> Log.w("NativeGuestLauncher", it) },
)

val manager = GuestSessionManager(launcher = launcher, guestEnv = guestEnv)

// Provisioning (unchanged manager API):
val results = manager.runProvisioningCommands(
    listOf(listOf("pacman", "-Syu", "--noconfirm"), listOf("/usr/bin/true"))
)

// Driving the launcher directly (non-interactive program fed via stdin):
lifecycleScope.launch(Dispatchers.IO) {                // blocking calls: never main
    val pid = launcher.exec(listOf("/bin/sh", "-c", "cat > /tmp/x"), env, cwd = null)
    launcher.streamsFor(pid)?.stdin?.apply { write("hello\n".toByteArray()); flush(); close() }
    val exitCode = launcher.waitFor(pid)               // also closes/removes streamsFor(pid)
}
```

`rootfsPath` must be an absolute host path (`File(rootfs).isAbsolute` is
required at construction); trailing slashes are normalised by the loader.

## Lifecycle

1. `exec(argv, env, cwd)` — validates argv/env (no NULs, no `=` in keys),
   resolves `argv[0]` (below), creates the three pipes, calls
   `execGuest(rootfs, program, argv[1..], envPairs, stdinFd, stdoutFd, stderrFd)`.
   Returns the pid **only after execve succeeded** — the loader's error pipe
   makes pre-exec failure synchronous. Registers `streams[pid]`, starts
   reader threads if callbacks are set, closes the parent's child-end fds
   (finally path), and returns.
2. While it runs: feed stdin via `streamsFor(pid)?.stdin`; output arrives
   via the callbacks (reader threads) **or** by reading
   `streamsFor(pid)?.stdout/stderr` directly — never both for the same side
   (two concurrent readers would split the bytes; with callbacks set, don't
   read those streams yourself).
3. `stop`/cancel: `kill(pid, 15)` → grace → `kill(pid, 9)` (the manager
   drives this via `stop()`), or close `streamsFor(pid)?.stdin` first if the
   guest is expected to exit on stdin EOF.
4. `waitFor(pid)` — blocks until reaped, returns the decoded status, then
   joins reader threads (bounded by `readerJoinTimeoutMs`, default 2 s
   total), closes all three parent ends, and removes the `streams` entry.
   When `waitFor` returns, callback delivery is complete up to guest exit
   (unless a grandchild kept a pipe open past the join timeout — logged).
5. `closeStreams(pid)` / `closeAllStreams()` — manual teardown without
   reaping (e.g. app shutdown). Idempotent; no-op after `waitFor`.

On any `exec` failure: every pipe fd created so far is closed (parent ends
in the catch, child ends in the finally), no `streams` entry is left, and a
`GuestExecException` is thrown. If exec succeeded but a later local step
failed, the guest is best-effort SIGKILLed and reaped before throwing, so
failures never orphan a running guest.

## fd ownership rules (the short version: we own it; you just close stdin)

| fd | Holder after `exec` returns | Closed by |
|---|---|---|
| stdin read end (guest fd 0) | guest (loader `dup2`ed its copy) | guest exit |
| stdin write end | `streams[pid].stdin` (`GuestPipeOutputStream`) | you, `waitFor`, or `closeStreams` |
| stdout/stderr read ends | `streams[pid].stdout/.stderr` | `waitFor`/`closeStreams` (reader threads read them meanwhile if callbacks set) |
| parent's copies of the child ends | nobody — closed inside `exec` | `exec` (finally, success **and** failure) |

Rules behind the table:

- **The loader `dup()`s every fd it is given and never consumes the
  caller's.** So our parent copies of the child ends must be closed as soon
  as `execGuest` returns — keeping the stdout write end open in the parent
  would stop the read end from ever seeing EOF, and reader threads (and
  direct readers) would hang after the guest exits. `exec` does this before
  returning; integrator code never sees those fds.
- Parent ends have exactly one closer each (the stream wrappers, CAS-guarded
  so double-close is a no-op). `GuestStreams.close()` closes stdin first so
  a guest blocked on fd 0 sees EOF. Closing stdout/stderr while the guest
  still writes delivers SIGPIPE/EPIPE to the guest — teardown only after
  kill/reap, except stdin whose close is the normal EOF signal.
- Raw fds are obtained with `ParcelFileDescriptor.createPipe()` +
  `detachFd()` (the documented route to JNI fd ints); ownership transfers
  to the stream/`RawFdHandle` at detach. Integrators should not re-wrap or
  close the adapters' streams behind its back.

### stdin and provisioning

`GuestSessionManager.runProvisioningCommands` has no stdin API: it execs,
then immediately `waitFor`s. If the stdin write end stayed open, a command
that reads stdin would block in `waitFor` forever. Therefore set
**`closeStdinOnExec = true`** when this instance is used solely as the
manager's launcher — the guest gets EOF on fd 0 immediately. Leave it
`false` only when your own code feeds stdin via `streamsFor(pid)` (direct
launcher use, or after `startProgram` returns the pid) and closes it when
done; forgetting that close is the same hang.

## Threading

- `exec`/`kill`/`isAlive`/`waitFor` are blocking and thread-safe. Via
  `GuestSessionManager` they run on `Dispatchers.IO` — keep it that way;
  direct callers must use `withContext(Dispatchers.IO)` (or a worker thread).
  Never main: `waitFor` parks the thread in the native wait and interrupting
  it does not unblock the wait (the loader retries EINTR), so cancellation
  must go through `kill` first, as the manager's `stop()` does.
- Reader threads (only when callbacks are set) are daemon threads named
  `archbox-guest-<pid>-stdout|stderr`. Per stream, callbacks are sequential;
  stdout and stderr callbacks run concurrently with each other. Keep them
  fast and non-blocking, retain the chunk freely (fresh copy per read), and
  don't call `waitFor`/`closeStreams` for the same pid from inside one
  (joining yourself is guarded, but closing the stream mid-callback will end
  that reader). Callback exceptions are caught and logged; draining continues.
- `lastError()` is thread-local in the loader: this adapter reads it on the
  same thread immediately after the failing call. It is safe because all
  launcher calls are dispatched per-thread by the manager/IO dispatcher —
  just don't add caching threads around it.

## isAlive and zombies (why not just `kill(pid, 0)`)

A guest that exited but hasn't been reaped is a zombie, and `kill(pid, 0)`
still succeeds on zombies. `GuestSessionManager` polls `isAlive` during
stop-escalation and only then calls `waitFor` — with a naive kill-probe it
would report the exited guest alive forever, escalate to SIGKILL (no-op on
a zombie) and return -1 "still alive". So `isAlive` here treats
`/proc/<pid>/stat` state `Z`/`X` as dead, a missing `/proc` entry (with
`/proc` mounted) as gone, and only falls back to `killGuest(pid, 0)`
(0 or EPERM = alive) when `/proc` itself is unavailable.

## Error mapping

`GuestLauncher` returns: exit code 0..255, or 128+signal when killed. This
adapter keeps that exact contract and throws only where the contract has no
channel:

| Situation | Native result | Adapter behaviour |
|---|---|---|
| Guest never started (program/ld-linux missing or not executable, fork/execve failure) | `execGuest` = -1, `lastError()` = errno | throws `GuestExecException(errno)` — message has errno name, resolved program, argv, rootfs. All pipe fds closed, nothing registered. Manager: `Failed` state / provisioning result `pid=-1, exitCode=-1` with this message. |
| Pipe creation / `.so` load failure around the call | exception, no errno | throws `GuestExecException(-1, …, cause)` (errno shown as `n/a`). |
| Guest started, bad ELF / missing interpreter libs at runtime | guest exits 127 | **not** an exec failure: `exec` returned a pid, `waitFor` returns 127. |
| Normal exit | decoded 0..255 | `waitFor` returns it. |
| Killed by signal (incl. manager's SIGKILL) | decoded 128+signal (137 for SIGKILL, 143 for SIGTERM) | `waitFor` returns it. |
| `waitFor` on non-child / already reaped | `waitGuest` = -1, errno ECHILD/EINVAL | throws `IllegalStateException` (streams still cleaned up). -1 is never returned as a status, so it can't collide with the manager's `EXIT_NOT_REAPED` sentinel. |
| `kill` to a dead pid | `killGuest` = -1, ESRCH | returns `false`, not logged (expected race). Other errnos logged, still returns `false`. Never throws. |
| Writing to closed stdin | — | `IOException` from the stream (feed only via `streamsFor(pid)?.stdin` while it is open). |
| Reader callback throws | — | logged; draining continues with the next chunk. |

Common errnos you may see in `GuestExecException.errorCode`: 2 ENOENT
(program or `<rootfs>/lib/ld-linux-aarch64.so.1` missing — check the rootfs
extraction), 13 EACCES (not executable, or noexec app storage), 8 ENOEXEC,
12 ENOMEM, 22 EINVAL.

## Limitations inherited from the loader (not fixable here)

- **`cwd` is ignored.** `arch_exec_guest` has no chdir parameter; a non-null
  cwd is logged once per exec and dropped. The guest inherits the app
  process's cwd. Fix belongs in the loader (add a cwd argument), not here.
- **argv[0] seen by the guest is the host path** `<rootfs><program>` (the
  loader execs `ld-linux … <rootfs><program> args…`). Programs that branch
  on argv[0] should use basename.
- **Bare-name resolution** (`pacman` → searched in `env["PATH"]`, then
  `/usr/local/bin:/usr/bin:/bin`) checks the *host* file under the rootfs
  for an executable regular file. A shebang script still won't run: ld.so is
  invoked on it as an ELF (guest exits 127). Program must be a guest ELF.
- **No segfault/COREDUMP distinction**: signal deaths are always 128+signal.
- **Grandchildren holding pipes**: a daemonised grandchild inherits
  stdout/stderr, so EOF (and reader-thread exit) waits for it. `waitFor`
  caps the join at `readerJoinTimeoutMs` and proceeds; late output from such
  grandchildren may be dropped when the streams close.
- **Pid reuse**: like any pid API, a reaped pid recycled by an unrelated
  process can look alive to `isAlive`. The manager only queries pids it
  just started and reaps promptly, so this is theoretical here.

## Integration checklist

1. Copy `src/main/java/com/archbox/session/adapter/` into the app module
   (package path as-is). Requires the app's `com.archbox.NativeLoader` +
   `libarchloader.so` (native-loader module) and
   `com.archbox.session.GuestLauncher` (guest-session module) already present.
2. Construct one `NativeGuestLauncher` with the extracted rootfs path;
   inject into `GuestSessionManager` (provisioning deployments: add
   `closeStdinOnExec = true`).
3. Decide the output sink: callbacks (logged/captured by your code) or
   direct-read via `streamsFor(pid)` for directly-driven executions — not both.
4. Smoke-test on device: provisioning `listOf("/bin/true")` → exit 0;
   `listOf("false")` → 1; a missing program → `GuestExecException` ENOENT
   in the provisioning result's `error`; `manager.stop()` on a sleeper →
   137 after SIGTERM grace if it ignores SIGTERM (or 143).
