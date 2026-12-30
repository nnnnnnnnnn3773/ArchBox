# m2-provision-hook — integration (Flow B)

Staging module. Nothing here is wired into `app/` yet, and nothing was
compiled or gradle-run while staging this (see *Verification status*).

## What this is

The one small `RootfsInstaller` change recommended as **Flow B** in
`modules/m1-provision-wire/README-INTEGRATION.md`: fold guest provisioning
(`pacman-key --init/--populate`, `useradd`, `usermod --lock` via
`com.archbox.provision.ProvisionRunner.runAll`) *inside*
`RootfsInstaller.install()`, **after** the `Provisioner` file steps and
**before** `gen-N.meta`/`current` are written — so a guest-provisioning
failure deletes the new generation and the previous generation stays
`current`, with no sidecar marker to gate on.

## Design decision (read before copying in)

Task sketch considered `(suspend (rootfs: File) -> ProvisionHookResult)?`
and the m1 Flow B sketch used a *blocking* hook
`((rootfsDir: File, report: ProvisionReport?) -> Unit)?` with `runBlocking`
at the host call site. Chosen, minimally:

```kotlin
// InstallerConfig (RootfsInstaller.kt), default null:
val guestProvisioningHook: (suspend (rootfs: File) -> Boolean)? = null
```

| Option | Verdict |
| --- | --- |
| **Suspend hook in `InstallerConfig`, bridged by `runBlocking` in the installer (chosen)** | Host hook is a plain suspend lambda (idiomatic next to `ProvisionRunner.runAll`, no `runBlocking` at the host site); `install()` keeps its blocking signature, so `ArchBoxHost.startInstall()` (`withContext(IO) { installer.install(token) }`) and plain constructions (`RootfsInstaller(filesDir)` in the debug probe, default `InstallerConfig()` in `createArchBoxHost`) compile unchanged. Cost: the installer file imports `kotlinx.coroutines.runBlocking` (seam S1 below). |
| Blocking hook, `runBlocking` in the host (m1 sketch) | Works, but pushes the coroutine bridge into every caller and invites a host-side `runBlocking` nested inside the installer's IO thread. Rejected: one bridge, in one place. |
| Make `install()` itself `suspend` | Biggest break: every non-coroutine caller needs a scope; cancellation-token contract changes. Rejected. |
| Constructor parameter on `RootfsInstaller` (m1 sketch) instead of `InstallerConfig` | Equally viable; `InstallerConfig` chosen per task spec, and it lets `createArchBoxHost` set the hook with one `installerConfig.copy(guestProvisioningHook = …)` line (snippet §2). |

### Semantics (exact)

In `install()`, in this order: extract → validate → `Provisioner.apply`
file steps (if `runProvisioning`) → `throwIfCancelled()` → **hook** →
`throwIfCancelled()` → write `gen-N.meta` → flip `current` → `Ready`.

- Hook **returns true** → proceed to meta/`current` as today. Unchanged success path.
- Hook **returns false** → installer throws its existing
  `ProvisioningException("Guest provisioning hook returned false for …")`
  (seam S3) → existing `cleanupFailedGeneration` path: new `gen-N/` deleted,
  `gen-N.meta` deleted (not yet written at hook time — belt and braces),
  previous generation untouched and still `current`,
  `InstallerState.Failed` emitted, exception rethrown to the caller.
- Hook **throws** → propagates verbatim through the same cleanup/`Failed`
  path (incl. `CancellationException`, caught by the existing first catch).
  Host snippets should therefore map `ProvisionResult.Failure` to `false`
  (structured) and only throw for exceptional cases.
- Hook **null (default)** → skipped; byte-for-byte the old behaviour.

Coupling: hook invocation is *not* gated on `runProvisioning`. If the hook
is set, it runs whenever the install reaches that point; keep
`runProvisioning = true` (default) when setting it — the hook receives a
rootfs whose file steps already ran, and guest commands against a
file-unprovisioned rootfs are the caller's bug, not the installer's.
The hook receives **no `ProvisionReport`** (signature is `File`-only per
task spec); rebuild descriptors with `Provisioner().guestCommands()`.
Report warnings from the file-step run are not carried into the plan —
accepted trade-off, noted so nobody assumes otherwise. Widening the hook
signature later is a breaking change and was deliberately not done here.

Cancellation honesty: the caller's `CancellationToken` gates hook entry
and exit only (post-hook check = seam S2). It is **not** linked to the
`runBlocking` Job inside the hook, so cancelling the token mid-hook does
not interrupt `ProvisionRunner`/the manager's blocking `waitFor` — the
hook runs to completion, then the install aborts and discards the
generation before any flip. (With `ManagerProvisionExecutor` that is
inherited behaviour anyway; a capturing executor that kills by pid would
additionally need Job linkage — deferred, not hidden.)

## ArchBoxHostFactory patch (primary wiring)

Full snippet: `src/main/java/com/archbox/host/ArchBoxHostFactory.kt.txt`.
Summary: build the hook per invocation (manager/launcher are bound to the
single generation rootfs, unknown until the hook fires), env from
`GuestEnv(rootfs, GuestDesktopStarter.runtimeDir(filesDir)).build()`, the
**same** env map handed to `GuestSessionManager(launcher, { env })` and to
`ProvisionPlan.build(Provisioner().guestCommands(), rootfs, env)`, executor
`ManagerProvisionExecutor(manager)` over
`NativeGuestLauncher(rootfs, closeStdinOnExec = true)` (swap point for a
future capturing executor), and one line in `createArchBoxHost`'s factory:

```kotlin
config = installerConfig.copy(
    guestProvisioningHook = guestProvisioningHook(appContext.filesDir, guestProvisionLog),
)
```

`createArchBoxHost` gains a trailing `guestProvisionLog: (String) -> Unit = {}`
parameter. Existing call sites (`createArchBoxHost(applicationContext)`,
default `InstallerConfig()`) are unaffected.

### Flow A fallback (only if the above is deferred)

Exactly as in m1's README: leave the hook null, run `ProvisionRunner.runAll`
after `install()` returns, and gate every session start on the sidecar
`archroot/gen-N.guest-provisioned` (written atomically on Success; missing
sidecar re-runs the idempotent plan). Snippet §3 in the `.kt.txt` file.
Do not run Flow A and Flow B for the same install.

## Copy-in instructions (main session)

1. Replace `app/src/main/java/com/archbox/installer/RootfsInstaller.kt`
   with `src/main/java/com/archbox/installer/RootfsInstaller.kt` here
   (identical to the integrated file except the 4 hunks in MANIFEST.md).
2. Apply the `createArchBoxHost` patch from the `.kt.txt` snippet
   (imports listed at its top; all symbols verified against integrated
   `app/` sources at staging time).
3. Copy `src/test/java/com/archbox/tests/RootfsInstallerGuestHookTest.kt`
   to `app/src/test/java/com/archbox/tests/` and run it.
4. No new dependencies for the app build (`kotlinx.coroutines` 1.10.2 is
   already an `implementation` dep via `kotlinx-coroutines-android`);
   a standalone pure-JVM compile of just the installer would need
   coroutines-core on the classpath (seam S1).
5. Pinned constants (`DEFAULT_ROOTFS_URL`, `PINNED_ROOTFS_SHA256_HEX`,
   `PINNED_ROOTFS_SIZE_BYTES`, `MIN_FREE_SPACE_BYTES`), strip behaviour
   (`stripFirstComponent`), extraction, and the meta/`current` write order
   are untouched — verify against MANIFEST.md before merging.

## Tests

`RootfsInstallerGuestHookTest` (unit-test style, self-contained fake HTTP +
in-memory tar.xz, JUnit 5 + `@TempDir`):

| Case | Pins |
| --- | --- |
| `hookTrueFlipsMarkerAfterHookSawProvisionedRootfsAndOldMarker` | success flips marker; inside the hook: file steps done, meta absent, old marker intact (**S1**) |
| `hookFalseKeepsPreviousMarkerAndDeletesNewGeneration` | false → `ProvisioningException`, gen-2 + meta deleted, gen-1 stays current, `Failed` emitted (**S3**) |
| `hookThrowsKeepsPreviousMarkerAndDeletesNewGeneration` | throw propagates verbatim, same cleanup (no new seam) |
| `hookNullBackCompatFlipsMarkerAsBefore` | default null hook = old behaviour (no new seam) |
| `hookThrowsCancellationKeepsPreviousMarkerAndDeletesNewGeneration` | cancellation takes the existing cleanup branch (no new seam) |
| `tokenCancelledDuringHookReturningTrueStillAbortsBeforeFlip` | token fired during hook + `true` result still aborts pre-flip (**S2**) |

## Verification status

Staged by text inspection only: original vs staged file compared hunk by
hunk (MANIFEST.md), pinned constants/grepped symbols re-read in the staged
copy, host-snippet symbols checked against integrated `app/` sources
(`GuestSessionManager` primary constructor, `NativeGuestLauncher`
convenience constructor incl. `closeStdinOnExec`, `GuestDesktopStarter.runtimeDir`,
`ProvisionRunner.runAll(plan, executor, log)`, `ProvisionPlan.build(List<GuestCommand>, …)`).
**Not compiled, not gradle-run, no test executed** — per staging
constraints (`app/` untouched, no gradle in this step). First main-session
action: run the copied unit test, then a device install with a failing
guest step to confirm gen-N cleanup on hardware.
