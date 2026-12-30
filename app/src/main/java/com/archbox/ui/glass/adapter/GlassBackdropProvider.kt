package com.archbox.ui.glass.adapter

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/*
 * Attribution / provenance (adapter layer, staging in modules/m1-glass-upgrade):
 *
 * The backdrop-recording mechanism in this file is copied, in minimal form and
 * with renamed symbols (archboxGlass* / ArchGlass*), from the candidate module
 * modules/liquid-glass-ui:
 *   - LiquidGlassBackground.kt: `drawWithContent { layer.record { drawContent() } }`
 *     recording plus the root-space origin compensation.
 *   - theme/Glass.kt: LocalGlassBackdropLayer / LocalGlassBackdropOrigin,
 *     GlassQuality tiers, glassQualityFor(), blur/saturation per tier and
 *     rememberGlassQuality().
 * The two backdrop locals are consolidated here into the single
 * [ArchGlassBackdropHolder] / [LocalArchGlassBackdrop] so the provider and
 * Modifier.archGlass stay coupled to one holder instance.
 *
 * APIs are the ones that are stable in both Compose BOM 2024.10.01 (ui 1.7.5,
 * the candidate module's target) and the installed BOM 2025.02.00:
 * rememberGraphicsLayer(), GraphicsLayer.record {}, drawLayer(), and
 * (in ArchGlass.kt) layer.renderEffect / colorFilter.
 * Modifier.backdropBlur / GraphicsLayerScope.backdropRenderEffect are NOT
 * used: they exist only from ui 1.14.0-alpha03, not in ui 1.7.8/1.8.
 *
 * This file deliberately does not import com.archbox.shell.theme.* (its
 * GlassPalette / LocalGlassPalette / liquidGlass are public, but the adapter
 * is kept self-contained so it can be dropped in before the shell migrates;
 * the shell forwards its palette colours into archGlass — see
 * README-INTEGRATION.md).
 *
 * m2-glass-fix (2026-12-30): positionInRoot() -> positionInWindow().
 * The old code called `coordinates.positionInRoot()` with no import for
 * that extension, so it was unresolved. In the Compose artifacts actually
 * present in this PC's Gradle cache
 * (D:\procect vscode\sdkkkk\.gradle-local\...\androidx.compose.ui\
 * ui-android\1.7.8\...\ui-release.aar -> classes.jar; BOM 2025.02.00 per
 * gradle/libs.versions.toml resolves to 1.7.8 there, no 1.8.x artifact
 * exists in that cache — see COMPILE-RISK-CHECKLIST.md), both extensions
 * exist as public statics in LayoutCoordinatesKt:
 *   "public static final long positionInRoot(LayoutCoordinates)"
 *   "public static final long positionInWindow(LayoutCoordinates)"
 * positionInWindow() is used here AND in ArchGlass.kt, so backdrop origin
 * and glass offset share one coordinate space (window) and their
 * difference — the replay translation — is unchanged. No manual
 * positionInParent() accumulation is needed, and no Modifier.backdropBlur.
 */

/**
 * Blur quality tier for [archGlass] surfaces and for the recording done by
 * [GlassBackdropBox]. Renamed from the candidate module's `GlassQuality` to
 * avoid collisions when both modules are present.
 */
enum class ArchGlassTier {
    /** Resolve per device: Full on API 31+, Medium on low-RAM API 31+, else Fallback. */
    Auto,

    /** API 31+, not low-RAM: full backdrop blur + saturation boost. */
    Full,

    /** API 31+ low-RAM device: smaller blur radius, gentler saturation. */
    Medium,

    /** No blur and no backdrop recording: translucent tint-only glass. */
    Fallback,
}

/** Pure tier decision, separated from Android APIs so it can be unit-tested. */
fun archboxGlassTierFor(sdkInt: Int, isLowRamDevice: Boolean): ArchGlassTier = when {
    sdkInt < Build.VERSION_CODES.S -> ArchGlassTier.Fallback
    isLowRamDevice -> ArchGlassTier.Medium
    else -> ArchGlassTier.Full
}

/**
 * Blur radius for a resolved tier. [ArchGlassTier.Auto] maps to the Full value
 * defensively; [archGlass] always resolves Auto via [rememberArchGlassTier]
 * before reading this.
 */
fun ArchGlassTier.archboxGlassBlurRadiusDp() = when (this) {
    ArchGlassTier.Full, ArchGlassTier.Auto -> 20.dp
    ArchGlassTier.Medium -> 10.dp
    ArchGlassTier.Fallback -> 0.dp
}

/** Saturation multiplier applied to the replayed backdrop layer (see ArchGlass.kt). */
fun ArchGlassTier.archboxGlassSaturationBoost(): Float = when (this) {
    ArchGlassTier.Full, ArchGlassTier.Auto -> 1.45f
    ArchGlassTier.Medium -> 1.25f
    ArchGlassTier.Fallback -> 1f
}

/**
 * Resolves the auto quality tier for this device, or [forced] when it is not
 * [ArchGlassTier.Auto]. Always reads the platform state (even when forced)
 * so call sites stay stable across recompositions.
 */
@Composable
fun rememberArchGlassTier(forced: ArchGlassTier = ArchGlassTier.Auto): ArchGlassTier {
    val context = LocalContext.current
    val auto = remember(context) {
        archboxGlassTierFor(
            sdkInt = Build.VERSION.SDK_INT,
            isLowRamDevice = archboxGlassIsLowRamDevice(context),
        )
    }
    return if (forced == ArchGlassTier.Auto) auto else forced
}

private fun archboxGlassIsLowRamDevice(context: Context): Boolean {
    val activityManager =
        context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
    return activityManager.isLowRamDevice
}

/**
 * Backdrop recorded by [GlassBackdropBox] (or by [archGlassRecordBackdrop]):
 * the [GraphicsLayer] every frame, plus the backdrop subtree's window-space
 * origin so [archGlass] can align the replay with its own position.
 */
class ArchGlassBackdropHolder(
    val layer: GraphicsLayer,
    val origin: MutableState<Offset>,
)

/**
 * Holder provided by [GlassBackdropBox], or `null` outside one (tint-only
 * rendering). Consolidates the candidate module's separate backdrop-layer and
 * backdrop-origin locals into the one holder.
 */
val LocalArchGlassBackdrop = staticCompositionLocalOf<ArchGlassBackdropHolder?> { null }

/** Creates and remembers an [ArchGlassBackdropHolder] (see [archGlassRecordBackdrop]). */
@Composable
fun rememberArchGlassBackdropHolder(): ArchGlassBackdropHolder {
    val layer = rememberGraphicsLayer()
    val origin = remember { mutableStateOf(Offset.Zero) }
    return remember(layer, origin) { ArchGlassBackdropHolder(layer, origin) }
}

/**
 * Records [contentBackdrop] into a [GraphicsLayer] and provides it to
 * [foreground] via [LocalArchGlassBackdrop], where [archGlass] replays it
 * (blurred, API 31+) behind glass surfaces.
 *
 * Minimal adapter of `LiquidGlassBackground` from modules/liquid-glass-ui:
 * the caller supplies the backdrop content (e.g. the shell's
 * `ShellBackground()` gradient) instead of the candidate module's animated
 * gradient, and there is no theme/token coupling.
 *
 * Rules:
 * - Glass surfaces must be descendants of [foreground]. A surface used
 *   outside this box (or when recording is off) renders tint-only.
 * - Only Compose-drawn content inside [contentBackdrop] is captured. A
 *   `SurfaceView` (terminal / desktop surface), `AndroidView`, dialog or
 *   anything behind the host view is never in the layer. See
 *   README-INTEGRATION.md.
 * - When the resolved tier is [ArchGlassTier.Fallback] (API < 31, or forced
 *   via [tier]) recording is skipped entirely and `null` is provided.
 *
 * @param tier `Auto` = per-device tier; `Fallback` = global kill switch
 *   (no recording, every descendant is tint-only).
 */
@Composable
fun GlassBackdropBox(
    modifier: Modifier = Modifier,
    tier: ArchGlassTier = ArchGlassTier.Auto,
    contentBackdrop: @Composable () -> Unit,
    foreground: @Composable () -> Unit,
) {
    val resolvedTier = rememberArchGlassTier(tier)
    val shouldRecord = resolvedTier != ArchGlassTier.Fallback &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val holder = rememberArchGlassBackdropHolder()

    Box(modifier = modifier) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { coordinates ->
                    // m2 fix: was coordinates.positionInRoot() (unresolved, no import).
                    holder.origin.value = coordinates.positionInWindow()
                }
                .drawWithContent {
                    if (shouldRecord) {
                        holder.layer.record { this@drawWithContent.drawContent() }
                    }
                    drawContent()
                },
        ) {
            contentBackdrop()
        }

        CompositionLocalProvider(
            LocalArchGlassBackdrop provides if (shouldRecord) holder else null,
        ) {
            Box(modifier = Modifier.fillMaxSize()) {
                foreground()
            }
        }
    }
}

/**
 * Escape hatch for restructure-averse call sites (e.g. the shell's existing
 * `ShellBackground()` in ArchBoxApp.kt, which is a sibling of the content):
 * apply this to the backdrop's outermost container, create the holder with
 * [rememberArchGlassBackdropHolder] above the scaffold, and provide it with
 * `LocalArchGlassBackdrop provides holder` around the foreground.
 *
 * The recording modifier must wrap the drawing modifiers of the backdrop
 * (attach it before `.background(...)` on the container), so that
 * `drawContent()` includes the backdrop visuals.
 */
fun Modifier.archGlassRecordBackdrop(
    holder: ArchGlassBackdropHolder,
    record: Boolean = true,
): Modifier = this
    .onGloballyPositioned { coordinates ->
        // m2 fix: was coordinates.positionInRoot() (unresolved, no import).
        holder.origin.value = coordinates.positionInWindow()
    }
    .drawWithContent {
        if (record) {
            holder.layer.record { this@drawWithContent.drawContent() }
        }
        drawContent()
    }
