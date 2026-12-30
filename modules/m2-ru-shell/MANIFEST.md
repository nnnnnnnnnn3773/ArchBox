# MANIFEST — m2-ru-shell staging → app targets

Full Russian localization of the integrated shell screens
(`Start` / `Linux` / `Desktop` / `Settings` tabs, StartScreen cards,
InstallerScreen phases/steps/errors, TerminalScreen chrome, DesktopScreen
toolbar, Settings labels/notes). Staging only: nothing under `app/` was
modified and no Gradle build was run while producing this module.

- Resource keys: **94 `shell_*` keys**, identical key sets in
  `res/values/strings.xml` (EN canonical) and `res/values-ru/strings.xml`
- Kotlin staging copies: **7 files** under `src/main/java/com/archbox/shell/`
  (6 patched with `stringResource(R.string.shell_...)`, 1 comment-only —
  see below). Public APIs, signatures, defaults and logic are preserved.
- `R` import used everywhere: `import com.archbox.app.R`
  (matches `namespace = "com.archbox.app"` in `app/build.gradle.kts`),
  plus `import androidx.compose.ui.res.stringResource`.

## Staging file → target app path

| Staging file (in `modules/m2-ru-shell/`) | Target app path / action |
|---|---|
| `res/values/strings.xml` | **Merge** the 94 `shell_*` entries into `app/src/main/res/values/strings.xml` (keep the existing `app_name` entry; do not overwrite the file) |
| `res/values-ru/strings.xml` | **Create/merge** as `app/src/main/res/values-ru/strings.xml` |
| `src/main/java/com/archbox/shell/ArchBoxApp.kt` | Replaces `app/src/main/java/com/archbox/shell/ArchBoxApp.kt` (nav tab labels) |
| `src/main/java/com/archbox/shell/StartScreen.kt` | Replaces `app/src/main/java/com/archbox/shell/StartScreen.kt` |
| `src/main/java/com/archbox/shell/InstallerScreen.kt` | Replaces `app/src/main/java/com/archbox/shell/InstallerScreen.kt` |
| `src/main/java/com/archbox/shell/DesktopScreen.kt` | Replaces `app/src/main/java/com/archbox/shell/DesktopScreen.kt` |
| `src/main/java/com/archbox/shell/TerminalScreen.kt` | Replaces `app/src/main/java/com/archbox/shell/TerminalScreen.kt` |
| `src/main/java/com/archbox/shell/SettingsScreen.kt` | Replaces `app/src/main/java/com/archbox/shell/SettingsScreen.kt` |
| `src/main/java/com/archbox/shell/ShellUiState.kt` | Replaces `app/src/main/java/com/archbox/shell/ShellUiState.kt` — **comment only, logic/signatures/defaults byte-identical** (explains display-site localization; safe to copy or skip) |
| `MANIFEST.md` (this file) | Module documentation only — not copied into `app/` |
| `TRANSLATION-NOTES.md` | Module documentation only — not copied into `app/` |

## Intentionally NOT staged (no user-visible strings)

These were read and contain no hardcoded user-visible text — labels are
passed in by callers, so they need no string resources and are left
untouched in `app/`:

| App file (unchanged) | Reason |
|---|---|
| `app/src/main/java/com/archbox/shell/theme/ArchBoxTheme.kt` | Colors/typography/shapes only; no strings |
| `app/src/main/java/com/archbox/shell/theme/Glass.kt` | Generic components take `text`/`label` params; only internal animation label `"segmentFill"` (not user-visible) |
| `app/src/main/java/com/archbox/shell/theme/GlassNavBar.kt` | Takes `GlassNavItem.label` params (now localized in `ArchBoxApp.kt`); only internal animation label `"navIndicator"` |

## How the patching works (no API/logic changes)

- Direct `Text`/`contentDescription`/button/row literals → `stringResource(...)`
  at the same call sites. Private helpers (`headlineFor`, `subtitleFor`,
  `phaseLabel`, edition/GPU descriptions) became `@Composable` and return
  resources; segmented-control labels are precomputed localized maps in the
  composable body (the `GlassSegmentedControl` API is unchanged).
- Format strings became resources with placeholders preserved:
  `shell_start_android_version` (`%1$s (API %2$d)`),
  `shell_installer_percent_format` (`%1$d%%`),
  `shell_installer_downloaded_of_format` (`%1$s of %2$s` / `%1$s из %2$s`).
- Strings that live in the **non-Composable state layer**
  (`ShellUiState.kt` defaults, `DesktopScreen`/`TerminalScreen` `String`
  default parameters) cannot call `stringResource` without changing public
  APIs, so they are localized at the **composable display sites** by matching
  the known EN default and substituting the resource; host-supplied custom
  values pass through unchanged. Covered cases:
  `StartUiState` "Unknown device"/"Unknown" fallbacks and
  `primaryActionLabel` ("Open Linux"/"Install Linux" — patched `StartScreen`
  branches on `rootfsInstalled` instead; the property itself is retained for
  host compatibility), default installer step labels
  ("Download rootfs" / "Verify checksum" / "Extract rootfs"),
  `SettingsUiState.languageLabel` EN default, and the `Desktop`/`TerminalScreen`
  default titles/subtitles. The remaining EN literals in the staging `.kt`
  files are exactly these match keys, `@Preview` names/fixtures, internal
  animation labels, and unit/format symbols — see `TRANSLATION-NOTES.md`.
- `ShellUiState.kt` logic is unchanged (comment header only) because the host
  app (`ArchBoxHost`) uses `defaultInstallerStepsFor`, `SettingsUiState()`,
  etc. with the current signatures.

## Integrator steps

1. Merge `res/values/strings.xml` `shell_*` entries into
   `app/src/main/res/values/strings.xml`; add `res/values-ru/strings.xml`.
2. Copy the 7 staging `.kt` files over their `app/` counterparts listed above.
3. Build and smoke-test (not run during staging): EN and RU locales —
   all 4 tabs, Start cards + primary button (installed/not-installed),
   installer phases incl. error card and steps, terminal clear button,
   desktop toolbar, settings segmented controls. Visually check the longer
   RU labels flagged in `TRANSLATION-NOTES.md` («Рабочий стол» tab,
   «Полный экран» toolbar button, «Облегчённая» segment).

## Verification performed during staging (no Gradle)

- Both XML files parse; EN and RU contain exactly the same 94 keys, no
  duplicates, no empty values, format placeholders identical per key.
- Every `R.string.shell_*` referenced in staging Kotlin exists in both XMLs,
  and every defined key is referenced at least once.
- Staging Kotlin diffed against the originals: only the intended
  string-resource substitutions/imports/comments; brace/paren balance intact.
