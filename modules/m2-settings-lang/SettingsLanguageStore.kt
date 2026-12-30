package com.archbox.host

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.LocaleList
import com.archbox.shell.AppLanguage
import com.archbox.shell.localeTag
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/** Callback fired by [SettingsLanguageStore.save] when the stored language actually changes. */
fun interface SettingsLanguageChangeListener {
    fun onLanguageChanged(language: AppLanguage)
}

/**
 * SharedPreferences-backed store for the app-language choice
 * ([AppLanguage]) — m2-settings-lang.
 *
 * Lives in the **same prefs file** as the rest of the host settings:
 * [SharedPrefsArchBoxSettingsStore.PREFS_NAME] (`archbox_settings`), so
 * `language` sits next to `edition`/`gpu_driver`/`screen_scale` in one file
 * (one `getSharedPreferences` instance per process). New key follows the existing snake_case style of
 * `edition` / `gpu_driver` / `screen_scale`:
 *
 * | Key        | Stored value                         | Fallback on missing/unknown |
 * |------------|--------------------------------------|-----------------------------|
 * | `language` | [AppLanguage.name] (`SYSTEM`/`RUSSIAN`/`ENGLISH`) | [AppLanguage.SYSTEM] |
 *
 * Enum **names** are persisted (never ordinals), matching
 * [SharedPrefsArchBoxSettingsStore]: reordering [AppLanguage] entries
 * cannot silently change a user's choice; unknown names fall back to SYSTEM.
 *
 * Why a separate store instead of folding into
 * [SharedPrefsArchBoxSettingsStore]? The integrated
 * `SharedPrefsArchBoxSettingsStore.load/save` do not yet know about
 * `SettingsUiState.language`, and this module keeps its diff out of
 * `ArchBoxHost.kt`. `MainActivityHost` overlays [load] onto the host's
 * `settingsState` and calls [save] on change (see staged
 * `MainActivityHost.kt` / README). The main session may later fold
 * `KEY_LANGUAGE` into `SharedPrefsArchBoxSettingsStore` (exact snippet in
 * README); until then this class is the only writer of the `language` key,
 * and both classes write other keys to the same file via `apply()` — safe,
 * because single-process SharedPreferences access is serialized per file.
 *
 * Listeners: [save] notifies listeners synchronously, on the caller's
 * thread, only when the new value differs from the previously stored one.
 * Call [save] from the main thread (it is invoked from the Compose
 * `onSettingsChange` path); a listener that calls `Activity.recreate()`
 * is then on the right thread. Listener exceptions propagate to the
 * caller of [save] — keep listeners cheap and non-throwing.
 *
 * Threading: [load] is a cheap in-memory read (SharedPreferences loads its
 * map once per process); [save] uses `apply()` (async disk write, in-memory
 * map updated immediately, so a subsequent [load] — e.g. in
 * `attachBaseContext` right after a save-triggered recreate — already sees
 * the new value). Safe to call from any thread.
 */
class SettingsLanguageStore(
    private val prefs: SharedPreferences,
    initialListener: SettingsLanguageChangeListener? = null,
) {
    private val listeners = CopyOnWriteArrayList<SettingsLanguageChangeListener>().apply {
        initialListener?.let { add(it) }
    }

    /** Stored choice, or [AppLanguage.SYSTEM] when missing/unknown. */
    fun load(): AppLanguage =
        prefs.getString(KEY_LANGUAGE, null)
            ?.let { name -> AppLanguage.values().firstOrNull { it.name == name } }
            ?: AppLanguage.SYSTEM

    /**
     * Persists [language].name under [KEY_LANGUAGE] and, if it differs from
     * the previously stored value, notifies listeners (see class doc).
     */
    fun save(language: AppLanguage) {
        val previous = load()
        prefs.edit().putString(KEY_LANGUAGE, language.name).apply()
        if (previous != language) {
            for (listener in listeners) listener.onLanguageChanged(language)
        }
    }

    fun addListener(listener: SettingsLanguageChangeListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: SettingsLanguageChangeListener) {
        listeners.remove(listener)
    }

    /**
     * Returns [base] wrapped for the stored language, or [base] itself when
     * the stored choice is [AppLanguage.SYSTEM] (follow Android).
     *
     * Intended for `Activity.attachBaseContext` so resources resolve in the
     * chosen locale from the first frame — no dependency on AppCompat
     * per-app locales (`androidx.appcompat` is not currently a dependency):
     *
     * ```kotlin
     * override fun attachBaseContext(newBase: Context) {
     *     super.attachBaseContext(SettingsLanguageStore.create(newBase).localizedContext(newBase))
     * }
     * ```
     */
    fun localizedContext(base: Context): Context {
        val tag = load().localeTag() ?: return base
        val locale = Locale.forLanguageTag(tag)
        val config = Configuration(base.resources.configuration)
        config.setLocales(LocaleList(locale))
        return base.createConfigurationContext(config)
    }

    companion object {
        /** Same file as [SharedPrefsArchBoxSettingsStore] — referenced, not duplicated. */
        const val KEY_LANGUAGE = "language"

        fun create(
            context: Context,
            listener: SettingsLanguageChangeListener? = null,
        ): SettingsLanguageStore =
            SettingsLanguageStore(
                context.applicationContext.getSharedPreferences(
                    SharedPrefsArchBoxSettingsStore.PREFS_NAME,
                    Context.MODE_PRIVATE,
                ),
                initialListener = listener,
            )
    }
}
