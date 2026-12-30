package com.archbox.ui.glass.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider

/**
 * ArchBox theme: Material 3 colour scheme + large-title typography + glass tokens,
 * light and dark.
 *
 * Wrap the whole shell (or wrap it in `MainActivity.setContent`):
 * ```
 * ArchBoxLiquidGlassTheme {
 *     LiquidGlassBackground { StartScreen() }
 * }
 * ```
 *
 * @param darkTheme defaults to the system setting.
 * @param qualityOverride forces a [GlassQuality] tier for every glass surface below
 *   (e.g. Fallback for screenshots/QA, Medium on a low-end target). `null` = auto-pick:
 *   Full on API 31+ non-low-RAM devices, Medium on API 31+ low-RAM, else Fallback.
 */
@Composable
fun ArchBoxLiquidGlassTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    qualityOverride: GlassQuality? = null,
    content: @Composable () -> Unit,
) {
    val tokens = if (darkTheme) ArchBoxDarkGlassColors else ArchBoxLightGlassColors
    val colorScheme = if (darkTheme) ArchBoxDarkColorScheme else ArchBoxLightColorScheme
    val quality = rememberGlassQuality(forced = qualityOverride)

    CompositionLocalProvider(
        LocalGlassColors provides tokens,
        LocalGlassQuality provides quality,
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = ArchBoxTypography,
            content = content,
        )
    }
}
