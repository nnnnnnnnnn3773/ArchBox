package com.archbox.ui.glass.theme

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Liquid-glass surface decoration for ArchBox, implemented with stock Compose only
 * (no third-party glass/backdrop library).
 *
 * ## Which backdrop-blur API, honestly
 *
 * The ideal stock API is `androidx.compose.ui.draw.backdropBlur(radius, edgeTreatment)`
 * (plus a composable `BackdropBlurScope` block). It does **not** exist in
 * Compose BOM 2024.10.01 (ui 1.7.5): it was added in ui 1.14.0-alpha03, together with
 * `GraphicsLayerScope.backdropRenderEffect`. Likewise `colorControls(...)`
 * (brightness/contrast/saturation in a backdrop scope — the API popularised by the
 * Kyant/Miuix backdrop libraries, which we must not depend on for licensing reasons)
 * is not part of AndroidX at all.
 *
 * So this module compiles against BOM 2024.10.01 by doing the equivalent work with
 * APIs that are stable in 1.7.5:
 *
 * 1. `LiquidGlassBackground` records its (Compose-drawn) backdrop
 *    subtree into a [GraphicsLayer] every frame and provides it via
 *    [LocalGlassBackdropLayer].
 * 2. [liquidGlass] replays that layer behind itself, translated into its own
 *    coordinates, clipped to the glass shape, with a platform blur
 *    (`android.graphics.RenderEffect.createBlurEffect(...).asComposeRenderEffect()`,
 *    API 31+) applied to the layer, and a saturation boost applied through the
 *    layer's `colorFilter = ColorFilter.colorMatrix(saturationColorMatrix(s))`.
 *    That pair (blur + colour matrix on the replayed layer) is our local equivalent
 *    of a backdrop `colorControls(saturation = ...)` call.
 * 3. A translucent tint, a specular gradient rim and a soft shadow are drawn by hand
 *    on top, so the surface still reads as glass on [GlassQuality.Fallback].
 *
 * The drop-in replacement based on the real `Modifier.backdropBlur` for when ArchBox
 * moves to ui >= 1.14.0-alpha03 lives in `experimental-backdropBlur/` (not compiled by
 * default — see README-INTEGRATION.md). Its limitations are the same headline one:
 * like the capture approach here it only sees content drawn earlier in the same
 * host view, never a `SurfaceView` or another window.
 */

/** Large-corner pill used as the default glass shape everywhere in ArchBox. */
val GlassPillShape: Shape = RoundedCornerShape(28.dp)

/** True capsule (50% corners) for bars/buttons whose height varies. */
val GlassCapsuleShape: Shape = RoundedCornerShape(percent = 50)

/**
 * Blur quality tier, auto-picked from the device unless forced (theme, tests,
 * screenshots, battery saver).
 */
enum class GlassQuality {
    /** API 31+, not low-RAM: full backdrop blur + saturation boost. */
    Full,

    /** API 31+ low-RAM device: smaller blur radius, gentler saturation. */
    Medium,

    /** API < 31, or forced: no blur at all, translucent alpha fill only. */
    Fallback,
}

/** Pure tier decision, separated from Android APIs so it can be unit-tested. */
fun glassQualityFor(sdkInt: Int, isLowRamDevice: Boolean): GlassQuality = when {
    sdkInt < Build.VERSION_CODES.S -> GlassQuality.Fallback
    isLowRamDevice -> GlassQuality.Medium
    else -> GlassQuality.Full
}

fun GlassQuality.blurRadiusDp(): Dp = when (this) {
    GlassQuality.Full -> 20.dp
    GlassQuality.Medium -> 10.dp
    GlassQuality.Fallback -> 0.dp
}

fun GlassQuality.saturationBoost(): Float = when (this) {
    GlassQuality.Full -> 1.45f
    GlassQuality.Medium -> 1.25f
    GlassQuality.Fallback -> 1f
}

/**
 * Resolves the auto quality tier for this device, or [forced] when non-null.
 * Always reads the platform state (even when forced) so call sites stay stable.
 */
@Composable
fun rememberGlassQuality(forced: GlassQuality? = null): GlassQuality {
    val context = LocalContext.current
    val auto = remember(context) {
        glassQualityFor(
            sdkInt = Build.VERSION.SDK_INT,
            isLowRamDevice = isLowRamDevice(context),
        )
    }
    return forced ?: auto
}

private fun isLowRamDevice(context: Context): Boolean {
    val activityManager =
        context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
    return activityManager.isLowRamDevice
}

/** Theme-provided quality override; `null` means "auto-pick per device". */
val LocalGlassQuality = staticCompositionLocalOf<GlassQuality?> { null }

/**
 * Backdrop layer recorded by `LiquidGlassBackground`, or `null` when a glass surface
 * is used outside one (tint-only rendering).
 */
val LocalGlassBackdropLayer = staticCompositionLocalOf<GraphicsLayer?> { null }

/**
 * Root-space origin of the backdrop subtree that [LocalGlassBackdropLayer] recorded.
 * [liquidGlass] subtracts it from its own root position so the replayed backdrop
 * lines up even when `LiquidGlassBackground` is not placed at (0, 0).
 */
val LocalGlassBackdropOrigin =
    staticCompositionLocalOf<MutableState<Offset>> { mutableStateOf(Offset.Zero) }

/**
 * Standard saturation colour matrix (the same coefficients Android's
 * `ColorMatrix.setSaturation` uses). `1f` = unchanged, `1.45f` = the Full-tier boost,
 * `0f` = greyscale.
 */
fun saturationColorMatrix(saturation: Float): ColorMatrix {
    val s = saturation.coerceAtLeast(0f)
    return ColorMatrix(
        floatArrayOf(
            0.213f + 0.787f * s, 0.715f - 0.715f * s, 0.072f - 0.072f * s, 0f, 0f,
            0.213f - 0.213f * s, 0.715f + 0.285f * s, 0.072f - 0.072f * s, 0f, 0f,
            0.213f - 0.213f * s, 0.715f - 0.715f * s, 0.072f + 0.928f * s, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        ),
    )
}

/**
 * Turns the decorated element into a liquid-glass surface: soft shadow, shape clip,
 * blurred+saturation-boosted replay of the recorded backdrop (API 31+ and
 * tier != [GlassQuality.Fallback] only), translucent tint fill, then a specular
 * top rim drawn as a vertical-gradient stroke (bright at the top edge, fading to the
 * bottom edge).
 *
 * Must be called from a composable context (it resolves the quality tier and reads
 * the backdrop locals). Children/content drawn after this modifier stay sharp.
 *
 * @param shape glass outline; defaults to the 28dp pill ([GlassPillShape]).
 * @param tint fill over the blurred backdrop; `null` = theme token tint.
 * @param blurRadius backdrop blur radius; `null` = tier default (20dp/10dp/0dp).
 * @param saturation backdrop saturation multiplier applied to the replayed layer;
 *   `null` = tier default (1.45 / 1.25 / 1.0). Has no effect on Fallback.
 * @param specular whether to draw the gradient rim highlight.
 */
@Composable
fun Modifier.liquidGlass(
    shape: Shape = GlassPillShape,
    tint: Color? = null,
    blurRadius: Dp? = null,
    saturation: Float? = null,
    elevation: Dp = 12.dp,
    specular: Boolean = true,
    qualityOverride: GlassQuality? = null,
): Modifier {
    val tokens = LocalGlassColors.current
    val autoQuality = rememberGlassQuality()
    val quality = qualityOverride ?: LocalGlassQuality.current ?: autoQuality
    val backdropLayer = LocalGlassBackdropLayer.current
    val backdropOrigin = LocalGlassBackdropOrigin.current.value
    val glassOffset = remember { mutableStateOf(Offset.Zero) }

    val resolvedBlur = blurRadius ?: quality.blurRadiusDp()
    val resolvedSaturation = saturation ?: quality.saturationBoost()
    val resolvedTint = tint ?: tokens.tint
    val useBackdropBlur = quality != GlassQuality.Fallback &&
        resolvedBlur > 0.dp &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    return this
        .shadow(
            elevation = elevation,
            shape = shape,
            clip = false,
            ambientColor = tokens.shadow.copy(alpha = 0.18f),
            spotColor = tokens.shadow.copy(alpha = 0.28f),
        )
        .onGloballyPositioned { coordinates -> glassOffset.value = coordinates.positionInRoot() }
        .clip(shape)
        .drawBehind {
            val currentSize = size
            val currentLayoutDirection = layoutDirection
            val currentDensity = this
            val outlinePath = Path().apply {
                addOutline(shape.createOutline(currentSize, currentLayoutDirection, currentDensity))
            }

            if (useBackdropBlur) {
                val layer = backdropLayer
                if (layer != null) {
                    val radiusPx = resolvedBlur.toPx()
                    if (radiusPx > 0f) {
                        layer.renderEffect =
                            android.graphics.RenderEffect.createBlurEffect(
                                radiusPx,
                                radiusPx,
                                android.graphics.Shader.TileMode.CLAMP,
                            ).asComposeRenderEffect()
                        layer.colorFilter = if (resolvedSaturation != 1f) {
                            ColorFilter.colorMatrix(saturationColorMatrix(resolvedSaturation))
                        } else {
                            null
                        }
                        val relative = glassOffset.value - backdropOrigin
                        try {
                            withTransform({ translate(-relative.x, -relative.y) }) {
                                drawLayer(layer)
                            }
                        } finally {
                            // The layer is shared by every glass surface: always hand
                            // it back unmodified. Each surface re-applies its own
                            // effect immediately before drawing it.
                            layer.renderEffect = null
                            layer.colorFilter = null
                        }
                    }
                }
            }

            val heightPx = currentSize.height.coerceAtLeast(1f)
            drawPath(
                path = outlinePath,
                brush = Brush.verticalGradient(
                    colors = listOf(
                        tokens.specularTop.copy(alpha = 0.10f),
                        resolvedTint,
                        resolvedTint.copy(alpha = resolvedTint.alpha * 0.85f),
                    ),
                    startY = 0f,
                    endY = heightPx,
                ),
            )
            if (specular) {
                drawPath(
                    path = outlinePath,
                    brush = Brush.verticalGradient(
                        colors = listOf(
                            tokens.specularTop,
                            tokens.border.copy(alpha = tokens.border.alpha * 0.35f),
                            tokens.specularBottom,
                        ),
                        startY = 0f,
                        endY = heightPx,
                    ),
                    style = Stroke(width = 1.25.dp.toPx()),
                )
            }
        }
}

/**
 * Apple-style press feedback: the surface springs to `pressedScale` (0.96 by
 * default) while pressed and back to 1 when released, with no ripple —
 * [onClick], when given, is wired through a plain [clickable] with `indication = null`.
 *
 * Patterns:
 * ```
 * Modifier.glassPressable(onClick = { ... })                 // owns its interaction source
 * Modifier.glassPressable(interactionSource)                 // scale only; caller clicks
 * Modifier.glassPressable(interactionSource, onClick = { })  // shared source + click
 * ```
 *
 * @param role semantics role for the click (e.g. [Role.Button], [Role.Tab]); `null`
 *   leaves the default clickable semantics.
 */
@Composable
fun Modifier.glassPressable(
    interactionSource: MutableInteractionSource,
    enabled: Boolean = true,
    pressedScale: Float = 0.96f,
    role: Role? = null,
    onClick: (() -> Unit)? = null,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed && enabled) pressedScale else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMedium,
        ),
        label = "glassPressScale",
    )
    val scaled = this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
    return if (onClick != null) {
        scaled.clickable(
            interactionSource = interactionSource,
            indication = null,
            enabled = enabled,
            role = role,
            onClick = onClick,
        )
    } else {
        scaled
    }
}

/** Convenience overload that creates and remembers its own interaction source. */
@Composable
fun Modifier.glassPressable(
    onClick: () -> Unit,
    enabled: Boolean = true,
    pressedScale: Float = 0.96f,
): Modifier {
    val interactionSource = remember { MutableInteractionSource() }
    return glassPressable(
        interactionSource = interactionSource,
        enabled = enabled,
        pressedScale = pressedScale,
        role = null,
        onClick = onClick,
    )
}
