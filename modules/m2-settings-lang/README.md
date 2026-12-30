# m2-settings-lang — real app-language setting (System / Русский / English)

Staging module. Nothing here is integrated yet: the main session copies the
patched files into `app/` (target paths in `MANIFEST.md`), adds the string
resources (owned by m2-ru-shell), and applies the small `MainActivity`
snippet in §3. `gradle` was **not** run for this staging; compile risks are
listed in §6.

## 1. What changed vs the integrated app

| Area | Before | After |
|---|---|---|
| `SettingsUiState` | `edition`, `gpuDriver`, `screenScale`, display-only `languageLabel: String` | + `language: AppLanguage = AppLanguage.SYSTEM` (appended last, defaulted) |
| Settings → Language card | Static note: "ArchBox follows your Android system language. Translations ship with the app; there is no separate setting yet." + `state.languageLabel` text | `GlassSegmentedControl(System / Русский / English)` bound to `state.language`, writes via `state.copy(language = …)` → `onStateChange`, like Edition/GPU cards |
| Persistence | `SharedPrefsArchBoxSettingsStore` (`archbox_settings` prefs: `edition`, `gpu_driver`, `screen_scale`); language intentionally not persisted | New `SettingsLanguageStore` writes `language` = `AppLanguage.name` into the **same** prefs file; same snake_case key style, same enum-name (never ordinal) convention, unknown/missing → `SYSTEM` |
| Applying a change | n/a | `MainActivityHost` saves via the store; store listener calls `Activity.recreate()`; `MainActivity.attachBaseContext` (§3) applies the stored locale |

`languageLabel` is **kept** (source compatibility for `ArchBoxHost.sanitizeSettings`,
previews and any existing call sites) but is no longer rendered. Removing it is a
follow-up for the main session once nothing reads it.

`AppLanguage` entry names (`SYSTEM`/`RUSSIAN`/`ENGLISH`) are the persisted form —
do not rename them after release without a migration. `AppLanguage.localeTag()`
(ShellUiState) maps explicit choices to BCP-47 tags (`ru`/`en`, `null` for SYSTEM).

### `copy()` compatibility

`language` is appended **after** `languageLabel` with a default, so:

- every existing `state.copy(edition = …)` / `copy(gpuDriver = …)` / `copy(screenScale = …)` compiles and behaves unchanged (language rides along untouched);
- every named-argument `SettingsUiState(edition = …, gpuDriver = …, screenScale = …)` construction (previews, tests, host `load()`) compiles unchanged and gets `SYSTEM`;
- positional constructions with ≤4 args keep binding the same first four parameters.

Only a positional construction with a 5th argument (none exists in the integrated
code) would change meaning.

## 2. Files in this module

| Staging file | Goes to | Action |
|---|---|---|
| `ShellUiState.kt` | `app/src/main/java/com/archbox/shell/ShellUiState.kt` | replace (additive diff only) |
| `SettingsScreen.kt` | `app/src/main/java/com/archbox/shell/SettingsScreen.kt` | replace (localized to imports + Language card) |
| `SettingsLanguageStore.kt` | `app/src/main/java/com/archbox/host/SettingsLanguageStore.kt` | **new file** |
| `MainActivityHost.kt` | `app/src/main/java/com/archbox/host/MainActivityHost.kt` | replace (additive wiring only; `createArchBoxHost` unchanged) |
| this README | — | integration instructions (§3–§4) |
| `MANIFEST.md` | — | targets + merge/conflict notes vs m2-ru-shell |

## 3. Required integration steps (main session)

### 3.1 Copy the four Kotlin files (§2)

### 3.2 Add string resources — owned by m2-ru-shell, keys used here

The staged `SettingsScreen.kt` references exactly these five keys
(`R` = `com.archbox.app.R`, the app namespace). **The build will not compile
until they exist** in `res/values/strings.xml` (EN) and `res/values-ru/strings.xml`
(RU). Proposed values (m2-ru-shell may adjust wording; keys must stay):

| Key | EN (proposed) | RU (proposed) | Used for |
|---|---|---|---|
| `shell_language_section` | `Language` | `Язык` | card header |
| `shell_language_system` | `System` | `Системный` | segment label |
| `shell_language_russian` | `Русский` | `Русский` | segment label (endonym — same in both locales) |
| `shell_language_english` | `English` | `English` | segment label (endonym — same in both locales) |
| `shell_language_description` | `App language. Changing it restarts the app; “System” follows your Android language.` | `Язык приложения. При изменении приложение перезапустится; «Системный» следует языку системы Android.` | helper text under the control |

Ready-to-paste XML (appendix): see §5.

### 3.3 `MainActivity.attachBaseContext` — REQUIRED companion change

Recreation alone changes nothing visible unless the stored locale is applied
when the activity base context is created. This 4-line addition to the
integrated `app/src/main/java/com/archbox/app/MainActivity.kt` is what makes
the setting take effect (no new dependency — `androidx.appcompat` per-app
locales are not currently in `app/build.gradle.kts`):

```kotlin
import android.content.Context
import com.archbox.host.SettingsLanguageStore

// inside class MainActivity, next to onCreate:
override fun attachBaseContext(newBase: Context) {
    super.attachBaseContext(
        SettingsLanguageStore.create(newBase).localizedContext(newBase)
    )
}
```

`localizedContext()` returns the base unchanged for `SYSTEM`, else wraps it
with `ru`/`en` via `createConfigurationContext` (minSdk 26, so
`LocaleList.setLocales` is safe). If m2-ru-shell's staging also touches
`MainActivity.kt` for localization, keep exactly one `attachBaseContext`.

### 3.4 (Optional, recommended follow-up) Fold `language` into `ArchBoxHost`

Not required — the staged `MainActivityHost.kt` already overlays
`SettingsLanguageStore.load()` onto `settingsState` and saves on change.
If the main session prefers a single writer, fold the key into
`SharedPrefsArchBoxSettingsStore` in `ArchBoxHost.kt` (same file/key) and
drop the overlay in `MainActivityHost`:

```kotlin
// load():  add to the returned SettingsUiState(...)
language = prefs.getString(SettingsLanguageStore.KEY_LANGUAGE, null)
    ?.let { name -> AppLanguage.values().firstOrNull { it.name == name } }
    ?: AppLanguage.SYSTEM,
// save():  add .putString(SettingsLanguageStore.KEY_LANGUAGE, sanitized.language.name)
// import:  com.archbox.shell.AppLanguage
```

Do **either** this **or** the staged overlay, not both writers — although
both writing the same key with the same value format would be harmless,
one owner is cleaner. If folded in, `SettingsLanguageStore` can shrink to
just `localizedContext()` + listener, or be deleted and its
`localizedContext` inlined into `MainActivity`.

## 4. How a language change flows

1. User taps a segment → `SettingsScreen` fires
   `onStateChange(state.copy(language = …))` (screen stays fully controlled).
2. `MainActivityHost`'s wrapper forwards to the caller override or
   `host::onSettingsChange` (persists edition/GPU/scale as today), then — only
   if `language` differs from the applied one — updates `appliedLanguage` and
   calls `languageStore.save(...)`.
3. `save()` writes `language` (`apply()`; in-memory map updated immediately)
   and, because the value changed, invokes listeners synchronously on the
   calling (main) thread.
4. The staged listener calls `activity?.recreate()`. New activity instance →
   `attachBaseContext` reads the just-saved value → resources resolve in the
   new locale from the first frame.
5. On the fresh composition, `appliedLanguage` re-seeds from
   `languageStore.load()`, so the segmented control shows the stored choice
   even though the host flow's `language` still defaults to `SYSTEM` (until
   the optional §3.4 fold-in).

Threading: settings taps originate on main; `recreate()` is called on main.
`load()` after `save()` is a cheap in-memory map read in all paths.

Known caveat (pre-existing, flagged not fixed): `MainActivity`'s
`host by lazy` is per-activity. `recreate()` sets
`isChangingConfigurations == true`, so the old host is **not** closed and a
new host is created; an in-flight install coroutine in the old host would be
orphaned (rootfs detection re-runs in the new host). If the main session wants
language switching during install to be safe, either hoist the host
(Application/ViewModel) or disable the language control while installing —
both out of scope here.

## 5. Appendix — string XML for m2-ru-shell

`app/src/main/res/values/strings.xml` (append inside `<resources>`):

```xml
<string name="shell_language_section">Language</string>
<string name="shell_language_system">System</string>
<string name="shell_language_russian">Русский</string>
<string name="shell_language_english">English</string>
<string name="shell_language_description">App language. Changing it restarts the app; “System” follows your Android language.</string>
```

`app/src/main/res/values-ru/strings.xml` (new file/dir, m2-ru-shell):

```xml
<?xml version="1.0" encoding="utf-8"?>
<resources>
    <string name="shell_language_section">Язык</string>
    <string name="shell_language_system">Системный</string>
    <string name="shell_language_russian">Русский</string>
    <string name="shell_language_english">English</string>
    <string name="shell_language_description">Язык приложения. При изменении приложение перезапустится; «Системный» следует языку системы Android.</string>
</resources>
```

## 6. Verification / compile risks (no gradle run in this staging)

Verified by inspection against the integrated files:

- `SettingsLanguageStore` reuses `SharedPrefsArchBoxSettingsStore.PREFS_NAME`
  (`archbox_settings`) instead of duplicating the literal — same file guaranteed.
- `GlassSegmentedControl.label` is a plain `(T) -> String`, **not** `@Composable`,
  so `stringResource()` calls are resolved into vals before the control
  (calling them inside the lambda would not compile).
- `LocalContext.current` reads in staged `MainActivityHost.kt` are hoisted
  above `remember {}` (reading a CompositionLocal inside `remember`'s
  calculation lambda does not compile).
- Removed `FontWeight` import from `SettingsScreen.kt` (its only use was the
  replaced `languageLabel` text); everything else in the file is byte-identical
  to integrated except the Language card and the two added imports.
- Previews unchanged: they construct `SettingsUiState` with named args and
  inherit `language = SYSTEM`.

Risks the main session must check at build time:

1. **`R.string.shell_language_*` do not exist yet** — build fails until §3.2/§5
   land (m2-ru-shell). This is by design (placeholder keys).
2. `SettingsScreen.kt` now imports `com.archbox.app.R` + `stringResource`;
   both are available with current deps (`compose.ui` is already used).
3. `sanitizeSettings` in `ArchBoxHost.kt` still sanitizes `languageLabel`
   only; `language` passes through `copy` untouched — safe, but if §3.4 is
   adopted, sanitize there too (enum is closed, nothing to sanitize).
