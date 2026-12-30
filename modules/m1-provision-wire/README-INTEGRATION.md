# m1-provision-wire — integration

Staging module. Nothing here is wired into `app/` yet.

## What this is

The missing link between three existing pieces:

| Existing piece | Role |
| --- | --- |
| `RootfsInstaller.install()` (`com.archbox.installer`) | download → verify → extract → **file** provisioning → generation marker flip |
| `Provisioner.apply()` (`com.archbox.installer`) | pure-Kotlin file steps (pacman.conf, mirrorlist, hwdb-hook mask, sudoers) + returns `GuestCommand` **descriptors** for `pacman-key --init/--populate`, `useradd`, `usermod --lock`. It never executes them. |
| `GuestSessionManager.runProvisioningCommands()` (`com.archbox.session`) | runs guest argv lists under proot, returns argv/pid/exitCode/error per command. No output capture, no per-command env, no kill handle. |

This module (package `com.archbox.provision`, coroutines + stdlib only,
no Android/UI types, no `Context` — `filesDir`/rootfs arrive as `File`):

| File | Contents |
| --- | --- |
| `ProvisionPlan.kt` | `ProvisionPlan.build(reportOrCommands, rootfs, env, config)` — pure function freezing descriptors into `PlannedProvisionCommand`s: stable id, effective env (`ARCHBOX_ROOT` forced to this rootfs), per-command timeout (120 s default, 300 s `pacman-key --init`, 180 s `--populate`), per-id tolerated-failure rules. Data only, unit-testable with fakes. |
| `ProvisionRunner.kt` | `ProvisionRunner.runAll(...)` — executes a plan in order, fail-fast, with per-command timeout backstop, tolerated-failure handling, bounded stderr tails, structured `ProvisionResult.Success` / `Failure(commandIndex, command, exitCode, stderrTail, error, timedOut)`. |
| `ProvisionExecutor.kt` | The `ProvisionExecutor` seam + `ManagerProvisionExecutor`, the default adapter over `GuestSessionManager`. |

API at a glance:

```kotlin
// Spec entry point (default Provisioner config, manager adapter):
val result: ProvisionResult = ProvisionRunner.runAll(manager, rootfs, env, log)

// Full control (preferred when the installer produced a ProvisionReport,
// and the only way to plug a capturing executor later):
val plan = ProvisionPlan.build(report, rootfs, env)
val result: ProvisionResult = ProvisionRunner.runAll(plan, ManagerProvisionExecutor(manager), log)
```

## Copy-in instructions (main session)

1. Copy `src/main/java/com/archbox/provision/` to `app/src/main/java/com/archbox/provision/`.
2. No new dependencies: files import only `com.archbox.installer.{GuestCommand, ProvisionReport, Provisioner}`,
   `com.archbox.session.GuestSessionManager`, `java.io.File`, and
   `kotlinx.coroutines` (already required by `GuestSessionManager`).
3. Wire the call sequence below into the first-run/startup flow.

## Sequence: extract → file provision → guest provision → mark validated

### Which capabilities exist today (read this before assuming)

`RootfsInstaller.install()` is **blocking/synchronous** (call it on
`Dispatchers.IO`; bridge coroutine cancellation with a
`SimpleCancellationToken` cancelled from the calling `Job`). With
`InstallerConfig.runProvisioning = true` (the default) it already:

1. downloads/verifies the pinned archive,
2. extracts into a fresh `gen-N/` directory,
3. runs `Provisioner.apply()` **file steps only** on that directory and
   keeps the `ProvisionReport` in `InstallResult.provisionReport`,
4. writes `gen-N.meta` (`generation=`, `sha256=`, `url=`, `completedAtEpochMs=`),
5. atomically flips the `current` marker to the new generation,
6. emits `InstallerState.Ready(result)`.

It does **not** run `pacman-key`/`useradd` — those descriptors are yours
to execute afterwards (step 3 below). Restart/cleanup semantics of the
installer: on any failure before the flip it deletes the partial
generation and the previous generation stays `current`;
`pruneOldGenerations(keepNewest = 1)` deletes everything except the
current and newest generations, and must only be called once the new
generation has been validated by the session layer.

> ⚠️ **Marker timing caveat.** Because step 5 happens inside
> `install()`, `current` already points at the new generation *before*
> guest provisioning runs. `current == installed` therefore does **not**
> mean "keyring initialised, user exists". Until the recommended hook
> below lands, gate session start on the sidecar marker in Flow A.

### Flow A — works with today's public API (recommended now)

```kotlin
// 1. Install (blocking → IO). File provisioning happens inside install().
val token = SimpleCancellationToken()
val job = viewModelScope.launch {
    val installResult = withContext(Dispatchers.IO) {
        installer.install(cancellationToken = token)
    }
    // 2. Resolve rootfs + env. filesDir arrives as a plain File; no Context here.
    val rootfs = installer.currentRootfsDir() ?: error("no current generation")
    val env = GuestEnv(rootfs, waylandRuntimeDir).build()

    // 3. Guest provisioning — only if this generation was never validated.
    val gen = installResult.generation
    if (!guestProvisionedMarker(installer, gen).exists()) {
        val report = installResult.provisionReport
        val plan = if (report != null) {
            ProvisionPlan.build(report, rootfs, env)
        } else { // installer ran with runProvisioning=false
            ProvisionPlan.build(Provisioner().guestCommands(), rootfs, env)
        }
        when (val result = ProvisionRunner.runAll(plan, ManagerProvisionExecutor(manager), log)) {
            is ProvisionResult.Success -> {
                markGuestProvisioned(installer, gen)      // sidecar, see below
                installer.pruneOldGenerations(keepNewest = 1) // previous gen now deletable
            }
            is ProvisionResult.Failure -> showProvisionFailure(result) // table below; offer Retry
        }
    }
    // 4. Only now start the interactive session (manager.startShell() etc.).
}
job.invokeOnCompletion { if (it is CancellationException) token.cancel() }
```

Notes on Flow A:

- **Env must match the manager.** `runProvisioningCommands` takes no env;
  it uses the manager's `envProvider()`. Construct the manager with the
  *same* env given to the runner —
  `GuestSessionManager(launcher, { env })` (primary constructor) or
  `GuestSessionManager(launcher, GuestEnv(rootfs, waylandRuntimeDir))`
  (convenience constructor) — otherwise the runner's plan env (including
  the forced `ARCHBOX_ROOT`) is documentation only and the guest sees
  whatever the manager was built with. A capturing executor (§ below)
  applies the plan env itself and removes this coupling.
- **`plan.env` already contains `ARCHBOX_ROOT = rootfs.absolutePath`**
  (forced by `ProvisionPlan.build`, warning recorded if your env had a
  different one). `GuestEnv.build()` sets the same key; values otherwise
  pass through verbatim — never rewrite `XDG_RUNTIME_DIR`.
- **Sidecar marker** (app-layer file beside the generation, not inside
  the rootfs):

  ```kotlin
  fun guestProvisionedMarker(installer: RootfsInstaller, gen: Int): File =
      File(installer.archrootDir, "gen-$gen.guest-provisioned")

  fun markGuestProvisioned(installer: RootfsInstaller, gen: Int) {
      val target = guestProvisionedMarker(installer, gen)
      val tmp = File(target.parentFile, ".${target.name}.tmp")
      tmp.writeText("ok\n"); tmp.renameTo(target) // or Files.move(ATOMIC_MOVE) like InstallerState.writeTextAtomically
  }
  ```

  Check it on **every** startup before starting a session:
  `currentGeneration()` → sidecar exists? If the app died between
  `install()` and guest provisioning, the missing sidecar re-runs the
  (idempotent) plan — this is the enforced gate that makes the early
  `current` flip safe. The previous generation directory is your
  fallback until `pruneOldGenerations()` runs after Success.
- If you run the installer with `runProvisioning = false`, do the file
  steps yourself between extract and guest commands, on IO:
  `Provisioner().apply(rootfsDir, token) { step -> /* InstallerState.Provisioning(step) */ }`
  (steps: `pacman-conf`, `mirrorlist`, `mask-hwdb-hook`, `sudoers`,
  `guest-commands`). It is idempotent and atomic-per-file, so re-running
  it after a crash is safe.

### Flow B — recommended, needs one small `RootfsInstaller` change

Fold guest provisioning *inside* `install()`, before the marker flip,
so a guest-provisioning failure deletes the new generation and the
previous one stays `current` (the existing `cleanupFailedGeneration`
path) — no sidecar needed. In `RootfsInstaller.install()`, after the
`provisioner.apply(...)` block and before metadata/`current` are
written, invoke a new blocking hook:

```kotlin
// RootfsInstaller constructor:
private val guestProvisioningHook: ((rootfsDir: File, report: ProvisionReport?) -> Unit)? = null

// in install(), right after the provisioning block:
guestProvisioningHook?.invoke(allocatedDir, provisionReport)

// app side (install() already runs on a background thread):
guestProvisioningHook = { rootfsDir, report ->
    val env = GuestEnv(rootfsDir, waylandRuntimeDir).build()
    val plan = /* build from report, or Provisioner().guestCommands() */
    val result = runBlocking { ProvisionRunner.runAll(plan, executor, log) }
    if (result is ProvisionResult.Failure) {
        throw ProvisioningException("guest provisioning failed at step ${result.command.id}: ...")
    }
}
```

Throwing from the hook reuses the installer's existing failure path
(partial generation deleted, `InstallerState.Failed` emitted). Until
this lands, use Flow A's sidecar.

## Stderr capture: the `ProvisionExecutor` seam

`GuestSessionManager` cannot provide per-command output or timeout
kills today: `GuestLauncher.exec` returns only a pid (no pipes), and
`runProvisioningCommands` blocks in `waitFor` and returns results only
after exit — the pid is unknowable mid-run, so nothing can be killed
and no stderr exists to match tolerances against.

`ProvisionExecutor` is the seam that fixes this **without touching the
runner or plan**: the runner only ever sees `ProvisionExecution`
(pid, exitCode, bounded stdout/stderr tails, error, timedOut).
`ManagerProvisionExecutor` (shipped) adapts the manager as-is;
a capturing executor in the main session adapts the native launcher
(m1-launcher-adapter's `NativeGuestLauncher`) and is a drop-in
replacement at the `ProvisionRunner.runAll(plan, executor, log)` call
site.

### What the capturing adapter must provide

1. **Pipes per pid.** `exec` already returns the pid immediately
   (existing `GuestLauncher` contract). The native layer must expose
   that pid's stdout/stderr — ideally pipe fds created *before* fork,
   registered through a small addition to the launcher interface,
   e.g. `fun pipesFor(pid: Int): Pair<InputStream, InputStream>` or an
   `onOutput(pid, isStderr, bytes)` callback. Drain both pipes
   immediately (concurrently, on IO) into bounded tail buffers that
   keep the last ~8 KiB and keep draining past the bound — a child
   blocked on a full pipe deadlocks provisioning.
2. **Env verbatim.** Pass `command.environment` (the effective plan env
   the runner hands over) straight to `exec`, including the
   `XDG_RUNTIME_DIR` exemption. `workingDirectoryOnHost` is the host
   `cwd` File; if the native layer wants the guest-absolute cwd,
   `command.workingDirectory` carries it verbatim.
3. **Timeout by kill, not by cancellation.** Enforce `timeoutMs`
   inside the executor with a watchdog: on expiry, escalate
   SIGTERM (15) → grace → SIGKILL (9) → grace → `waitFor` reap
   (the session layer's `stop(pid)` for a non-tracked pid, or
   `launcher.kill/isAlive/waitFor` directly — same constants/graces:
   3 s / 2 s / 100 ms poll). Return `timedOut=true` with the reaped
   code. Do **not** enforce the budget by cancelling a blocking
   `waitFor` — cancellation of a thread blocked there takes effect
   only when the process exits anyway. Same kill-and-reap under
   `NonCancellable` on caller cancellation, then rethrow.
4. **Contract otherwise:** never throw for a non-zero guest exit
   (encode `exitCode`); encode start failures as `exitCode=-1` + `error`;
   bound tails before returning.

Sketch (shape only — adapt pipe names to the real
`NativeGuestLauncher` API):

```kotlin
class CapturingProvisionExecutor(
    private val launcher: GuestLauncher,          // NativeGuestLauncher
    private val pipes: ProvisionPipes,            // main-session additions: drain(pid, stream, sink)
    private val io: CoroutineDispatcher = Dispatchers.IO
) : ProvisionExecutor {
    override val capturesOutput = true

    override suspend fun run(command: PlannedProvisionCommand, env: Map<String, String>, timeoutMs: Long): ProvisionExecution {
        val stdout = TailBuffer(8_192); val stderr = TailBuffer(8_192)
        var pid = -1
        var timedOut = false
        try {
            pid = withContext(io) { launcher.exec(command.argv, env, command.workingDirectoryOnHost) }
            val drains = listOf(
                async(io) { pipes.drain(pid, STDOUT, stdout) },
                async(io) { pipes.drain(pid, STDERR, stderr) }
            )
            val watchdog = launch(io) { delay(timeoutMs); timedOut = true; killEscalate(pid) }
            val code = withContext(io) { launcher.waitFor(pid) }   // blocking; watchdog kills by pid
            watchdog.cancel()
            withTimeoutOrNull(2_000) { drains.forEach { it.await() } } // EOF on exit; cap if a grandchild holds the pipe
            return ProvisionExecution(pid, code, stdout.tail(), stderr.tail(),
                error = if (timedOut) "killed after ${timeoutMs} ms" else null, timedOut = timedOut)
        } catch (e: CancellationException) {
            if (pid > 0) withContext(NonCancellable + io) { killEscalate(pid); runCatching { launcher.waitFor(pid) } }
            throw e
        } catch (t: Throwable) {
            return ProvisionExecution(pid, -1, stdout.tail(), stderr.tail(), error = t.message ?: t.javaClass.simpleName)
        }
    }
    // killEscalate: SIGTERM, poll isAlive ≤3s, SIGKILL, poll ≤2s (launcher.kill/isAlive)
}
```

### Timeout/cancellation behaviour by adapter (honest matrix)

| | `ManagerProvisionExecutor` (default) | Capturing executor |
| --- | --- | --- |
| stderr/stdout tails | always `null` (unavailable) | real bounded tails (`""` = captured, empty) |
| stderr-substring tolerances | cannot fire | fire |
| exit-code tolerances (e.g. `useradd` 9) | fire | fire |
| per-command timeout | **reported only**: runner backstop cannot interrupt the manager's blocking `waitFor`; process runs to natural exit | hard: watchdog kills by pid at `timeoutMs`, reaps, `timedOut=true` |
| caller cancellation | takes effect after current `waitFor` returns; runner `ensureActive()` stops the next command | kill+reap under `NonCancellable`, then propagates |
| env applied | manager's `envProvider` (must equal runner env — see Flow A) | plan env passed to `exec` verbatim |

Default budgets (`ProvisionPlanConfig`): 120 s per command;
`pacman-key-init` 300 s; `pacman-key-populate` 180 s. Override via
`ProvisionPlanConfig(defaultTimeoutMs, timeoutMsById, tolerancesById)`.

### Retry / idempotency semantics

**Retry = re-run the whole plan from index 0.** Every step is
repeat-safe, so no resume bookkeeping:

| id | argv (from `Provisioner`) | re-run behaviour | tolerance encoded by default |
| --- | --- | --- | --- |
| `pacman-key-init` | `pacman-key --init` | existing keyring → gpg "already exists" class message, or exit 0 | tolerated if stderr/stdout/error contains `already exists` / `already initialized` (capturing executor only) |
| `pacman-key-populate` | `pacman-key --populate archlinuxarm` | re-imports keys, exits 0 | strict |
| `useradd` | `useradd --create-home --shell /bin/bash --groups wheel archbox` | user exists → exit 9 | tolerated: exit 9, or `already exists` in output |
| `usermod-lock` | `usermod --lock archbox` | locking a locked account exits 0 | strict |

Timeouts are **never** tolerated. A timed-out `pacman-key --init` may
have left a partial keyring; the retry above is exactly the tolerated
path. With the manager adapter, wait until the abandoned process is
known gone before retrying (§ matrix).

## Failure → UI mapping suggestions

Drive the progress UI from the runner's `log` lines
(`[3/4] useradd useradd --create-home … — Create guest user archbox…`,
then `ok` / `tolerated …` / `FAILED …` + `| stderr` lines), and map
`ProvisionResult.Failure` as follows. `command.description` is the
step title; `command.id` picks the category; `stderrTail == null`
means "capture unavailable" — show the details expander with exit code
+ argv, not an empty box. Always offer **Retry** (whole plan, above);
offer **Reinstall rootfs** (a fresh `install()`, then prune) only as
secondary/destructive.

| Failure shape | User copy (suggestion) | Actions |
| --- | --- | --- |
| `timedOut && id == pacman-key-init` | "Setting up package signing is taking a long time. This can happen on a busy phone — retrying usually finishes it." | Retry |
| `timedOut` (other ids) | "A setup step timed out (`<description>`). Check storage/thermal state and retry." | Retry |
| `exitCode == -1 && error != null` (never started) | "The guest engine couldn't start `<argv[0]>`. <error>" in details. | Retry / Reinstall |
| `id == pacman-key-populate`, exit ≠ 0 | "Couldn't load package-signing keys. The rootfs may be incomplete." + stderr in details | Retry / Reinstall |
| `id == pacman-key-init`, exit ≠ 0 (not tolerated) | "Couldn't initialise the package-signing keyring." + stderr in details | Retry |
| `id == useradd`, exit ≠ 0, ≠ 9 | "Couldn't create the guest user." + stderr in details | Retry / Reinstall |
| `id == usermod-lock`, exit ≠ 0 | "Couldn't lock the guest user password." + stderr in details | Retry |
| any other id, exit ≠ 0 | "Setup step failed: `<description>` (exit N)." + stderr in details | Retry |
| `Success` with `tolerated=true` outcomes | no error UI; optional info line "…already existed — ok" | — |

Also surface `ProvisionReport.warnings` (e.g. hwdb hook not found) and
plan warnings (`ProvisionPlan.warnings`, e.g. overridden
`ARCHBOX_ROOT`) as non-fatal log/info lines, never as blockers.

## Testing shape (no guest needed)

`ProvisionPlan.build` is pure (fake `GuestCommand` lists + any `File`
path; the rootfs need not exist). The runner takes any
`ProvisionExecutor`, so a fake returning canned `ProvisionExecution`s
covers ordering, fail-fast, tolerance, and timeout classification in
plain unit tests.

## Assumptions / open items

- `Provisioner` today emits no per-command `environment` or
  `workingDirectory`; the plan honours both if a future descriptor sets
  them (guest cwd maps lexically under the rootfs for host-cwd
  executors; `ARCHBOX_ROOT` still always wins).
- The `sudo` package must be present in the bootstrap for the
  provisioner's sudoers file to mean anything (pre-existing
  `Provisioner` assumption).
- The capturing adapter's pipe API names are TBD by m1-launcher-adapter;
  the sketch above marks the intended shape. Main session owns that
  class; this module intentionally ships no fake native launcher.
- `runAsRootInGuest` is carried through the plan for the executor; the
  manager adapter currently runs everything as guest root via proot
  fake-root, matching `Provisioner`'s descriptors (all root).
