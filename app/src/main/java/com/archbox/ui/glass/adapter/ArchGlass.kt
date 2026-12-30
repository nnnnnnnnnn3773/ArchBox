package com.archbox.ui.glass.adapter

import android.os.Build
import androidx.compose.foundation.shape.CornerSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * Attribution: the blur-replay block and saturation matrix below are copied,
 * in minimal form and renamed (archboxGlass*), from
 * modules/liquid-glass-ui/src/main/java/com/archbox/ui/glass/theme/Glass.kt
 * (`Modifier.liquidGlass` drawBehind replay + saturationColorMatrix), adapted
 * to the shell's draw order (fill -> content -> border/specular) instead of
 * drawBehind, and without the candidate module's shadow/token coupling.
 * See GlassBackdropProvider.kt for the full provenance and BOM notes.
 * No Modifier.backdropBlur is used (ui 1.14.0-alpha03+ only; not in ui 1.8).
 *
 * m2-glass-fix (2026-12-30): compile fixes against the Compose artifacts
 * actually present in this PC's Gradle cache
 * (D:\procect vscode\sdkkkk\.gradle-local\...\androidx.compose.foundation\
 * foundation-android\1.7.8\...\foundation-release.aar -> classes.jar, and
 * androidx.compose.ui\ui-android\1.7.8\...\ui-release.aar -> classes.jar;
 * BOM 2025.02.00 per gradle/libs.versions.toml resolves to 1.7.8 there --
 * no 1.8.x artifact exists in that cache, see COMPILE-RISK-CHECKLIST.md):
 *  - AbsoluteCornerSize: NO such class in the jar (jar tf shows
 *    DpCornerSize/PercentCornerSize/PxCornerSize only) -> import removed.
 *  - PercentCornerSize: class file exists but bytecode flags are
 *    ACC_FINAL,ACC_SUPER with no ACC_PUBLIC (package-private/internal),
 *    so Kotlin reports it inaccessible cross-module -> no longer named.
 *  - Corner radius is now read only through the PUBLIC API:
 *    `androidx.compose.foundation.shape.CornerSize` (public interface,
 *    javap: "public interface ...CornerSize { public abstract float
 *    toPx-TmRCtEA(long, Density); }") via RoundedCornerShape.topStart
 *    (CornerBasedShape.getTopStart(): CornerSize, public final) and
 *    CornerSize.toPx(size: Size, density: Density). This handles Dp-,
 *    Percent- and Px-backed corners identically to the old branches.
 *  - positionInRoot() -> positionInWindow(): the old code called the
 *    extension with no import. Verified public in the jar as
 *    androidx.compose.ui.layout.LayoutCoordinatesKt.positionInWindow
 *    (Kotlin: `import androidx.compose.ui.layout.positionInWindow`).
 *    Backdrop origin and glass offset are BOTH measured in window
 *    coordinates here and in GlassBackdropProvider.kt, so their
 *    difference (the replay translation) is unchanged.
 */

/**
 * Standard saturation colour matrix (the same coefficients Android's
 * `ColorMatrix.setSaturation` uses). `1f` = unchanged, `1.45f` = the Full-tier
 * boost, `0f` = greyscale. Renamed copy of the candidate module's
 * `saturationColorMatrix` — our local equivalent of a backdrop
 * `colorControls(saturation = …)` call, which is not an AndroidX API.
 */
fun archboxGlassSaturationColorMatrix(saturation: Float): ColorMatrix {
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
 * Turns the decorated element into an ArchBox glass surface.
 *
 * Two modes, selected automatically:
 * - **Backdrop present** ([LocalArchGlassBackdrop] provided by
 *   [GlassBackdropBox] or [archGlassRecordBackdrop]) and tier !=
 *   [ArchGlassTier.Fallback] and API 31+: the recorded backdrop layer is
 *   replayed behind this surface — translated into this surface's window
 *   coordinates, clipped to [shape], blurred with a platform
 *   `RenderEffect` and saturation-boosted via a colour matrix on the shared
 *   layer (reset in a `finally`, since the layer is shared by every surface).
 * - **Otherwise (fallback):** the app-shell `liquidGlass` behaviour,
 *   reimplemented locally: translucent [containerColor] fill, 1dp
 *   [borderColor] stroke, and a horizontal-gradient specular highlight along
 *   the top edge. Draw order matches the shell exactly (fill, then content,
 *   then border/specular), so glass with no provider matches today's shell
 *   glass for `RoundedCornerShape`s.
 *
 * Notes:
 * - No shadow is drawn (the shell design has none; adding one would change
 *   every existing surface). The candidate module's elevation shadow is
 *   intentionally not copied.
 * - A fully transparent [containerColor] skips the backdrop replay (alpha
 *   guard): e.g. the unselected segments of the shell's segmented control
 *   cost nothing and cannot seam against their track.
 * - Default colours mirror the shell's *light* palette values. This adapter
 *   does not read the shell palette; callers pass their theme colours
 *   explicitly (the migration in README-INTEGRATION.md forwards
 *   `LocalGlassPalette` values at the shell delegation point, which is
 *   where dark/light is owned).
 *
 * @param shape glass outline; defaults to the shell's 28dp rounded corner.
 * @param tier `Auto` = per-device; `Fallback` forces tint-only per surface
 *   even inside a [GlassBackdropBox] (use for Terminal/Desktop surfaces).
 * @param blurRadius backdrop blur radius; `null` = tier default (20dp/10dp/0dp).
 * @param saturation backdrop saturation multiplier; `null` = tier default
 *   (1.45 / 1.25 / 1.0). No effect on Fallback.
 * @param specular whether to draw the top-edge specular highlight line.
 */
@Composable
fun Modifier.archGlass(
    shape: Shape = RoundedCornerShape(28.dp),
    tier: ArchGlassTier = ArchGlassTier.Auto,
    containerColor: Color = Color.White.copy(alpha = 0.42f),
    borderColor: Color = Color.White.copy(alpha = 0.55f),
    specularColor: Color = Color.White.copy(alpha = 0.95f),
    blurRadius: Dp? = null,
    saturation: Float? = null,
    specular: Boolean = true,
): Modifier {
    val resolvedTier = rememberArchGlassTier(tier)
    val backdrop = LocalArchGlassBackdrop.current
    val backdropLayer = backdrop?.layer
    val backdropOrigin = backdrop?.origin?.value ?: Offset.Zero
    val glassOffset = remember { mutableStateOf(Offset.Zero) }

    val resolvedBlur = blurRadius ?: resolvedTier.archboxGlassBlurRadiusDp()
    val resolvedSaturation = saturation ?: resolvedTier.archboxGlassSaturationBoost()
    val useBackdropBlur = backdropLayer != null &&
        resolvedTier != ArchGlassTier.Fallback &&
        resolvedBlur > 0.dp &&
        containerColor.alpha > 0f &&
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

    return this
        .onGloballyPositioned { coordinates ->
            // m2 fix: was coordinates.positionInRoot() with no import (unresolved).
            // positionInWindow() is the verified public extension in the cached
            // ui jar (LayoutCoordinatesKt.positionInWindow). The backdrop origin
            // uses the same function, so glassOffset - backdropOrigin is identical.
            glassOffset.value = coordinates.positionInWindow()
        }
        .clip(shape)
        .drawWithContent {
            val currentSize = size
            val currentLayoutDirection = layoutDirection
            val currentDensity = this
            val outlinePath = Path().apply {
                addOutline(
                    shape.createOutline(currentSize, currentLayoutDirection, currentDensity),
                )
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
                            ColorFilter.colorMatrix(
                                archboxGlassSaturationColorMatrix(resolvedSaturation),
                            )
                        } else {
                            null
                        }
                        val relative = glassOffset.value - backdropOrigin
                        try {
                            withTransform({ translate(-relative.x, -relative.y) }) {
                                drawLayer(layer)
                            }
                        } finally {
                            // The layer is shared by every glass surface: always
                            // hand it back unmodified. Each surface re-applies its
                            // own effect immediately before drawing it.
                            layer.renderEffect = null
                            layer.colorFilter = null
                        }
                    }
                }
            }

            // Translucent fill: the whole fallback visual, and the tint over
            // the blurred backdrop in blur mode.
            drawPath(path = outlinePath, color = containerColor)
            drawContent()
            drawPath(
                path = outlinePath,
                color = borderColor,
                style = Stroke(width = 1.dp.toPx()),
            )
            if (specular) {
                val inset = archboxGlassSpecularInsetPx(shape)
                val endX = (size.width - inset).coerceAtLeast(inset)
                val topY = 1.dp.toPx()
                drawLine(
                    brush = Brush.horizontalGradient(
                        colors = listOf(
                            Color.Transparent,
                            specularColor,
                            Color.Transparent,
                        ),
                        startX = inset,
                        endX = endX,
                    ),
                    start = Offset(inset, topY),
                    end = Offset(endX, topY),
                    strokeWidth = 1.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        }
}

/**
 * Start inset of the specular top line. For `RoundedCornerShape` this is the
 * corner radius clamped to half the smaller dimension — exactly the shell's
 * `liquidGlass` computation. For other shapes it falls back to half the
 * smaller dimension.
 *
 * m2 fix: the radius is obtained only via the public `CornerSize` API
 * (`topStart.toPx(size, density)`), which internally handles Dp-, Percent-
 * (percent of `size.minDimension`) and Px-backed corners. The previous
 * `is AbsoluteCornerSize` / `is PercentCornerSize` branches named types
 * that are absent/internal in the cached foundation jar and were removed.
 */
private fun DrawScope.archboxGlassSpecularInsetPx(shape: Shape): Float {
    val corner: CornerSize? = (shape as? RoundedCornerShape)?.topStart
    val radiusPx = corner?.toPx(size, this) ?: size.minDimension / 2f
    return radiusPx
        .coerceAtMost(size.minDimension / 2f)
        .coerceAtMost(size.width / 2f)
        .coerceAtLeast(0f)
}
