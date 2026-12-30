# m2-audit — first-install path (read-only audit, fix-spec)

Scope: integrated code under `app/src/main/java/com/archbox/` — `host/ArchBoxHost.kt`,
`host/MainActivityHost.kt`, `app/MainActivity.kt`, `installer/{RootfsInstaller,Provisioner,InstallerState}.kt`,
`provision/*.kt`, `session/GuestSessionManager.kt` (+ `GuestEnv`, `session/adapter/NativeGuestLauncher` where the
trace reaches them), and the shell call sites (`shell/ArchBoxApp.kt`, `shell/StartScreen.kt`,
`shell/InstallerScreen.kt`) needed to trace the click. Method: full reads + repo-wide grep for call sites.
No code was changed; §6 is a patch *spec* only.

## Verdict in one paragraph

The download→verify→extract→**file**-provision→marker chain is correctly wired and the pinned
config is now correct (§3). But guest provisioning (`pacman-key --init/--populate`, `useradd`, `usermod --lock`)
is **prepared as data and never executed by anything**: `com.archbox.provision.*` is integrated but has
zero callers in `app/src/main`, and no `GuestSessionManager`/`NativeGuestLauncher`/`GuestEnv` is ever
constructed in production code. Worse, the `current` marker flips *before* any guest command would run
(and detection equates marker+paths with "installed"), so a fresh install reports Done, shows
"Provision rootfs: guest commands" as completed, and traps the user in an unprovisioned rootfs with no
UI path back to install. One-line fix shape: run the existing `ProvisionRunner` inside the installer
before the marker flip (Flow B below), plus a startup heal for rootfses already installed by the
current build. Details: F1, F2.

| # | Finding | Severity |
|---|---|---|
| F1 | Guest provisioning commands never executed; whole `provision/` package dead in production | **Critical** |
| F2 | Marker flips before guest provisioning; "installed" gate is marker-only → unprovisioned rootfs is unrecoverable from UI | **High** |
| F3 | Host not retained across config change → orphan install + possible concurrent second install racing `.part`/gen dirs | **High** |
| F4 | Shell navigates to Linux tab *before* knowing install started; failed start → dead InstallerScreen (no Cancel/Retry) | Medium |
| F5 | Cancellation is token-only (no Job cancel); blocked reads/`waitFor` delay effect up to timeouts | Medium |
| F6 | `pruneOldGenerations()` never called → old generations accumulate (~extracted size each) | Medium |
| F7 | UI labels the descriptor-preparation step "guest commands" and marks it Done — implies execution that never happens | Low (subsumed by F1 fix) |
| F8 | Stale KDoc in `MainActivityHost` claims pinned defaults are unpinned placeholders (now false) | Low |
| F9 | Hardcoded duplicate of `requiredRootfsPaths` in detector; size-walk cap likely makes size always "unknown" | Low |
| F10 | `validateExtractedRootfs` runs before `Provisioner`, making provisioner's missing-`pacman.conf` fallback unreachable via installer | Low |

---

## 1. Step-by-step trace: "Install Linux" click → `rootfsInstalled` refresh

1. **Button.** `shell/StartScreen.kt:75-80` — `GlassButton(text = state.primaryActionLabel, onClick = onInstallOrOpenClick)`;
   label is "Install Linux" when `!rootfsInstalled` (`shell/ShellUiState.kt:49`).
2. **Shell wrapper navigates first, then calls the callback.**
   `shell/ArchBoxApp.kt:152-155`:
   ```kotlin
   onInstallOrOpenClick = {
       selectTab(ShellTab.Linux)
       onInstallOrOpenClick()
   },
   ```
   Note the order — navigation is unconditional and precedes the (discarded) start result. See F4.
3. **Default callback.** `host/MainActivityHost.kt:105`:
   `onInstallOrOpenClick = onInstallOrOpenClick ?: { host.onInstallOrOpenClick(); Unit }`
   (`MainActivity.kt:23` passes no overrides, so defaults are the production path.
   Cancel/retry defaults at `MainActivityHost.kt:106-107` likewise.)
4. **Host entry.** `host/ArchBoxHost.kt:684-687` `onInstallOrOpenClick()`:
   returns `false` immediately if `_startState.value.rootfsInstalled`, else `startInstall()`.
   It does **not** check `isInstalling` (see §4.3).
5. **Guard + launch.** `host/ArchBoxHost.kt:626-662` `startInstall()`: closed/no-factory → `false`;
   atomic check-and-set of `installActive` under `installLock` (lines 630-634); resets speed tracker;
   presets `_installerState = Downloading` (line 639, so the InstallerScreen is never blank);
   launches on the host scope (`SupervisorJob + ioDispatcher`, line 515):
   ```kotlin
   val installer = factory()                                   // line 642, on IO thread
   withContext(ioDispatcher) { installer.install(token) }      // line 643 (nested same-dispatcher, harmless)
   ```
   `factory()` is `MainActivityHost.kt:149-155` — builds a **new** `RootfsInstaller(filesDir, config, stateListener = { hostRef.get().onEngineInstallerState(it) })` per attempt.
6. **Installer pipeline.** `installer/RootfsInstaller.kt:296-419` `install(token)`:
   - per-instance `running.compareAndSet` guard (300-302; see §4.3 — new instance per attempt, so cross-instance protection is nil);
   - `ensureChecksumPinned()` fail-closed (308, impl 810-816), `mkdirs`, `checkFreeSpace(2.5 GiB)` (312);
   - reuse cached archive if present + pinned size/hash still match, else download with Range-resume to `.part`, verify SHA-256, atomic-rename into place (318-349);
   - `allocateGenerationDir()` → `gen-N/` (352-356), emit `Extracting`, `extractTarXz` tar-slip-safe (358-363), `validateExtractedRootfs` required paths (364);
   - **file provisioning**: `provisioner.apply(allocatedDir, token) { emit(Provisioning(step)) }` (366-371) — writes pacman.conf options, mirrorlist, hwdb-hook masks, sudoers into the tree (`Provisioner.kt:227-295`). The 5th step, `guest-commands` (`Provisioner.kt:275-280`), only *prepares descriptors*; the returned `ProvisionReport.guestCommands` (`Provisioner.kt:291`, `RootfsInstaller.kt:400`) is stored in `InstallResult` and **never read again by any production code**.
   - `throwIfCancelled()` (373), write `gen-N.meta` (379-387), **atomically flip `current` marker** (388), `switched = true` (389), build `InstallResult`, emit `Ready` (404), return (405).
   - Any failure before the flip: `cleanupFailedGeneration` deletes the partial gen + meta, previous generation stays current, `Failed` emitted, exception rethrown (406-415).
7. **State mapping back to UI.** Engine emits synchronously on the installer (IO) thread via `stateListener`
   → `ArchBoxHost.onEngineInstallerState` (`ArchBoxHost.kt:589-617`) → `InstallerUiStateMapper.map` (307-403).
   `Provisioning` maps onto phase `Extracting` + a 4th "Provision rootfs: …" step (356-368, 422-455);
   download speed EMA under `speedLock` (590-609).
8. **`rootfsInstalled` flip + refresh.** On `Ready` (`ArchBoxHost.kt:611-616`): immediately
   `_startState.update { rootfsInstalled = true, size = null, version = null }`, then `refreshRootfsAsync()`
   → `refreshRootfs()` (558-570) re-runs `RootfsDetector.detect` on `ioDispatcher` (marker → gen dir →
   required paths `etc, usr/bin, etc/pacman.conf`, lines 240-270) and republishes size/version.
   Startup does the same once via `LaunchedEffect(host) { host.refreshRootfs() }` (`MainActivityHost.kt:92-94`).
9. **Navigation consequence.** `shell/ArchBoxApp.kt:103-112`: with `LinuxDestination.Auto`, the installer
   screen is shown only while `!rootfsInstalled || installerState.isActive || isError`. The moment
   `Ready` flips `rootfsInstalled` (step 8) and the mapped state is `Done` (not active/error), the
   Linux tab switches to `TerminalScreen` — currently the placeholder, since `MainActivity.kt:23`
   passes no `terminalContent` override (`MainActivityHost.kt:85` default). Nothing in this path
   constructs a guest session, let alone runs provisioning first.

**Where the trace breaks:** between step 6's `provisioner.apply(...)` and the marker flip (388) there
should be guest-command execution. There is none. `ProvisionRunner.runAll` exists
(`provision/ProvisionRunner.kt:160-338`) and is exactly the missing executor — grep of `app/src/main`
shows it referenced only inside its own package (see §5). The m1-provision-wire README flagged this
precisely: "Nothing here is wired into `app/` yet" (`modules/m1-provision-wire/README-INTEGRATION.md:3`),
marker-timing caveat at lines 69-73, and the fix (Flow B, lines 152-181). Integration copied the
classes in but never the call.

---

## 2. Findings

### F1 — Critical: guest provisioning commands are never executed

Evidence chain:
- `Provisioner.guestCommands()` (`installer/Provisioner.kt:184-220`) emits, in order:
  `pacman-key --init` (187), `pacman-key --populate <keyring>` (191), `useradd --create-home --shell … archbox` (196-210), `usermod --lock archbox` (213-217, if `lockUserPassword`).
- `Provisioner.apply` returns them in `ProvisionReport.guestCommands` (291) with KDoc "never executes guest commands" (83-88, 131-135).
- `RootfsInstaller` stores the report in `InstallResult.provisionReport` (400). Grep for `provisionReport` in `app/src/main`: only the definition, the assignment, and the constructor param — **zero readers**. The host mapper on `Ready` reads only `downloadedBytes/totalBytes` (`ArchBoxHost.kt:373-374`) and discards generation/rootfsDir/report (`InstallResult` at `RootfsInstaller.kt:193-206`).
- `provision/ProvisionRunner.kt`, `ProvisionPlan.kt`, `ProvisionExecutor.kt` (+ `ManagerProvisionExecutor` → `GuestSessionManager.runProvisioningCommands`, `ProvisionExecutor.kt:154`) form a complete, tested-shape execution path — with **no production caller** (grep §5).
- The prerequisites for calling it also don't exist in production wiring: no `GuestSessionManager(`,
  `NativeGuestLauncher(`, or `GuestEnv(` construction anywhere in `app/src/main` (only class definitions
  and KDoc mentions); `createArchBoxHost` (`MainActivityHost.kt:137-159`) wires settings + installer
  only — no launcher/manager/env/rootfs-dir-for-guest, and no `waylandRuntimeDir` is ever supplied
  (the canonical one already exists: `GuestDesktopStarter.runtimeDir(filesDir)` =
  `<filesDir>/.wayland-rt`, `desktop/GuestDesktopStarter.kt:60-61`, matching `wayland/WaylandSession.java:180`).

Impact: keyring never initialised/populated (first real `pacman -S` cannot verify signatures);
user `archbox` never created, so the provisioned `/etc/sudoers.d/archbox` NOPASSWD file grants rights
to a nonexistent user and `GuestEnv.HOME = <rootfs>/home/archbox` (`session/GuestEnv.kt:49`) points at
a directory `useradd --create-home` was supposed to create. The first session/pacman use fails, with
no in-app explanation. (Pre-existing assumption also unverified in this trace: the `sudo` package must
be present in the bootstrap for the sudoers file to mean anything — m1 README lines 342-344.)

### F2 — High: marker flips before guest provisioning; detection = "installed" is marker-only

- File provisioning correctly happens *before* the flip (`RootfsInstaller.kt:367-371` before 388) —
  the claim "marker flips before provisioning" is true only for **guest** provisioning, which doesn't happen at all.
- `RootfsDetector.resolveRootfsDir` (`ArchBoxHost.kt:240-264`) declares installed iff `current` parses
  to a gen dir containing `etc`, `usr/bin`, `etc/pacman.conf` (168, 266-270) — all satisfiable by
  extraction alone, before `Provisioner` even runs. No keyring/user/sidecar check exists.
- Consequences compound F1: (a) UI shows the "guest commands" step Done (F7); (b) after `Ready`,
  `ArchBoxApp.kt:103-112` swaps installer→terminal placeholder; (c) if the app dies anywhere after
  the flip — or simply on next cold start — `refreshRootfs` reports installed, Start shows
  "Open Linux", `onInstallOrOpenClick` no-ops (`ArchBoxHost.kt:685`), and **there is no UI path to
  re-run provisioning or reinstall** short of clearing app data. This is the m1 README's key finding
  (lines 69-73: "`current == installed` therefore does not mean 'keyring initialised, user exists'").
- Note the asymmetry that makes Flow B safe: failure *before* line 388 deletes the new generation and
  keeps the old one current (406-415, `cleanupFailedGeneration` refuses after `switched`, 1070-1081).
  Any guest-provisioning step placed after 388 would not roll back — placement is the whole fix (P1).

### F3 — High: host is not retained across configuration change → orphan + racing installs

- `app/MainActivity.kt:16`: `private val host by lazy { createArchBoxHost(...) }` — a new host per
  Activity instance. `onDestroy` (29) deliberately skips `close()` when `isChangingConfigurations`,
  per the host contract ("call close when finished for good — not on configuration changes",
  `ArchBoxHost.kt:498-500`) — but that contract assumes the *same* host instance is retained.
  With `by lazy` it is not: rotation/process recreation abandons the old host with its
  `SupervisorJob` scope (515) still running any in-flight install (its `stateListener` keeps updating
  a dead host's flows via `hostRef`, `MainActivityHost.kt:145-157`), while the new Activity builds a
  fresh host with `installActive = false`.
- The new host can therefore start a second install concurrently. Each attempt builds a new
  `RootfsInstaller` (factory, `MainActivityHost.kt:149-155`), so the installer's per-instance
  `running` AtomicBoolean (`RootfsInstaller.kt:270, 300-302`) does not exclude the other instance:
  both write the same `downloads/rootfs.tar.xz.part`, and `allocateGenerationDir` (1058-1068, also
  ignoring `mkdirs()` result) can hand out racily. Fix in P2 (retain host in a ViewModel/Application
  scope; close only when finishing).

### F4 — Medium: navigation precedes start-result; a refused start lands on a dead screen

`ArchBoxApp.kt:152-155` selects the Linux tab, then invokes the callback whose Boolean result is
discarded (`MainActivityHost.kt:105` wraps to `Unit`). If `startInstall()` returns `false`
(already-active — e.g. double-tap via Start tab while installing, since the Start button is never
disabled and `isInstalling` is unused, §5 — closed host, or no factory), the user sits on
`InstallerScreen` with `installerState ?: InstallerUiState()` = Idle (`ArchBoxApp.kt:160`):
Cancel only renders when `isActive`, Retry only when `isError` (`shell/InstallerScreen.kt:80-93`) —
a dead screen showing Idle steps. The guard itself is safe (no double install, §4.3); only the UX
contract is wrong. Fix in P3 (thread the Boolean through; navigate only on start/installed).

### F5 — Medium: cancellation wiring is cooperative-token-only

- Shell path is correctly plumbed: `InstallerScreen` Cancel → `ArchBoxApp.onCancelInstall` →
  `MainActivityHost.kt:106` → `ArchBoxHost.cancelInstall()` (672-676) → `token.cancel()`.
- But `cancelInstall` does **not** cancel the install coroutine `Job` (none is retained — the
  `scope.launch` at 640 discards it). The token is polled between chunks in download/hash/extract/
  file-provision steps (`RootfsInstaller.kt:759, 501, 547, 917`; `Provisioner.kt:243,250,257,269,276`),
  so cancel latency is bounded by one blocking unit of work: one socket read (up to the 60 s
  `readTimeoutMs`, `RootfsInstaller.kt:73, 161-163`), one XZ/tar chunk read, or forever until the
  current blocking call returns — and a read-timeout surfaces as `DownloadException` ("Download
  interrupted…"), not the mapper's "Installation cancelled." (only `CancellationException` gets that
  copy, `ArchBoxHost.kt:383-384`).
- If P1 wires guest provisioning via `ManagerProvisionExecutor`, the same caveat is documented in-tree
  (`ProvisionRunner.kt:128-135`, `ProvisionExecutor.kt:132-135`): the manager's blocking `waitFor`
  cannot be interrupted and reveals no pid to kill, so cancel takes effect between commands
  (`ensureActive`, `ProvisionRunner.kt:180`), and a "timeout" is only reported at natural exit.
  `close()` (`ArchBoxHost.kt:690-695`) has the same shape (token + scope cancel, joins nothing).
- Minor: the launch catch at 644 swallows `CancellationException` instead of rethrowing — harmless
  today (post-close), but it will mask scope cancellation once the Job is retained (P4 note).

### F6 — Medium: `pruneOldGenerations()` is never called in production

`RootfsInstaller.pruneOldGenerations(keepNewest=1)` (449-463) is public API whose KDoc says "Call
after install() has succeeded and the new generation has been validated by the session layer" — grep
shows no production caller. Every reinstall therefore keeps all previous generations (each several
GiB extracted; the installer itself demands 2.5 GiB free, line 45) plus the retained verified archive
(by design, line 197). On a phone this eventually surfaces as `InsufficientSpaceException` on a
reinstall that would otherwise fit. Fix in P5 (call after guest-provisioning success, on IO).

### F7 — Low: UI claims guest commands ran

`Provisioner.apply` emits step `guest-commands` (275-280) meaning "descriptors prepared";
`InstallerUiStateMapper.provisioningLabel` renders it "Provision rootfs: guest commands"
(`ArchBoxHost.kt:452`), and on `Done` the step is marked `Done` (433-435). Until P1 makes an
`InstallerState.Provisioning("guest-commands")` emission bracket *actual execution*, the honest label
for the file-stage emission is "prepared". Subsumed by P1's re-emission point; listed so the
interim state isn't mistaken for working provisioning.

### F8 — Low: stale pinned-config KDoc (docs now contradict code)

`MainActivityHost.kt:131-135` still says installer defaults "are currently unpinned placeholders:
until the main session pins the release asset… `startInstall()` surfaces
`Failed(UnpinnedChecksumException)`". That is no longer true (§3). Risk: a maintainer "fixes" the
non-bug by setting `allowUnpinnedSha256 = true`. Fix in P6 (doc-only).

### F9 — Low: detector duplicates installer paths; size likely always unknown

- `RootfsDetector.REQUIRED_ROOTFS_PATHS` (`ArchBoxHost.kt:168`) hardcodes a copy of
  `InstallerConfig.requiredRootfsPaths` (`RootfsInstaller.kt:82`). `createArchBoxHost` accepts a
  custom `InstallerConfig` (`MainActivityHost.kt:139`) — a caller who changes required paths gets a
  detector that disagrees with the installer. Single-source it (P6).
- Size walk cap is 20,000 entries (171, 201-221): a full Arch rootfs will exceed this, so
  `rootfsSizeBytes` will be `null` ("installed, size unknown") on essentially every real install.
  Documented behaviour (150-154), flagged only so nobody treats it as a regression later; raise the
  cap or drop the walk if Start-screen size matters.

### F10 — Low: validation precedes provisioning, orphaning a provisioner fallback

`validateExtractedRootfs` (364) requires `etc/pacman.conf` before `Provisioner.apply` (367), whose
`applyPacmanConf` can create a minimal file when missing (`Provisioner.kt:307-309`). Via the
installer path that fallback is unreachable (validation throws first). Harmless — arguably correct
fail-fast on a corrupt archive — noted for completeness.

---

## 3. Pinned config verdict: now correct ✅

- `DEFAULT_ROOTFS_URL` = proot-distro **v4.34.2** `archlinux-aarch64-pd-v4.34.2.tar.xz`
  (`RootfsInstaller.kt:30-31`), `PINNED_ROOTFS_SHA256_HEX` = `dabc2382…f81` (34-35),
  `PINNED_ROOTFS_SIZE_BYTES` = `163_892_644` (38) — byte-identical to the verified pin in
  `modules/m1-rootfs-pin/PINNED_ROOTFS.md:13-15`.
- `InstallerConfig()` defaults adopt all three (67-69), plus `runProvisioning = true` (84),
  `stripFirstComponent = true` (90, correct for the `archlinux-aarch64/`-wrapped tarball, 86-88),
  `minFreeSpaceBytes` = 2.5 GiB (45, 71), `allowUnpinnedSha256 = false` (75) with fail-closed
  `ensureChecksumPinned()` (810-816) enforced before any network I/O (308, 601).
- Production uses the defaults: `createArchBoxHost` default param (139) and `MainActivity.kt:16`
  passes no override. A caller-supplied unpinned config still fails closed — intended.
- Only the surrounding KDoc is stale (F8).

---

## 4. Cross-cutting verdicts requested

### 4.1 Cancellation — see F5. Wiring exists end-to-end (shell→host→token→engine polls);
missing: retained Job cancel, and any kill path for in-flight guest processes (impossible via the
manager adapter; needs the capturing executor, `ProvisionExecutor.kt:47-52`, later).

### 4.2 IO dispatcher usage — correct ✅ (one redundancy, one nit)

- Host scope is `SupervisorJob() + ioDispatcher` (default `Dispatchers.IO`) (515); `startInstall`
  launches there, `factory()` and `install(token)` run off-main (642-643; the inner
  `withContext(ioDispatcher)` is a redundant same-dispatcher hop — harmless).
- `RootfsDetector` blocking I/O is always dispatched: `refreshRootfs` wraps `detect` in
  `withContext(ioDispatcher)` (560-562), called from `refreshRootfsAsync` (host IO scope) or the
  `LaunchedEffect` (suspends, work on IO). Constructor does no disk walk (523 loads SharedPreferences
  only — the documented cheap map read; nit: first `getString` may briefly touch disk on main during
  `by lazy` init in `onCreate`, acceptable and pre-existing).
- Engine callbacks arrive on the installer thread; `StateFlow` publication is thread-safe and the
  speed/provisioning bookkeeping is lock-guarded (590-609). `GuestSessionManager` likewise dispatches
  every launcher call on its IO dispatcher (134, 212-215) — *when it is eventually constructed* (F1).

### 4.3 Double-install guard — sound for one host instance, bypassable across instances ⚠️

- Host layer (the real guard): check-and-set inside `synchronized(installLock)` (630-634), cleared
  in `finally` (654-659) *after* `install()` returns — note `Ready` is emitted (404) before return,
  so during that brief window `rootfsInstalled == true` already short-circuits re-clicks (685).
  `retryInstall() = startInstall()` (665) inherits the same guard; double-tap Retry is a silent no-op.
- Installer layer: `running.compareAndSet` (300-302) — but the factory mints a new instance per
  attempt, so it only guards repeat calls on one instance. It provides **no** cross-instance
  exclusion; the config-change orphan (F3) is exactly the hole.
- Shell layer: none. `onInstallOrOpenClick` checks installed-ness only (684-687); the Start button
  stays enabled during install; safety relies entirely on discarding `false` (F4).

---

## 5. Dead / unused integrated classes (grep evidence)

Method: searched `app/src/main` (and `app/src/test`) for each symbol; "dead" = no production caller
outside its defining file (internal cross-references within the dead cluster don't count as live).

| Symbol | Defining file | Production usages outside defining file |
|---|---|---|
| `ProvisionRunner` (`runAll` both overloads) | `provision/ProvisionRunner.kt:152` | **None.** Only self-references. This is F1's missing call. |
| `ProvisionPlan` / `ProvisionPlanConfig` / `FailureTolerance` | `provision/ProvisionPlan.kt` | Only `ProvisionRunner` (dead cluster). No caller in host/installer/session. |
| `ProvisionExecutor`, `ManagerProvisionExecutor`, `ProvisionExecution` | `provision/ProvisionExecutor.kt` | Only `ProvisionRunner` (334) — dead cluster. |
| `GuestSessionManager.runProvisioningCommands` | `session/GuestSessionManager.kt:200` | Only `ManagerProvisionExecutor` (`ProvisionExecutor.kt:154`) — dead transitively. |
| `GuestSessionManager` (class), `startShell/startProgram/stop` | `session/GuestSessionManager.kt:72,107,114,152` | **Never constructed** in `app/src/main`; `SessionServiceBridge` references the type only (attach/state), and nothing constructs it there either. No test references in `app/src/test`. |
| `NativeGuestLauncher` (+ `GuestPipe*` in `PipeStreams.kt`) | `session/adapter/NativeGuestLauncher.kt:63` | **Never constructed** in `app/src/main`. |
| `GuestEnv` | `session/GuestEnv.kt:27` | **Never constructed** in `app/src/main` (KDoc references only). |
| `InstallResult.provisionReport` | `installer/RootfsInstaller.kt:204,400` | Written, **never read** in production (F1). |
| `RootfsInstaller.pruneOldGenerations` | `installer/RootfsInstaller.kt:449` | No production caller (F6). |
| `RootfsInstaller.currentGeneration/currentRootfsDir/listGenerations/deleteGeneration` | 422, 435, 438, 466 | No production caller outside the installer itself (`listGenerations` used internally at 1059; prune uses the rest internally). The startup heal in P1 will need `currentRootfsDir()`. |
| `Provisioner.plannedSteps()` | `installer/Provisioner.kt:146` | **Zero callers anywhere in `app/src`** (definition only). |
| `ArchBoxHost.isInstalling` | `host/ArchBoxHost.kt:543` | **Zero callers** (shell uses `installerState.isActive`). Candidate for F4/P3. |

Not dead (for contrast): `RootfsInstaller.install`, `Provisioner.apply` (file steps), `InstallerConfig`,
`RootfsDetector`, `InstallerUiStateMapper`, `SimpleCancellationToken` all have live production paths
per §1. Note `app/src/test` contains no references to the provision/session cluster either — the
m2 staging tests live outside `app/` (`modules/m2-tests-installer/…InstallerPinTest.kt` covers the pin).

---

## 6. Recommended patches (spec only — not applied)

### P1 (fixes F1+F2+F7) — Run guest provisioning inside `install()`, before the marker flip; heal legacy installs at startup

Minimal shape = m1 README "Flow B" (lines 152-181), with this audit's additions (stdin-close,
token-aware executor, env equality, legacy heal). Three small diffs:

**P1a. `installer/RootfsInstaller.kt`** — add a blocking hook param next to `provisioner` (257) and
invoke it after file provisioning, before the existing `throwIfCancelled()`/meta/marker block (373):

```kotlin
private val guestProvisioningHook: ((rootfsDir: File, report: ProvisionReport?) -> Unit)? = null
// after provisioner.apply(...) block (line 371), before line 373:
cancellationToken.throwIfCancelled()
emit(InstallerState.Provisioning("guest-commands"))   // UI step Active during real execution (F7)
guestProvisioningHook?.invoke(allocatedDir, provisionReport)
```
Throwing `ProvisioningException` from the hook reuses the existing failure path (406-415): partial
generation deleted, previous generation stays `current`, `Failed` emitted. Nothing after line 388
may be the hook site.

**P1b. `host/MainActivityHost.kt` (`createArchBoxHost`)** — supply the hook in the factory (149-155).
Env must be *identical* between plan and manager (`ProvisionExecutor.kt:124-130`); launcher must set
`closeStdinOnExec = true` or stdin-reading guest commands block forever in `waitFor`
(`NativeGuestLauncher.kt:73-81`); reuse the canonical runtime dir
(`GuestDesktopStarter.runtimeDir`, `<filesDir>/.wayland-rt`):

```kotlin
guestProvisioningHook = tokenAwareHook@{ rootfsDir, report ->   // runs on installer IO thread
    val env = GuestEnv(rootfsDir, GuestDesktopStarter.runtimeDir(appContext.filesDir)).build()
    val launcher = NativeGuestLauncher(rootfs = rootfsDir, closeStdinOnExec = true)
    val manager = GuestSessionManager(launcher, { env })
    val plan = report?.let { ProvisionPlan.build(it, rootfsDir, env) }
        ?: ProvisionPlan.build(Provisioner().guestCommands(), rootfsDir, env)
    val result = runBlocking {
        ProvisionRunner.runAll(plan, ManagerProvisionExecutor(manager), log = { Log.i("provision", it) })
    }
    if (result is ProvisionResult.Failure)
        throw ProvisioningException("guest provisioning failed at ${result.command.id}: exit=${result.exitCode} ${result.error ?: ""}")
}
```
Token-awareness (F5 honesty): wrap the executor so each `run()` first calls
`token.throwIfCancelled()` (hook needs the token — pass it via a var set from `install(...)`'s
parameter, or extend the hook signature to `(File, ProvisionReport?)` → `(File, ProvisionReport?, CancellationToken)`).
In-flight `waitFor` still cannot be killed via the manager adapter — document, don't pretend; the
capturing executor (`ProvisionExecutor.kt:47-52`) is the later upgrade with zero runner changes.
On success, also write the sidecar `gen-<N>.guest-provisioned` (atomically, beside the generation —
shape in m1 README lines 129-136) so P1c can distinguish healed generations.

**P1c. Startup heal for rootfses installed by the current (broken) build** — required, because Flow B
never re-runs for an already-flipped marker (F2c). In `ArchBoxHost.refreshRootfs()` (558-570) or
`MainActivityHost`'s `LaunchedEffect` (92-94): after detection, if installed and
`File(archrootDir, "gen-<g>.guest-provisioned")` is missing, run the same plan as P1b on IO
(idempotent per `ProvisionRunner.kt:144-150` + tolerances: useradd exit 9 tolerated,
keyring re-init tolerated) and write the sidecar on `Success`; on `Failure`, surface it via
`_installerState = Failed(ProvisioningException(...))` with Retry re-running the heal (not a full
reinstall). Until the heal passes, gate session start (today: terminal placeholder) on the sidecar —
i.e. treat `rootfsInstalled` for the *session* gate as marker ∧ sidecar; the Start-screen label may
keep using marker-only if product prefers, but the Linux tab must not open a session pre-heal.

Fallback if the installer must not change yet: m1 README "Flow A" (lines 75-150) — run the plan in
`ArchBoxHost.startInstall` after `install()` returns, gate on the sidecar in `refreshRootfs`/detector,
suppress the premature `rootfsInstalled=true` flip at `ArchBoxHost.kt:612-614` until success. Strictly
more host-side state handling than Flow B; not recommended over P1a-c.

### P2 (fixes F3) — Retain the host

Move `createArchBoxHost` ownership from `MainActivity`'s `by lazy` (16) to an `AndroidViewModel`
(or Application-scoped holder) that survives config changes; `onDestroy` closes only when
`isFinishing && !isChangingConfigurations`. No other host changes needed — this also makes the
documented close-contract (`ArchBoxHost.kt:498-500`) actually satisfiable.

### P3 (fixes F4) — Thread the start result; navigate conditionally

Change the callback type `() -> Unit` → `() -> Boolean` in `shell/ArchBoxApp.kt` (80) and
`host/MainActivityHost.kt` (73); default wrapper returns `host.onInstallOrOpenClick()`;
`ArchBoxApp.kt:152-155` becomes: call first, `selectTab(Linux)` only if result or
`startState.rootfsInstalled`. Optionally disable the Start button while `host.isInstalling`
(promotes the dead `isInstalling` property, §5, to use).

### P4 (mitigates F5) — Retain and cancel the install Job

In `ArchBoxHost`: store `installJob = scope.launch { try { … } catch (e: CancellationException) { …; throw e } … }`
(640; rethrow after mapping so scope cancellation isn't swallowed); `cancelInstall()` cancels token
**and** `installJob`. Documented residual latency: one blocking read (≤60 s socket timeout) or the
current guest `waitFor` — acceptable, but say so in the KDoc replacing the current unconditional
"cooperative cancel" claim (667-671).

### P5 (fixes F6) — Prune after validated success

After P1's guest success (inside the hook post-`Success`, or in `startInstall`'s `withContext`
block right after `install(token)` returns at 643, same installer instance):
`installer.pruneOldGenerations(keepNewest = 1)` on the IO dispatcher. `pruneOldGenerations` already
retains current + newest (449-463), so this is safe exactly at that point and unsafe before it.

### P6 (fixes F8, F9; small) — Docs + single-source required paths

- Replace `MainActivityHost.kt:131-135` KDoc: defaults are the pinned v4.34.2 asset + SHA-256 + size
  (`RootfsInstaller.kt:30-38`); unpinned custom configs still fail closed (810-816).
- Pass `installerConfig.requiredRootfsPaths` into `ArchBoxHost`/`RootfsDetector` from
  `createArchBoxHost` instead of the hardcoded copy at `ArchBoxHost.kt:168` (or `require` equality).

### P7 (cleanup, after P1 lands) — Remove or use the dead surface in §5

With P1, `provision/*`, `GuestSessionManager`, `NativeGuestLauncher`, `GuestEnv` become live — do
not delete. Remaining dead after P1: `Provisioner.plannedSteps()` (delete or use for UI labels),
`ArchBoxHost.isInstalling` (use per P3 or delete). Re-grep before/after; expect the provision cluster
to flip from "dead" to "single caller in `createArchBoxHost`/heal".

### Suggested order & verification (no gradle run in this audit)

P1 → P2 → P5 (correctness/disk), then P3/P4 (UX/cancel), then P6/P7. Verify on device: fresh install
ends with keyring populated (`pacman-key --populate` exit 0 in log), user `archbox` exists, sidecar
present; kill app after flip pre-heal on a legacy rootfs → relaunch heals idempotently; rotate during
download → single install continues, no second `.part` writer; cancel during download → Failed
"Installation cancelled." within one read-timeout; reinstall → old generation pruned.
