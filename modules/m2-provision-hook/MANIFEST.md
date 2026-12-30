# MANIFEST — m2-provision-hook staging deliverables

Write scope honoured: only `E:\linux arm\modules\m2-provision-hook\` was
written. `app/` was read-only, `D:\` untouched, gradle not run.

## Files delivered

| Path (under `modules/m2-provision-hook/`) | Origin / status |
| --- | --- |
| `src/main/java/com/archbox/installer/RootfsInstaller.kt` | Byte copy of integrated `app/src/main/java/com/archbox/installer/RootfsInstaller.kt` + the 4 hunks below. Copy target: same path under `app/src/main/java/`. |
| `src/main/java/com/archbox/host/ArchBoxHostFactory.kt.txt` | Patch note/snippet for `createArchBoxHost` in `app/.../host/MainActivityHost.kt` (Flow B primary; Flow A fallback in §3). Not compiled as-is (`.txt` by design). |
| `src/test/java/com/archbox/tests/RootfsInstallerGuestHookTest.kt` | New unit-test file (FakeHook + fake HTTP). Copy target: same path under `app/src/test/java/`. Not executed in staging. |
| `README-INTEGRATION.md` | Design decision, semantics, copy-in steps, verification status. |
| `MANIFEST.md` | This file. |

## Exact diff hunks (staged RootfsInstaller.kt vs integrated original)

4 hunks, +44/−0 lines (verified with `git diff --no-index`, insertions only). Nothing else in the file differs — in particular
pinned constants (`DEFAULT_ROOTFS_URL`, `PINNED_ROOTFS_SHA256_HEX`,
`PINNED_ROOTFS_SIZE_BYTES`, `MIN_FREE_SPACE_BYTES`), `stripFirstComponent`
logic/defaults, extraction, download/verify, `InstallResult` shape, and the
`gen-N.meta` → `current` write order are untouched.

### Hunk 1 — import (seam S1)

After `import kotlin.coroutines.cancellation.CancellationException`:

```diff
+import kotlinx.coroutines.runBlocking
```

### Hunk 2 — `InstallerConfig.guestProvisioningHook` (new field, after `runProvisioning`)

```diff
     /** Run [Provisioner] file steps before switching the current generation. */
     val runProvisioning: Boolean = true,
+    /**
+     * Optional guest-provisioning hook (Flow B): invoked after the
+     * [Provisioner] file steps and before `gen-N.meta`/`current` are written.
+     * Returning false or throwing aborts the install exactly like any other
+     * failure before the marker flip — the new generation is deleted, the
+     * previous generation stays current, [InstallerState.Failed] is emitted
+     * and the failure is rethrown to the caller of [RootfsInstaller.install].
+     *
+     * The hook is `suspend` because guest provisioning
+     * (`com.archbox.provision.ProvisionRunner.runAll`) is coroutine-based;
+     * [RootfsInstaller.install] stays blocking and bridges it with
+     * `runBlocking`. Null (the default) skips the hook entirely, so existing
+     * constructions such as `RootfsInstaller(filesDir)` and the
+     * `createArchBoxHost` factory are unchanged.
+     *
+     * Keep [runProvisioning] = true when setting this: the hook receives a
+     * rootfs whose file steps have already run. The hook does NOT receive
+     * the [ProvisionReport] (that stays in [InstallResult.provisionReport]
+     * on success); rebuild descriptors via `Provisioner().guestCommands()`.
+     */
+    val guestProvisioningHook: (suspend (rootfs: File) -> Boolean)? = null,
     /**
      * Strip the single top-level directory inside the archive …
```

### Hunk 3 — class KDoc guarantee bullet

After the "`current` only ever points at a fully downloaded, verified,
extracted and provisioned generation" bullet in the `RootfsInstaller`
class doc:

```diff
+ * - When [InstallerConfig.guestProvisioningHook] is set, guest provisioning
+ *   runs inside that same window (after file provisioning, before the
+ *   marker flip): false/throw discards the new generation and keeps the
+ *   previous one current.
```

### Hunk 4 — invocation site in `install()` (seams S1+S2+S3)

Between the existing pre-hook `cancellationToken.throwIfCancelled()` and
the "Validation is complete" comment / meta write (i.e. after
`provisioner.apply(...)`, before `generationMetadataFile`/`currentMarkerFile`):

```diff
             cancellationToken.throwIfCancelled()
+
+            // Flow B guest provisioning: after Provisioner file steps, before
+            // gen-N.meta/`current` are written. install() is blocking, so the
+            // suspend hook is bridged with runBlocking. The caller's
+            // CancellationToken is not linked to that inner Job — it only
+            // gates entry (above) and exit (below). false/throw takes the
+            // same cleanup path as any other pre-flip failure: the new
+            // generation is deleted and the previous one stays current.
+            config.guestProvisioningHook?.let { hook ->
+                val guestOk = runBlocking { hook(allocatedDir) }
+                if (!guestOk) {
+                    throw ProvisioningException(
+                        "Guest provisioning hook returned false for ${allocatedDir.path}; " +
+                            "discarding generation $generation, previous generation remains current"
+                    )
+                }
+            }
+            cancellationToken.throwIfCancelled()
 
             // Validation is complete at this point. Record metadata first,
```

No deletions, no signature changes: `install(...)` remains a blocking
non-suspend `fun`, `InstallerConfig` gains one defaulted field, and
`ProvisioningException`/`cleanupFailedGeneration`/`InstallerState.Failed`
are pre-existing symbols reused as-is.

## Seam adjustments made (referenced from the test file header)

| Seam | What | Tests that depend on it |
| --- | --- | --- |
| S1 | `runBlocking { hook(allocatedDir) }` bridge + coroutines import in the installer | all hook cases |
| S2 | Post-hook `cancellationToken.throwIfCancelled()` before meta/`current` | `tokenCancelledDuringHookReturningTrueStillAbortsBeforeFlip` |
| S3 | `false` → synthesized existing `ProvisioningException` (no new exception type) via existing cleanup/`Failed` path | `hookFalseKeepsPreviousMarkerAndDeletesNewGeneration` |
| — | Hook-throw, hook-cancellation, and null-hook cases need no new seam | same-named tests |

## Compatibility check (host factory, read at staging time)

- `MainActivityHost.createArchBoxHost`: constructs
  `RootfsInstaller(filesDir, config = installerConfig, stateListener = …)`
  with `installerConfig: InstallerConfig = InstallerConfig()` — compiles
  unchanged with the new defaulted field; snippet sets the hook via
  `installerConfig.copy(guestProvisioningHook = …)`.
- `LoaderProbeActivity`: `RootfsInstaller(filesDir)` — unchanged (null hook).
- `ArchBoxHost.startInstall`: `withContext(ioDispatcher) { installer.install(token) }`
  — unchanged (install stays blocking; hook's `runBlocking` nests inside IO).

## Verification status

Text-level only (staging constraints: no gradle, `app/` untouched):
staged file re-read at each hunk, pinned-constant and strip lines confirmed
present/unchanged in the staged copy, snippet symbols checked against
integrated sources. Compile + unit-test execution are the main session's
first step after copy-in (README-INTEGRATION.md, *Verification status*).
