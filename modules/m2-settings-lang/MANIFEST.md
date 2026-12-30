# MANIFEST — m2-settings-lang staging

Scope: real app-language setting (System/Русский/English) for Settings.
Staging only — main session integrates. No `app/` files were touched by this
module; no gradle run; nothing under `D:\` touched.

## Target paths

| # | Staging file (this dir) | Integrated target | Action | Diff summary vs integrated |
|---|---|---|---|---|
| 1 | `ShellUiState.kt` | `app/src/main/java/com/archbox/shell/ShellUiState.kt` | replace | Additive only: `AppLanguage` enum (`SYSTEM`/`RUSSIAN`/`ENGLISH`) + `AppLanguage.localeTag()` after `GpuDriver`; `SettingsUiState.language: AppLanguage = AppLanguage.SYSTEM` appended after `languageLabel`; KDoc above `SettingsUiState` extended. All other declarations untouched. |
| 2 | `SettingsScreen.kt` | `app/src/main/java/com/archbox/shell/SettingsScreen.kt` | replace | Localized: (a) imports — `+androidx.compose.ui.res.stringResource`, `+com.archbox.app.R`, `−androidx.compose.ui.text.font.FontWeight` (only used by replaced block); (b) Language card (integrated lines ~145–177) replaced with header row (icon+section title) + `GlassSegmentedControl` over `AppLanguage` bound to `state.language` + description text. Edition/GPU/scale/links/previews byte-identical. |
| 3 | `SettingsLanguageStore.kt` | `app/src/main/java/com/archbox/host/SettingsLanguageStore.kt` | **add new** | New file, package `com.archbox.host`. Same prefs file as host settings (`SharedPrefsArchBoxSettingsStore.PREFS_NAME` = `archbox_settings`, referenced not duplicated); key `language` in existing snake_case style (`edition`/`gpu_driver`/`screen_scale`); stores `AppLanguage.name`; missing/unknown → `SYSTEM`; `save()` notifies `SettingsLanguageChangeListener`s only on actual change; `localizedContext()` for `attachBaseContext`. |
| 4 | `MainActivityHost.kt` | `app/src/main/java/com/archbox/host/MainActivityHost.kt` | replace | Additive: imports `Activity`, `mutableStateOf`/`remember`/`setValue`, `LocalContext`; new language block in `MainActivityHost` (overlay `languageStore.load()` onto `settingsState`, wrapper `onSettingsChange` saves language + store listener → `activity.recreate()`); `settingsState = effectiveSettingsState`. `createArchBoxHost` and all other params/callbacks unchanged. |
| 5 | `README.md` (§3.3) | `app/src/main/java/com/archbox/app/MainActivity.kt` | **manual 4-line addition by main session** (no staged copy, per task scope) | `attachBaseContext` applying `SettingsLanguageStore.create(newBase).localizedContext(newBase)`. Required, else recreate has no visible locale effect. Exact snippet in README §3.3. |
| 6 | `README.md` (§3.2/§5) | `app/src/main/res/values/strings.xml` + `res/values-ru/strings.xml` | **owned by m2-ru-shell** (no res files staged here) | 5 keys: `shell_language_section`, `shell_language_system`, `shell_language_russian`, `shell_language_english`, `shell_language_description`. Build fails until present. Proposed EN/RU values + paste-ready XML in README. |

## Conflict notes vs m2-settings-lang ↔ m2-ru-shell (main session merges)

Both modules touch the shell. m2-ru-shell (parallel staging, not present when
this was written) is expected to stringify hardcoded shell text and supply
`values/` + `values-ru/` resources. Overlap surface:

1. **`SettingsScreen.kt` — the one real collision.** m2-ru-shell will likely
   rewrite most literals in this file (title, section names, descriptions,
   previews). My diff is deliberately confined to: 2 import lines added / 1
   removed, and the single Language `GlassCard` block. Merge recipe:
   take m2-ru-shell's `SettingsScreen.kt` as base, then re-apply my Language
   card block verbatim (adjust only if they named the `R` import or language
   keys differently — keys to keep: `shell_language_*` per README §3.2; the
   segment labels must be resolved via `stringResource()` **before**
   `GlassSegmentedControl`, whose `label` lambda is not `@Composable`).
   Keep their `languageLabel` removal if they do one, but then also remove
   its sanitization in `ArchBoxHost.sanitizeSettings` (see README §1).
2. **`ShellUiState.kt`** — my hunk is additive and anchored: enum+helper
   between `GpuDriver` and `SettingsUiState`, field appended last in
   `SettingsUiState`. If m2-ru-shell also edits this file (e.g. locale
   helpers, `languageLabel` cleanup), the anchors do not overlap; take both.
   Do not let a merge rename `AppLanguage` entries — names are persisted.
3. **Resources** — no overlap by construction: this module stages **no**
   `res/` files; m2-ru-shell owns `values/strings.xml` and `values-ru/`.
   It must add the five `shell_language_*` keys (README §5) or adopt staged
   equivalents and tell the main session the final key names.
4. **`MainActivity.kt`** — only the 4-line `attachBaseContext` (README §3.3).
   If m2-ru-shell stages its own `attachBaseContext`/locale application,
   keep exactly one; the store's `localizedContext()` is the intended hook.
5. **`MainActivityHost.kt` / `ArchBoxHost.kt`** — expected touched only by
   this module (§3.4 of README is an optional un-staged fold-in snippet for
   `ArchBoxHost.kt`; do not apply both that and the staged overlay).

## Integration order (suggested)

1. m2-ru-shell lands string resources incl. `shell_language_*` (§3.2/§5).
2. Copy files 1–4 above; add `attachBaseContext` (target 5).
3. Build; manually verify: switch System→Русский (app recreates, UI in
   Russian where ru-shell strings exist), Русский→English, →System (follows
   device); kill + relaunch (choice persists, control preselects it);
   change edition/GPU while a non-System language is stored (language
   choice must survive — it rides `copy()` and is re-read from the store).

## Explicitly out of scope (follow-ups for main session)

- Folding `language` into `SharedPrefsArchBoxSettingsStore` (README §3.4).
- Removing legacy `languageLabel` (+ its `sanitizeSettings` line).
- Host lifetime across `recreate()` (per-activity `host by lazy` orphans an
  in-flight install; see README §4 caveat).
- `resConfigs`/locale config for split resources, AppCompat per-app
  language (`setApplicationLocales`) — not needed with `attachBaseContext`
  at minSdk 26.
