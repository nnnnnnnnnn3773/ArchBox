package com.archbox.ui.glass

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.archbox.ui.glass.theme.ArchBoxDarkGlassColors
import com.archbox.ui.glass.theme.ArchBoxLightGlassColors
import com.archbox.ui.glass.theme.GlassColorTokens
import com.archbox.ui.glass.theme.GlassQuality
import com.archbox.ui.glass.theme.LocalGlassBackdropLayer
import com.archbox.ui.glass.theme.LocalGlassBackdropOrigin
import com.archbox.ui.glass.theme.LocalGlassColors
import com.archbox.ui.glass.theme.LocalGlassQuality
import com.archbox.ui.glass.theme.rememberGlassQuality

/**
 * Animated gradient backdrop that every glass surface in [content] refracts/blurs.
 *
 * How it works: the gradient subtree (and only that subtree) records itself into a
 * [androidx.compose.ui.graphics.layer.GraphicsLayer] on every draw; the layer and the
 * subtree's root-space origin are provided to descendants, and
 * [com.archbox.ui.glass.theme.liquidGlass] replays it — blurred and saturation-boosted
 * on API 31+ — behind each glass surface.
 *
 * Requirements and caveats:
 * - Glass surfaces must be descendants of [content] (they read the provided layer).
 *   Surfaces used without this backdrop degrade to tint-only glass.
 * - Only content drawn by Compose inside the gradient subtree is captured. A
 *   `SurfaceView` (e.g. the ArchBox terminal), a GLSurfaceView/AndroidView, another
 *   window (dialog, popup) or anything behind the host view is **not** in the layer
 *   and therefore cannot be blurred by the glass above it. See README-INTEGRATION.md.
 * - Recording happens every frame while the backdrop animates. On
 *   [GlassQuality.Fallback] the recording is skipped entirely; pass `animate = false`
 *   (reduced motion / battery) to freeze the blobs — glass above a static backdrop
 *   still blurs, it just stops moving.
 *
 * @param darkTheme which token set drives the gradient; `null` follows the surrounding
 *   [com.archbox.ui.glass.theme.ArchBoxLiquidGlassTheme]. Keep it consistent with the
 *   theme's `darkTheme` if you pass it explicitly.
 * @param animate slow drift of the colour blobs; turn off for reduced motion.
 */
@Composable
fun LiquidGlassBackground(
    modifier: Modifier = Modifier,
    darkTheme: Boolean? = null,
    animate: Boolean = true,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val themeTokens = LocalGlassColors.current
    val isDark = darkTheme ?: themeTokens.isDark
    val tokens = if (isDark) ArchBoxDarkGlassColors else ArchBoxLightGlassColors

    val autoQuality = rememberGlassQuality()
    val quality = LocalGlassQuality.current ?: autoQuality
    val shouldRecord = quality != GlassQuality.Fallback

    val backdropLayer = rememberGraphicsLayer()
    val backdropOrigin = remember { mutableStateOf(Offset.Zero) }

    Box(modifier = modifier.fillMaxSize()) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { coordinates ->
                    backdropOrigin.value = coordinates.positionInRoot()
                }
                .drawWithContent {
                    if (shouldRecord) {
                        backdropLayer.record { this@drawWithContent.drawContent() }
                    }
                    drawContent()
                },
        ) {
            AnimatedGlassGradientBackdrop(tokens = tokens, animate = animate)
        }

        CompositionLocalProvider(
            LocalGlassBackdropLayer provides if (shouldRecord) backdropLayer else null,
            LocalGlassBackdropOrigin provides backdropOrigin,
        ) {
            Box(modifier = Modifier.fillMaxSize(), content = content)
        }
    }
}

/** Soft vertical base gradient plus three slowly drifting radial colour blobs. */
@Composable
private fun AnimatedGlassGradientBackdrop(
    tokens: GlassColorTokens,
    animate: Boolean,
) {
    val transition = rememberInfiniteTransition(label = "liquidGlassBackdrop")
    val driftA by transition.animateFloat(
        initialValue = -1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 9000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "blobADrift",
    )
    val driftB by transition.animateFloat(
        initialValue = 1f,
        targetValue = -1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 12000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "blobBDrift",
    )
    val driftC by transition.animateFloat(
        initialValue = -1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 15000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "blobCDrift",
    )

    val phaseA = if (animate) driftA else 0f
    val phaseB = if (animate) driftB else 0f
    val phaseC = if (animate) driftC else 0f

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                brush = Brush.verticalGradient(
                    colors = listOf(tokens.baseTop, tokens.baseBottom),
                ),
            ),
    ) {
        GlassBlob(
            color = tokens.blobA,
            size = 340.dp,
            modifier = Modifier
                .align(Alignment.TopStart)
                .offset(x = (24f + phaseA * 28f).dp, y = (64f + phaseB * 36f).dp),
        )
        GlassBlob(
            color = tokens.blobB,
            size = 300.dp,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset(x = (-36f + phaseB * 24f).dp, y = (120f + phaseA * 32f).dp),
        )
        GlassBlob(
            color = tokens.blobC,
            size = 380.dp,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .offset(x = (16f + phaseC * 30f).dp, y = (-72f + phaseC * 28f).dp),
        )
    }
}

/** One soft colour blob: a radial gradient fading to transparent at the edge. */
@Composable
private fun GlassBlob(
    color: Color,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    Box(
        modifier = modifier
            .size(size)
            .background(
                brush = Brush.radialGradient(
                    colors = listOf(
                        color.copy(alpha = 0.85f),
                        color.copy(alpha = 0.45f),
                        Color.Transparent,
                    ),
                ),
                shape = CircleShape,
            ),
    )
}
