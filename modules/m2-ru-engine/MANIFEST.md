# M2 RU Engine — MANIFEST (staging → target, scope, exclusions)

Staging root: `E:\linux arm\modules\m2-ru-engine\`
Target root: `E:\linux arm\app\src\main\` (`java/com/archbox/…`, `res/…`).
Nothing was written outside the staging root; no Gradle was run.

## Files

| Staging file | Target (copy over / merge) | Change |
|---|---|---|
| `java/com/archbox/installer/EngineMessages.kt` | `java/com/archbox/installer/EngineMessages.kt` (**new**) | `MessageKey` enum (40 keys) + EN/RU template maps + `EngineMessage`, `EngineMessages` formatter. Pure Kotlin, no Android imports. |
| `java/com/archbox/installer/InstallerState.kt` | same path | `InstallerException` gains `messageKey`/`messageArgs` + `messageFor(isRussian)`; typed exceptions (unpinned/space/checksum/size) build EN via `EngineMessages.en`; `Failed` gains `messageKey`/`messageArgs`/`localizedMessage()`; `writeTextAtomically` keyed. Generic subclass constructors gain defaulted key params (source-compatible). |
| `java/com/archbox/installer/RootfsInstaller.kt` | same path | All 21 user-presentable throw sites keyed (download/extract/tar/verify); EN text unchanged via `EngineMessages.en(...)`. |
| `java/com/archbox/installer/Provisioner.kt` | same path | `ProvisionReport.warningMessages` added (EN `warnings` derived from it); 4 warnings + 2 exceptions keyed. |
| `java/com/archbox/session/GuestSessionManager.kt` | same path | `SessionState.Failed(messageRes, messageArgs)`, `ProvisioningResult(errorRes, errorArgs)`; new `GuestSessionAlreadyRunningException`; `GuestExecException` res propagation. Imports `androidx.annotation.StringRes`, `com.archbox.app.R`. |
| `java/com/archbox/session/adapter/NativeGuestLauncher.kt` | same path | `GuestExecException(messageRes, messageArgs)`; both throw sites keyed. |
| `java/com/archbox/session/AndroidStorageLinks.kt` | same path | `AndroidLinkResult.Failed(errorRes, errorArgs)`; guest-home-create failure keyed. |
| `java/com/archbox/session/GuestForegroundService.kt` | same path | Channel name/description + notification title/text via `getString(R.string.engine_fgs_*)`. |
| `java/com/archbox/session/service/SessionServiceBridge.kt` | same path | All status texts via `ctx.getString(R.string.engine_bridge_*)`; default detail param `String? = null` (see README intentional change #1). |
| `java/com/archbox/session/service/GuestServiceController.kt` | same path | Mirrored notification title via `R.string.engine_fgs_title`. |
| `java/com/archbox/terminal/TermSession.kt` | same path | New `TermSessionLaunchException` (ISE subtype) for PTY-create/exec failures, `@StringRes`-carrying. |
| `java/com/archbox/terminal/TerminalView.kt` | same path | 12 extra-key TalkBack descriptions via `stringResource`; key legends stay literal. |
| `java/com/archbox/terminal/host/TerminalHost.kt` | same path | No-session / shell-exited / starting texts + TalkBack clear label via `stringResource`. |
| `java/com/archbox/provision/ProvisionPlan.kt` | same path | `warningMessages` parallel list (incl. ARCHBOX_ROOT-override + workingDirectory-escape warnings, keyed in this package via installer `MessageKey`). |
| `java/com/archbox/provision/ProvisionExecutor.kt` | same path | `ProvisionExecution.errorKey/errorArgs` + `errorFor()`; manager no-result error keyed. |
| `java/com/archbox/provision/ProvisionRunner.kt` | same path | `CommandOutcome.errorKey/errorArgs`; `ProvisionResult.Failure.errorKey/errorArgs/errorFor()` (computed, no constructor change); executor-timeout error keyed. |
| `java/com/archbox/host/ArchBoxHost.kt` | same path | Mapper gains optional `resolveError`/`provisioningLabelFor` (EN fallback unchanged when null); `ArchBoxHost(errorContext = null)` constructor param; `MessageKey`→`R.string` table + resolvers at file end. |
| `java/com/archbox/host/MainActivityHost.kt` | same path | `createArchBoxHost` passes `errorContext = appContext` (one line). |
| `res/values/strings.xml` | `res/values/strings.xml` (**merge/append**, keep `app_name`) | 85 `engine_*` EN strings. |
| `res/values-ru/strings.xml` | `res/values-ru/strings.xml` (new dir) | 85 RU twins, identical placeholders. |
| `README.md` | — (staging doc) | Design + sync rule + integrator checklist. |
| `MANIFEST.md` | — (this file) | Map + exclusions. |

Untouched integrated files in scope (read, no user-presentable strings):
`session/GuestEnv.kt`, `session/adapter/PipeStreams.kt`,
`terminal/NativePty.kt`, `terminal/GuestPtyLauncher.kt`,
`terminal/host/TerminalSessionFactory.kt`, all of `audio/…` (see exclusions).

## Key inventory

- 40 `MessageKey`s (`installer/EngineMessages.kt`) ↔ 40 `engine_*` XML pairs
  (installer exceptions 32 incl. `engine_provision_step_failed`, provisioner
  warnings 4, provision plan/runner 4). Parity verified mechanically.
- 45 additional `engine_*` XML pairs with no `MessageKey`: session 8,
  terminal 18, FGS/bridge 11, host 8 (incl. `engine_install_cancelled` and
  the 7 provision step labels). Total 85 keys × EN/RU.
- 8 provision keys (`engine_provision_{pacman_conf_not_regular,
  pacman_conf_missing,hwdb_not_found,hwdb_none_masked,
  archbox_root_overridden,workdir_escapes,executor_timeout,no_result}`) ship
  in XML + `EngineMessages` but have no `R.string` reference yet: their
  structured carriers (`warningMessages`, `errorFor(isRussian)`) resolve
  them in pure Kotlin, and the host table deliberately returns null for them
  (provision results don't reach `InstallerUiStateMapper`). Shell-side
  mapping to `R.string` is a follow-up (shell package is out of this module's
  scope); until then a shell consumer should map `MessageKey` → res with its
  own table or call `errorFor(EngineMessages.isRussian())`.

## Scope exclusions (stay EN, by design)

1. **Log-only strings** — all `Log.w/e/d` calls (audio wiring, FGS
   controller/bridge diagnostics, `NativeGuestLauncher` logger sink,
   `AudioSessionGlue`, `FifoPumpDesign`, `DebugTestTone`), the
   `ProvisionRunner` `log:` callback lines, and `GuestServiceController`
   `StartResult.Blocked/Failed.reason` (only ever logged). Diagnostics stay
   English for logcat/grep stability.
2. **Programmer-error messages** — `require(...)` contract messages
   (config validation in `InstallerConfig`, `ProvisionerConfig`,
   `GuestCommand`, `GuestArgvBuilder`, `NativeGuestLauncher` init/exec
   preconditions, GSM grace-ms requires, `ProvisionRunner.runAll` rootfs
   require) and the concurrent-install guard
   `IllegalStateException("RootfsInstaller.install() is already running")`:
   caller bugs, unreachable through the host's own guards. They would still
   surface verbatim (EN) via the host's pass-through fallback if they ever
   escaped — accepted, documented here.
3. **Pass-through nested causes** — exception messages built from an
   underlying `Throwable.message` (`${e.message}` slots) stay EN inside the
   localized template (the slot text itself is the cause's EN message);
   `NativeGuestLauncher.waitFor` `IllegalStateException`s and
   `PipeStreams`' pipe invariant `IOException` likewise remain EN (they
   surface only as nested cause text, e.g. inside `engine_session_stop_failed`
   slot 2). The GSM invalid-pid *thrown* `IllegalStateException` stays EN;
   the recorded `SessionState.Failed` (what the UI shows) is localized.
4. **Cancellation token text** — `CancellationException("Rootfs installation
   cancelled")` (kotlinx type, cannot carry a key) stays EN in the
   exception; localization happens at the host boundary
   (`engine_install_cancelled`, EN `Installation cancelled.` — the mapper's
   historical UI text). Log/test-visible EN unchanged.
5. **Not-yet-user-facing metadata** — `ProvisionStep.description`,
   `GuestCommand.description`, `ProvisionReport.appliedSteps`
   (human-readable, but no integrated UI consumer today: the installer emits
   step *names*, which the host labels locally; guest-command descriptions
   reach only the provision log), `FailureTolerance.note` (provision log
   only; UI keys off the structured `tolerated` flag), mirror country labels
   and guest-file contents (pacman.conf comments, mirrorlist headers,
   sudoers content — file formats, not UI).
6. **Identifiers/formats** — `gen-<n>` version strings (`RootfsDetector`),
   step-name constants (`STEP_*`, descriptor ids), extra-key legends
   (Esc/Ctrl/Tab/…), thread names, log tags.
7. **Audio package** — read in full; it contains no user-presentable strings.
   `AudioBridge.StartResult.detail` is diagnostic text consumed only by
   `Log.w` in `AudioSessionGlue`; localizing it without a UI consumer would
   strand keys. Revisit if a settings/details UI surfaces it.
8. **Shell package** (`com.archbox.shell.*`) — out of scope for this module
   (separate staging module). Note its `TerminalScreen` duplicates the
   `Clear terminal` TalkBack label localized here as
   `engine_terminal_clear` — shell module should adopt the same key.
9. **Guest-generated text** — guest stdout/stderr, pacman/gpg output:
   never localized (and substrate matching like `toleratedStderrSubstrings`
   must stay EN).

## Compatibility notes for the integrator

- All new constructor parameters are appended with defaults; all existing
  in-app construction sites are inside the patched files. `ProvisionPlan`
  and `ProvisionResult.Failure` constructors are unchanged (Failure gains
  computed properties only).
- `SessionServiceBridge.provisioningStarted/withProvisioning` detail param
  widened `String → String?` (default null): explicit-string callers
  unaffected.
- `ManagerProvisionExecutor` forwards the EN `error` string only; a manager
  `errorRes` is not propagated into the provision layer (pure-Kotlin
  boundary). Follow-up if provisioning-failure UI needs it end-to-end.
- Compile risk to check first: `androidx.annotation.StringRes` availability
  (expected via core-ktx) and `com.archbox.app.R` imports from subpackages.

## Post-merge checklist (integrator, not run here — no Gradle in staging)

- [ ] Build passes; existing unit tests pass unchanged (EN fallback parity).
- [ ] `values/` + `values-ru/` key/placeholder parity (script logic in this
      module's verification; re-run after any string edit).
- [ ] On device, EN + RU: installer failure card (unpinned checksum),
      provisioning step labels, terminal exit banner, FGS notification +
      channel name (fresh install), bridge status lines, TalkBack labels.
- [ ] JVM test for `EngineMessages.format` EN/RU + `InstallerException.messageFor`
      (pure Kotlin — cheap to add in the app test source set).
