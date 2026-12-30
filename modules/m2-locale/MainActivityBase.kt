package com.archbox.app

import android.content.Context
import androidx.activity.ComponentActivity
import com.archbox.locale.AppLocale

/**
 * Staging snippet — NOT a drop-in full activity.
 *
 * Copy to `app/src/main/java/com/archbox/app/MainActivityBase.kt`, then make
 * the existing entry point extend it:
 *
 *     - class MainActivity : ComponentActivity() {
 *     + class MainActivity : MainActivityBase() {
 *
 * No other change to MainActivity is needed: its `onCreate` /
 * `enableEdgeToEdge()` / `setContent { ... }` / lazy host creation stay as-is.
 *
 * Minimal alternative without a new class — paste the override directly
 * into MainActivity instead (delete this file):
 *
 *     override fun attachBaseContext(newBase: Context) {
 *         super.attachBaseContext(AppLocale.applyToContext(newBase))
 *     }
 *
 * Why `attachBaseContext`: it runs before `onCreate`, so every
 * `stringResource` / Resources lookup in the Compose tree (which reads the
 * Activity context via LocalContext) already sees the wrapped locale.
 * On API 33+ `AppLocale.applyToContext` returns the base context unchanged
 * and the framework configuration (set by LocaleManager) is used.
 *
 * Caveats:
 *  - The lazy `createArchBoxHost(applicationContext)` in MainActivity keeps
 *    using the *application* context, not the wrapped activity context.
 *    On API 26-32 the locale override still reaches it through the shared
 *    Resources (`updateConfiguration` in AppLocale); on API 33+ through the
 *    framework app configuration. Host code that reads localized resources
 *    should prefer the activity context when available.
 *  - Do not initialize locale-sensitive state before `super.onCreate` /
 *    in property initializers that run earlier than attachBaseContext
 *    ordering guarantees — the existing lazy host is fine.
 */
abstract class MainActivityBase : ComponentActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocale.applyToContext(newBase))
    }
}
