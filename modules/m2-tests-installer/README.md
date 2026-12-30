# M2 — Installer pin / strip / extraction tests (staging)

JUnit 5 (Jupiter) unit tests for the pinned Arch Linux ARM aarch64 rootfs
installer (`app/src/main/java/com/archbox/installer/RootfsInstaller.kt`),
written against the integrated installer:

- `DEFAULT_ROOTFS_URL` = proot-distro **v4.34.2** asset
- `PINNED_ROOTFS_SHA256_HEX` = `dabc2382ddcb725969cf7b9e2f3b102ec862ea6e0294198a30c71e9a4b837f81`
- `PINNED_ROOTFS_SIZE_BYTES` = `163892644`
- `InstallerConfig.stripFirstComponent` defaults to `true`
- `internal fun stripFirstComponent` / `internal fun normalizeArchiveName`

These files are **staging only** — they are not compiled from here. Copy
them into the app test source set to run them (paths below).

## Files

| Staging file (`modules/m2-tests-installer/…`) | Covers |
|---|---|
| `src/test/java/com/archbox/tests/InstallerPinTest.kt` | Default URL / SHA-256 / size equal the values in `modules/m1-rootfs-pin/PINNED_ROOTFS.md` (hardcoded expectations: URL prefix + exact asset name, `[0-9a-f]{64}` shape, `163892644L`); `InstallerConfig()` defaults are pinned and non-null and construct without throwing; an explicitly unpinned config still fails closed at `install()` with `UnpinnedChecksumException` (before any network); malformed pins are rejected at construction. |
| `src/test/java/com/archbox/tests/StripFirstComponentTest.kt` | `stripFirstComponent` (`archlinux-aarch64/etc/pacman.conf` → `etc/pacman.conf`, single segment → `""`, `""` → `""`, deeper nesting untouched beyond the first component) and `normalizeArchiveName` (`./a/b` → `a/b`, `/a/` → `a`, `a//b` preserved verbatim — documented non-normalisation, `..` left for the extractor's containment check), plus the normalize→strip pipeline the extractor actually uses. |
| `src/test/java/com/archbox/tests/ExtractionIntegrationTest.kt` | Real extraction path on temp dirs: builds a tiny in-memory `.tar.xz` (commons-compress `TarArchiveOutputStream` + `XZCompressorOutputStream`) with top dir `archlinux-aarch64/etc/pacman.conf` + `archlinux-aarch64/usr/bin/bash` stub, extracts via the **public** `RootfsInstaller.extractTarXz` seam (no network, no Android runtime — construction is pure JVM), asserts stripped layout/content/entry+byte counts, the `stripFirstComponent=false` layout, and rejection of a `../` traversal entry. Not `@Disabled`: the public seam exists, so nothing is faked. |

Package for all three: `com.archbox.tests` (same as the existing
`GuestEnvTest` / `PathRewriteTest` in the app test source set).

## Integration (copy into `app/`)

Copy each staging file to the mirroring path in the app unit-test source
set (create the directory if needed — it already holds the other tests):

```
modules/m2-tests-installer/src/test/java/com/archbox/tests/InstallerPinTest.kt
  -> app/src/test/java/com/archbox/tests/InstallerPinTest.kt

modules/m2-tests-installer/src/test/java/com/archbox/tests/StripFirstComponentTest.kt
  -> app/src/test/java/com/archbox/tests/StripFirstComponentTest.kt

modules/m2-tests-installer/src/test/java/com/archbox/tests/ExtractionIntegrationTest.kt
  -> app/src/test/java/com/archbox/tests/ExtractionIntegrationTest.kt
```

**No `build.gradle.kts` change is needed.** The app module already has
everything these tests use (`app/build.gradle.kts`):

- `testImplementation(libs.junit.jupiter)` (JUnit Jupiter 5.10.2) +
  `testOptions.unitTests.all { useJUnitPlatform() }`
- `implementation(libs.commons.compress)` (1.21) and
  `implementation(libs.xz)` (1.7) — `implementation` deps are visible to
  the module's own unit tests, which is how the fixture builder can use
  commons-compress to *write* the tar.xz that production code reads.

Copying into `app/src/test/...` (same Gradle module as production) is
also what makes the `internal` functions `stripFirstComponent` /
`normalizeArchiveName` accessible — the unit-test source set is a friend
module of the app module. Keeping them in a separate module would lose
that access, so do not wire this staging directory up as its own module.

## Run

From the repo root (`E:\linux arm`), Windows:

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests "*InstallerPinTest*" --tests "*StripFirstComponentTest*" --tests "*ExtractionIntegrationTest*"
```

Or, matching the `--tests "*Installer*"` form:

```powershell
.\gradlew.bat :app:testDebugUnitTest --tests "*Installer*" --tests "*StripFirstComponent*" --tests "*Extraction*"
```

All of the above tests together with the existing suite:

```powershell
.\gradlew.bat :app:testDebugUnitTest
```

(Quote the `--tests` patterns in PowerShell so the shell does not expand
the `*` wildcards.) These tests were authored without running Gradle in
the staging step; first run is the integrator's, using the commands
above.

## Notes / caveats

- **Updating the pin:** if `DEFAULT_ROOTFS_URL` /
  `PINNED_ROOTFS_SHA256_HEX` / `PINNED_ROOTFS_SIZE_BYTES` are bumped
  (together, per `PINNED_ROOTFS.md` update procedure), update the
  `EXPECTED_*` constants in `InstallerPinTest.kt` in the same commit —
  that mismatch is exactly what the test is designed to catch.
- **No network:** `InstallerPinTest` only inspects constants/config;
  its one `install()` call uses an explicitly unpinned config, which
  `RootfsInstaller` rejects before any download. The extraction test
  calls `extractTarXz` directly and never downloads.
- **POSIX modes not asserted:** extraction applies Unix modes via NIO
  with a `File`-flags fallback on filesystems without POSIX support
  (e.g. Windows dev hosts), so the integration test asserts paths and
  contents only, not permission bits.
- **Symlink/hardlink tar entries are not in the tiny fixture** (host
  symlink creation needs privileges on some Windows setups); symlink
  preservation is exercised implicitly only if a future fixture adds a
  `bin -> usr/bin` entry on a POSIX host.
