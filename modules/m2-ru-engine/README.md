# M2 RU Engine — localized engine messages (installer / session / terminal / provision / host)

Staging only. Nothing here is copied into `app/` yet, and no Gradle build was
run for this module. Every `.kt` file under `java/` is a **copy of the
integrated file with only the localization changes applied** (see MANIFEST.md
for the staging → target map). `res/` files are **append-ready**: merge their
entries into the existing `app/src/main/res/values/strings.xml` /
`values-ru/strings.xml` (the app's current `values/strings.xml` contains only
`app_name` — do not replace the file). R namespace is `com.archbox.app`
(verified in `app/build.gradle.kts`), so imports are `com.archbox.app.R`.

## The one approach (all layers)

Every user-presentable engine message gets a stable key, an **EN fallback
string that is byte-identical to the historical hardcoded text**, and (where
the owning layer allows it) a structured carrier so the UI boundary can
resolve RU instead of EN. Logs, `log:` callbacks, and JVM unit tests keep
seeing EN exactly as before. Resolution happens **once, at the Android
boundary** — never inside the pure engine.

| Layer | Mechanism | Carrier |
|---|---|---|
| `installer` (pure Kotlin — **no `android.*` imports**, kept that way) | `MessageKey` enum + EN/RU template maps in new `installer/EngineMessages.kt` | `InstallerException(messageKey, messageArgs)`; warning lists get a parallel `warningMessages: List<EngineMessage>` next to the unchanged EN `warnings: List<String>` |
| `provision` (pure Kotlin today, no `android.*`) | Same `MessageKey`/`EngineMessages` (imported from `installer`) | `ProvisionExecution` / `CommandOutcome` / `ProvisionResult.Failure` gain `errorKey`/`errorArgs` (+ `errorFor(isRussian)`); `ProvisionPlan` gains parallel `warningMessages` |
| `session`, `terminal`, `host` (Android-aware) | `@StringRes Int` + format args, resolved with `Resources.getString(res, *args)`; `stringResource(...)` in Compose | `SessionState.Failed(messageRes, messageArgs)`, `ProvisioningResult(errorRes, errorArgs)`, `GuestExecException(messageRes, messageArgs)`, `AndroidLinkResult.Failed(errorRes, errorArgs)`, new `GuestSessionAlreadyRunningException` / `TermSessionLaunchException` (both `IllegalStateException` subtypes, EN message unchanged) |
| `host` mapper bridge | `InstallerUiStateMapper.map(...)` gains optional `resolveError` / `provisioningLabelFor` lambdas (default `null` = historical EN behavior byte-for-byte); `ArchBoxHost` passes resource-backed resolvers when built with a `Context` (`createArchBoxHost` wires the application context) | `MessageKey` → `R.string.engine_*` table `engineStringResFor()` in `ArchBoxHost.kt` (installer-exception keys only) |

Why two carriers (key+args vs `@StringRes`+args)? The split follows the
existing package purity, not preference: `installer`/`provision` must stay
off-device testable with zero Android types, so they key messages; the
Android layers use resource ids directly. The host table is the single
bridge for installer exceptions reaching the UI.

### Sync rule (three copies, one source of truth per key)

For each of the 40 `MessageKey`s, these must agree (same text, same
positional placeholders `%1$s`/`%2$d`…):

1. `EngineMessages` EN template (builds the exception EN fallback),
2. `EngineMessages` RU template (pure-Kotlin RU resolution),
3. `res/values/strings.xml` `engine_*` EN + `res/values-ru/strings.xml` RU
   (what the Android UI actually resolves via the host table / future shell
   mapping).

Session/terminal/host-only keys (45 more `engine_*` strings with no
`MessageKey`) live only in the two XML files. Adding a message: add the key
in all applicable copies, keep EN identical to any pre-existing literal, and
re-run the parity check described under Verification.

Placeholders are positional everywhere so RU word order can differ. Use `%s`
(not `%d`) for nullable args (a `%d` with null throws in `String.format`);
escape apostrophes as `\'` in XML.

## What was localized (85 `engine_*` strings)

- **Installer exceptions** — full `InstallerException` hierarchy
  (unpinned checksum, space, checksum/size mismatch, download HTTP/resume/
  incomplete errors, hash/archive missing, all tar-slip/extraction errors,
  rootfs-incomplete, write-no-parent, provisioning step/rootfs-missing):
  32 keys, via `MessageKey` + host `R.string` table (end-to-end in the
  installer error card).
- **Provisioner warnings** — pacman.conf not-regular/missing, hwdb hook
  not-found/none-masked (4 keys), carried as `warningMessages` on
  `ProvisionReport` → `ProvisionPlan`. EN `warnings` unchanged (runner log).
- **Provision plan/runner structured errors** — ARCHBOX_ROOT override,
  workingDirectory-escapes warnings; executor-timeout and manager-no-result
  `error` fields (keyed end-to-end `ProvisionExecution → CommandOutcome →
  ProvisionResult.Failure.errorFor(...)`).
- **GuestSessionManager** — `SessionState.Failed` invalid-pid / stop-failed /
  still-alive-after-SIGKILL, already-running exception, `ProvisioningResult`
  empty-command; `GuestExecException` exec-failed errno + pre-exec failure
  propagate their res/args into both.
- **Terminal** — exit banner (`Shell exited (code N)`), no-session /
  starting-shell hints, TalkBack clear-action label, 12 extra-key TalkBack
  descriptions (key legends Esc/Ctrl/… stay literal — universal key caps),
  PTY-create/exec launch exceptions.
- **Foreground service + bridge** — notification channel name/description,
  notification title/text (both `GuestForegroundService` and the controller's
  mirrored notification), and every bridge status line
  (provisioning/running/stopping/session-failed/guest-running).
- **Host** — `Installation cancelled.`, the six `Provision rootfs: …` step
  labels, and (via the table above) every installer-exception message.

## Intentional behavior changes (only these)

1. `SessionServiceBridge`: the default provisioning detail was a hardcoded
   **Russian** string shown to every locale. It is now
   `R.string.engine_bridge_provisioning` (EN `installing rootfs…`, RU
   `установка rootfs…` — the original text). API: `detail: String` →
   `detail: String? = null` on `provisioningStarted`/`withProvisioning`
   (explicit-string callers unaffected; default callers now get the
   localized default resolved at render time).
2. New exception subtypes `GuestSessionAlreadyRunningException` and
   `TermSessionLaunchException` replace two bare `IllegalStateException`
   throws; both are `IllegalStateException`s with identical EN messages, so
   existing catches keep working.
3. Notification channel name/description resolve at channel creation; for
   existing installs Android keeps the originally created (English) channel
   name until the channel is recreated — expected platform behavior.

## Verification done in staging (no Gradle, per instructions)

- Python parity check over the staging tree: XML well-formed; EN/RU key sets
  equal (85 keys, matching positional placeholders); all 40 `EngineMessages`
  templates equal their XML EN/RU twins; every template (placeholders
  normalized) equals the original hardcoded EN literal extracted from the
  integrated sources; every `R.string.*` reference exists in XML; every
  `MessageKey` used is defined and all 40 are used; no `android.*` import in
  `installer/`; EN fallback literals still present where kept by design.
- Remaining hardcoded strings were grepped and classified (see MANIFEST.md
  exclusions) — none of the in-scope user-presentable categories remain
  unkeyed in the patched files.
- Not done (integrator): compile + unit tests + on-device RU/EN pass
  (checklist in MANIFEST.md). `kotlinc` is not on this machine's PATH.

## Integrator checklist

1. Copy each `java/com/archbox/…` file over its target (MANIFEST.md map);
   `EngineMessages.kt` is new. Append `res/values` + `res/values-ru` entries
   into the app's existing `strings.xml` files (create `values-ru/`).
2. No `build.gradle.kts` change expected: `androidx.annotation.StringRes`
   rides along with core-ktx (verify at compile; it is the only new
   compile-time reference besides `com.archbox.app.R` itself).
3. Build + run existing unit tests (EN fallback guarantees are the point —
   any test failure here is a regression in this change).
4. Device/emulator pass in EN and RU: installer error card (e.g. unpinned
   checksum), provisioning step labels, terminal exit banner, FGS
   notification texts, session bridge status lines.
