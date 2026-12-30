package com.archbox.locale

import android.app.Activity
import android.app.LocaleManager
import android.content.Context
import android.content.SharedPreferences
import android.content.res.Resources
import android.os.Build
import android.os.LocaleList
import java.util.Locale

/**
 * User's per-app language choice.
 *
 * [SYSTEM] means "no per-app override": follow the device language.
 * [RU] / [EN] force Russian / English regardless of the device language
 * (resource fallback still applies for anything not translated).
 */
enum class LangOption {
    SYSTEM,
    RU,
    EN,
}

/**
 * Per-app language (RU / EN / System) for ArchBox. No AppCompat dependency:
 * this app is a plain `ComponentActivity` Compose app targeting SDK 34
 * (minSdk 26, see app/build.gradle.kts), so per-app language is implemented
 * directly on framework APIs:
 *
 *  - API 33+ (`Build.VERSION_CODES.TIRAMISU`): framework `LocaleManager`
 *    (`setApplicationLocales`). The system stores the choice and recreates
 *    running activities automatically; `applyToContext` must NOT wrap the
 *    context on this path, it would fight the framework configuration.
 *  - API 26-32: legacy manual wrap in `applyToContext` —
 *    `Locale.setDefault(...)` + configuration override (the pre-33
 *    equivalent of the deprecated `Resources.updateConfiguration(...)`
 *    pattern, see note there). The caller must recreate its activity after
 *    a change on this path; see `recreateActivity`.
 *
 * Persistence is manual (`SharedPreferences`, this object) on every API
 * level. On API 33+ `save` additionally syncs the choice into the framework
 * `LocaleManager` store so the two never diverge when the choice is made
 * through this object. Callers must go through `save`, never write the
 * preferences file directly.
 *
 * This object only affects Android Resources (`stringResource`, etc.).
 * Hardcoded Compose strings (most of the shell today) are unaffected until
 * they are moved to `strings.xml` / `values-ru`.
 */
object AppLocale {

    /** SharedPreferences file holding the manual per-app language choice. */
    const val PREFS_NAME: String = "archbox_locale"

    /** Key of the [LangOption] name inside [PREFS_NAME]. */
    const val KEY_LANG_OPTION: String = "lang_option"

    /** BCP-47 language tag for [LangOption.RU]. */
    const val TAG_RU: String = "ru"

    /** BCP-47 language tag for [LangOption.EN]. */
    const val TAG_EN: String = "en"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Persisted choice, [LangOption.SYSTEM] when unset or corrupt. */
    fun load(context: Context): LangOption {
        val raw = prefs(context).getString(KEY_LANG_OPTION, null)
            ?: return LangOption.SYSTEM
        return try {
            LangOption.valueOf(raw)
        } catch (e: IllegalArgumentException) {
            LangOption.SYSTEM
        }
    }

    /**
     * Persist [option] and, on API 33+, sync it to the framework
     * `LocaleManager` via `setApplicationLocales`
     * ([LocaleList.getEmptyLocaleList] for [LangOption.SYSTEM]).
     *
     * API 33+: the framework recreates running activities itself — do not
     * recreate manually (see [recreateActivity], a no-op there).
     * API 26-32: nothing recreates anything; the caller must recreate its
     * activity (or rely on process restart).
     */
    fun save(context: Context, option: LangOption) {
        // apply(): visible to this process immediately (next attachBaseContext
        // in a recreated activity reads it), disk write stays asynchronous.
        prefs(context).edit().putString(KEY_LANG_OPTION, option.name).apply()
        syncLocaleManager(context, option)
    }

    /**
     * Pure resolution: forced options ignore [systemLocale]; [LangOption.SYSTEM]
     * returns [systemLocale] unchanged. If the system locale has no matching
     * `values-<lang>` resources, normal Android resource fallback applies
     * (default `values/`), so SYSTEM is never forced to English here.
     */
    fun resolveLocale(option: LangOption, systemLocale: Locale): Locale = when (option) {
        LangOption.SYSTEM -> systemLocale
        LangOption.RU -> Locale.forLanguageTag(TAG_RU)
        LangOption.EN -> Locale.forLanguageTag(TAG_EN)
    }

    /** Forced locale for [option], or null for [LangOption.SYSTEM]. */
    fun forcedLocale(option: LangOption): Locale? = when (option) {
        LangOption.SYSTEM -> null
        LangOption.RU -> Locale.forLanguageTag(TAG_RU)
        LangOption.EN -> Locale.forLanguageTag(TAG_EN)
    }

    /** BCP-47 tag for [option]; empty string for [LangOption.SYSTEM]. */
    fun localeTag(option: LangOption): String = when (option) {
        LangOption.SYSTEM -> ""
        LangOption.RU -> TAG_RU
        LangOption.EN -> TAG_EN
    }

    /**
     * Device (system) locale, read from `Resources.getSystem()` — deliberately
     * NOT from the passed context's configuration, which on API 26-32 may
     * already carry a previous per-app override applied by [applyToContext]
     * via `updateConfiguration`. Falling back to the process default only if
     * the system configuration somehow reports no locale.
     */
    fun systemLocale(context: Context): Locale {
        val systemLocales = Resources.getSystem().configuration.locales
        if (systemLocales.size() > 0) return systemLocales.get(0)
        return context.resources.configuration.let { config ->
            if (config.locales.size() > 0) config.locales.get(0) else Locale.getDefault()
        }
    }

    /** Locale effectively in effect for [context] under the persisted choice. */
    fun effectiveLocale(context: Context): Locale =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val locales = context.resources.configuration.locales
            if (locales.size() > 0) locales.get(0) else systemLocale(context)
        } else {
            resolveLocale(load(context), systemLocale(context))
        }

    /**
     * Wrap [context] with the persisted language; call from
     * `Activity.attachBaseContext` (see MainActivityBase.kt).
     *
     * API 33+: returns [context] unchanged. The framework has already applied
     * the stored per-app locale to this context's configuration before
     * `attachBaseContext` runs, and wrapping it manually would conflict.
     *
     * API 26-32: sets the process default (`Locale.setDefault`, affects
     * locale-sensitive APIs that do not go through Resources), applies the
     * resolved locale to a configuration copy and returns
     * `createConfigurationContext(...)` for the activity to use.
     */
    @Suppress("DEPRECATION") // legacy branch only: updateConfiguration below
    fun applyToContext(context: Context): Context {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return context
        }

        val resolved = resolveLocale(load(context), systemLocale(context))
        Locale.setDefault(resolved)

        val config = android.content.res.Configuration(context.resources.configuration)
        config.setLocale(resolved)
        config.setLocales(LocaleList(resolved))

        // Legacy global apply: push the same configuration into the shared
        // Resources so code holding applicationContext (e.g. host services
        // building notifications) also sees the override. This is the
        // pre-33 `resources.updateConfiguration(config, metrics)` pattern:
        // deprecated since API 30, still functional on API 26-32, and
        // reversible here because SYSTEM resolves via Resources.getSystem()
        // above, never via the already-mutated app configuration.
        context.resources.updateConfiguration(config, context.resources.displayMetrics)

        // Supported replacement for wrapping a single context (API 17+,
        // minSdk is 26): the returned context carries `config` without
        // mutating shared Resources for this activity's own lookups.
        return context.createConfigurationContext(config)
    }

    /**
     * Recreate [activity] after a language change made through [save].
     *
     * No-op on API 33+: `LocaleManager.setApplicationLocales` already
     * recreates running activities, and recreating again would double-restart.
     * On API 26-32 this is required for the change to become visible.
     */
    fun recreateActivity(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            activity.recreate()
        }
    }

    /** API 33+ only: push [option] into the framework per-app locale store. */
    private fun syncLocaleManager(context: Context, option: LangOption) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val manager = context.getSystemService(LocaleManager::class.java) ?: return
        val list = when (option) {
            LangOption.SYSTEM -> LocaleList.getEmptyLocaleList()
            LangOption.RU -> LocaleList.forLanguageTags(TAG_RU)
            LangOption.EN -> LocaleList.forLanguageTags(TAG_EN)
        }
        manager.setApplicationLocales(list)
    }
}
