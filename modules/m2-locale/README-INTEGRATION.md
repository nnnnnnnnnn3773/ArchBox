# M2 Locale — per-app language RU / EN / System (staging)

Staging only. Nothing here is wired into `app/` yet. Target: Compose app,
`targetSdk 34`, `minSdk 26`, **no AppCompat** (verified in
`app/build.gradle.kts`: dependencies are core-ktx, activity-compose, Compose
BOM/Material3, lifecycle, coroutines — no `androidx.appcompat`), and
`MainActivity : ComponentActivity()` (no `AppCompatActivity`).

## Files in this staging dir → destinations

| Staging file | Copy to | Purpose |
|---|---|---|
| `AppLocale.kt` (`com.archbox.locale`) | `app/src/main/java/com/archbox/locale/AppLocale.kt` | `LangOption {SYSTEM, RU, EN}`, SharedPreferences load/save, `applyToContext`, `resolveLocale`, API 33+ `LocaleManager` sync, <33 recreate helper |
| `MainActivityBase.kt` (`com.archbox.app`) | `app/src/main/java/com/archbox/app/MainActivityBase.kt` | `attachBaseContext` override base class (snippet, not a full activity) |
| `res/xml/locales_config.xml` | `app/src/main/res/xml/locales_config.xml` | Declares supported per-app locales `en`, `ru` (API 33+) |
| `AndroidManifest.snippet.xml` | merge into `app/src/main/AndroidManifest.xml` | Adds only `android:localeConfig="@xml/locales_config"` to `<application>` |

## How it works, per API level

| | API 26–32 (legacy) | API 33–34 (Android 13+) |
|---|---|---|
| Storage | `AppLocale` SharedPreferences (`archbox_locale` / `lang_option`) | Same prefs **plus** framework store via `LocaleManager.setApplicationLocales` in `AppLocale.save()` |
| Apply on launch | `attachBaseContext` → `AppLocale.applyToContext()`: `Locale.setDefault(resolved)`, configuration copy with `setLocale`/`setLocales`, deprecated `Resources.updateConfiguration(...)` (shared-Resources apply for `applicationContext` holders), returns `createConfigurationContext(config)` | `applyToContext()` returns base unchanged; framework applies its stored locale to the activity configuration before `attachBaseContext`. Manual wrapping would fight the framework — do not add it |
| On user change | Caller must `activity.recreate()` — use `AppLocale.recreateActivity(activity)` | Framework recreates activities itself after `setApplicationLocales`; `recreateActivity()` is a deliberate no-op there (avoids double recreate) |
| SYSTEM | Resolves via `Resources.getSystem()` (never via the already-overridden app config, so switching back from RU works in-process) | `setApplicationLocales(LocaleList.getEmptyLocaleList())` clears the override |
| Fallback | `resolveLocale(SYSTEM, system)` returns the system locale as-is; untranslated languages fall back to default `values/` (English) by normal resource resolution | Same |

`resolveLocale(option, systemLocale)` is pure (no Android types) so it can be
unit-tested on the JVM: `SYSTEM+ru→ru`, `SYSTEM+en→en`, `RU+en→ru`, `EN+ru→en`.

## Wiring steps (integrator, in `app/`)

1. **Copy the four files** above to their destinations. No `build.gradle`
   change is needed: everything used is framework (`android.app.LocaleManager`,
   `android.os.LocaleList`, `SharedPreferences`) — do **not** add AppCompat.
2. **Manifest:** add `android:localeConfig="@xml/locales_config"` to the
   existing `<application>` element only (see snippet). Keep everything else.
   Do **not** add `android:autoStoreLocales` and do **not** add an AppCompat
   `<service>` (e.g. `androidx.appcompat.app.AppCompatDelegateImpl$LocaleManagerHandler`):
   those are AppCompat-provided; AppCompat is not a dependency, so that class
   is not in the APK. Manual persistence in `AppLocale` is our mechanism.
3. **Base activity:** either change `MainActivity`'s superclass
   `ComponentActivity` → `MainActivityBase`, or paste the 3-line
   `attachBaseContext` override from `MainActivityBase.kt` into `MainActivity`.
   Leave the lazy `createArchBoxHost(applicationContext)` as-is (caveat in
   that file's doc: application context is not the wrapped activity context;
   on <33 the shared-Resources apply still carries the override to it).
4. **Settings UI:** the language row in
   `modules/app-shell/.../SettingsScreen.kt` (lines ~145–177) is currently a
   static note ("ArchBox follows your Android system language… no separate
   setting yet") fed by display-only `SettingsUiState.languageLabel`
   (`ShellUiState.kt`, default `"English (system default)"`). Replace it in
   the shell with a selector (System / Русский / English) and wire the host
   side — host-owned, shell stays controlled. Interim wiring using the
   existing `languageLabel` field requires no shell change:
   ```kotlin
   // host side, on user picking `selected: LangOption`
   AppLocale.save(context, selected)            // persist (+ sync LocaleManager on 33+)
   AppLocale.recreateActivity(activity)        // recreates on <33, no-op on 33+
   onSettingsChange(state.copy(languageLabel = labelFor(selected)))
   // labelFor: SYSTEM -> "System default", RU -> "Русский", EN -> "English"
   // re-read AppLocale.load(context) when initializing state after recreate
   ```
   Proper follow-up: add `langOption` + `onLanguageChange` to the shell
   settings state/callbacks instead of piggy-backing on `languageLabel`.
5. **Translations:** this module ships no strings. Today
   `app/src/main/res/values/strings.xml` contains only `app_name`, and most
   Compose texts (including all of `SettingsScreen`) are hardcoded English —
   switching language will **not** translate them until they move to
   `stringResource` + `values-ru/strings.xml`. Add `values-ru` for whichever
   strings are resource-backed; the wrap/apply machinery is already correct
   for them.

## System picker: TODO (explicit non-goal of this staging step)

Android 13 Settings → Apps → *App languages* is **not** claimed to work yet.

- Declaring `android:localeConfig` (via the snippet) is the documented
  declaration for framework per-app languages and is required for
  `LocaleManager.setApplicationLocales` locales to be system-known, but
  whether that declaration alone (targetSdk 34, no AppCompat) makes ArchBox
  appear in the system picker — or whether a service/binding registration is
  additionally required for non-AppCompat apps — is **unverified**. It must
  be checked on an API 33+ device/emulator before it is advertised.
- Therefore this staging module ships **no `<service>` entry and invents no
  service class name**. In particular, do not copy AppCompat's
  `LocaleManagerHandler` service declaration: that class comes from
  `androidx.appcompat`, which is not in this APK.
- If the picker does appear and a user changes the language there, the
  framework store changes without `AppLocale`'s SharedPreferences being
  updated: on API 33+ the framework configuration still wins in
  `applyToContext`, but `AppLocale.load()` (and any UI label derived from it)
  would be stale. Fix then: on API 33+, derive the effective choice from
  `LocaleManager.applicationLocales` (empty list = SYSTEM) instead of prefs,
  and treat prefs as the <33 store only.
- Until verified, the in-app Settings selector (step 4) is the only
  supported entry point.

## Caveats

- <33 `Locale.setDefault(...)` is process-global: date/number formatting
  elsewhere in the process follows the per-app choice. Intended, but visible.
- <33 `Resources.updateConfiguration` is deprecated (API 30+) and guarded to
  the legacy branch only; the wrapped context from `createConfigurationContext`
  is the primary mechanism for the activity.
- A system-language change made while the process is alive: activities are
  recreated by the system for configuration changes (`locale` is not in
  MainActivity's `configChanges`), and SYSTEM re-resolves from
  `Resources.getSystem()`. Force-stop/relaunch is the reliable test path.
- `GuestForegroundService` notifications use the application context; they
  localize via the app configuration (framework on 33+, shared-Resources
  apply on <33), not via the activity wrap.

## Testing checklist (integrator; not run in staging — no Gradle there)

Unit (JVM, plain JUnit is enough for the pure function):
- [ ] `resolveLocale` matrix above; `forcedLocale(SYSTEM) == null`;
      `localeTag` RU/EN/SYSTEM → `ru`/`en`/`""`.

On an API 26–32 device/emulator and an API 33+ device/emulator:
- [ ] Fresh install → SYSTEM → UI language = device language.
- [ ] Pick RU → <33: activity recreates, resource-backed strings RU;
      33+: activities recreate themselves (single recreate, no loop/crash).
- [ ] Force-stop + relaunch → RU persists (prefs / LocaleManager store).
- [ ] Pick EN → switches back; pick SYSTEM → follows device language.
- [ ] Change device language (e.g. EN↔RU) in system settings → SYSTEM
      follows after relaunch; RU/EN forced choices do not.
- [ ] Settings screen still opens, other settings unaffected; foreground
      service starts; terminal/desktop flows unaffected.
- [ ] Record (API 33+): does ArchBox appear under system *App languages*?
      Does picking a language there affect the app on next launch? File the
      TODO outcome either way before documenting picker support.
- [ ] Optional, only if the build offers it (syntax varies by build — check
      `adb shell cmd locale help` first, do not rely on it):
      `adb shell cmd locale get-app-locales com.archbox.app` /
      `set-app-locales` round-trip against the in-app choice on API 33+.
- [ ] Optional APK check: `aapt2 dump xmltree <apk> AndroidManifest.xml`
      shows `localeConfig` referencing `@xml/locales_config`, and the APK
      contains `res/xml/locales_config.xml` with `en` + `ru`.
