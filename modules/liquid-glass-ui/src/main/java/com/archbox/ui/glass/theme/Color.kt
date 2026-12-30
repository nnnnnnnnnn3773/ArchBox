package com.archbox.ui.glass.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Glass-specific colour tokens for ArchBox.
 *
 * These are deliberately separate from the Material [ColorScheme] mapping below: glass
 * surfaces need translucent tints, specular rim colours and backdrop blob colours that
 * have no Material equivalent. Components read them via [LocalGlassColors].
 */
@Immutable
data class GlassColorTokens(
    val isDark: Boolean,
    /** Default translucent fill drawn over the blurred backdrop. */
    val tint: Color,
    /** Stronger fill for secondary controls / disabled-terminal overlays. */
    val tintStrong: Color,
    val onGlass: Color,
    val onGlassMuted: Color,
    /** Bright specular rim at the top edge of a glass surface. */
    val specularTop: Color,
    /** Faint rim at the bottom edge (the vertical rim gradient fades to this). */
    val specularBottom: Color,
    val border: Color,
    val shadow: Color,
    /** ArchBox accent (Arch blue, darkened in light mode for contrast). */
    val accent: Color,
    val accentOn: Color,
    val danger: Color,
    val baseTop: Color,
    val baseBottom: Color,
    val blobA: Color,
    val blobB: Color,
    val blobC: Color,
    val selectedCapsuleTop: Color,
    val selectedCapsuleBottom: Color,
)

val ArchBoxLightGlassColors: GlassColorTokens = GlassColorTokens(
    isDark = false,
    tint = Color.White.copy(alpha = 0.20f),
    tintStrong = Color.White.copy(alpha = 0.36f),
    onGlass = Color(0xFF101828),
    onGlassMuted = Color(0xFF475467),
    specularTop = Color.White.copy(alpha = 0.90f),
    specularBottom = Color.White.copy(alpha = 0.15f),
    border = Color.White.copy(alpha = 0.50f),
    shadow = Color(0xFF344054),
    accent = Color(0xFF0B6FA4),
    accentOn = Color.White,
    danger = Color(0xFFB42318),
    baseTop = Color(0xFFEFF6FD),
    baseBottom = Color(0xFFD9E8F7),
    blobA = Color(0xFF5B9BF5),
    blobB = Color(0xFFB18CFF),
    blobC = Color(0xFF4FD1B5),
    selectedCapsuleTop = Color.White.copy(alpha = 0.70f),
    selectedCapsuleBottom = Color.White.copy(alpha = 0.38f),
)

val ArchBoxDarkGlassColors: GlassColorTokens = GlassColorTokens(
    isDark = true,
    tint = Color.White.copy(alpha = 0.10f),
    tintStrong = Color.White.copy(alpha = 0.20f),
    onGlass = Color(0xFFF2F4F7),
    onGlassMuted = Color(0xFF98A2B3),
    specularTop = Color.White.copy(alpha = 0.55f),
    specularBottom = Color.White.copy(alpha = 0.10f),
    border = Color.White.copy(alpha = 0.22f),
    shadow = Color.Black,
    accent = Color(0xFF5BB8E8),
    accentOn = Color(0xFF001E2E),
    danger = Color(0xFFF97066),
    baseTop = Color(0xFF0B1220),
    baseBottom = Color(0xFF101B2E),
    blobA = Color(0xFF2563EB),
    blobB = Color(0xFF7C3AED),
    blobC = Color(0xFF0E7490),
    selectedCapsuleTop = Color.White.copy(alpha = 0.28f),
    selectedCapsuleBottom = Color.White.copy(alpha = 0.12f),
)

val LocalGlassColors = staticCompositionLocalOf { ArchBoxLightGlassColors }

val ArchBoxLightColorScheme: ColorScheme = lightColorScheme(
    primary = ArchBoxLightGlassColors.accent,
    onPrimary = ArchBoxLightGlassColors.accentOn,
    primaryContainer = Color(0xFFD1E9FF),
    onPrimaryContainer = Color(0xFF0B2A3C),
    background = ArchBoxLightGlassColors.baseBottom,
    onBackground = ArchBoxLightGlassColors.onGlass,
    surface = Color.White,
    onSurface = ArchBoxLightGlassColors.onGlass,
    surfaceVariant = Color(0xFFE4E7EC),
    onSurfaceVariant = ArchBoxLightGlassColors.onGlassMuted,
    outline = Color(0xFFD0D5DD),
    error = ArchBoxLightGlassColors.danger,
    onError = Color.White,
)

val ArchBoxDarkColorScheme: ColorScheme = darkColorScheme(
    primary = ArchBoxDarkGlassColors.accent,
    onPrimary = ArchBoxDarkGlassColors.accentOn,
    primaryContainer = Color(0xFF0B3A52),
    onPrimaryContainer = Color(0xFFD6EEFA),
    background = ArchBoxDarkGlassColors.baseBottom,
    onBackground = ArchBoxDarkGlassColors.onGlass,
    surface = Color(0xFF121A26),
    onSurface = ArchBoxDarkGlassColors.onGlass,
    surfaceVariant = Color(0xFF1C2733),
    onSurfaceVariant = ArchBoxDarkGlassColors.onGlassMuted,
    outline = Color(0xFF344054),
    error = ArchBoxDarkGlassColors.danger,
    onError = Color(0xFF2A0A08),
)
