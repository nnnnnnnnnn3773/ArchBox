package com.archbox.shell.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Local Liquid Glass palette. Provided by [ArchBoxTheme]; the light palette
 * is the fallback when the shell is used without the theme wrapper.
 */
data class GlassPalette(
    val container: Color,
    val strongContainer: Color,
    val border: Color,
    val specular: Color,
) {
    companion object {
        fun light(): GlassPalette = GlassPalette(
            container = Color.White.copy(alpha = 0.42f),
            strongContainer = Color.White.copy(alpha = 0.68f),
            border = Color.White.copy(alpha = 0.55f),
            specular = Color.White.copy(alpha = 0.95f),
        )

        fun dark(): GlassPalette = GlassPalette(
            container = Color.White.copy(alpha = 0.10f),
            strongContainer = Color.White.copy(alpha = 0.18f),
            border = Color.White.copy(alpha = 0.22f),
            specular = Color.White.copy(alpha = 0.45f),
        )
    }
}

val LocalGlassPalette = staticCompositionLocalOf { GlassPalette.light() }

/**
 * Liquid-glass surface: translucent rounded fill, hairline border and a
 * specular highlight along the top edge (a horizontal gradient that fades
 * at both ends, like light catching the rim of a glass slab).
 *
 * [corner] is clamped to half the smaller dimension, so pass `999.dp` for
 * pills.
 */
@Composable
fun Modifier.liquidGlass(
    corner: Dp = 28.dp,
    containerColor: Color = LocalGlassPalette.current.container,
    borderColor: Color = LocalGlassPalette.current.border,
    specularColor: Color = LocalGlassPalette.current.specular,
): Modifier {
    val shape = RoundedCornerShape(corner)
    return this
        .clip(shape)
        .drawWithContent {
            val radiusPx = minOf(corner.toPx(), size.minDimension / 2f)
            val cornerRadius = CornerRadius(radiusPx, radiusPx)
            drawRoundRect(color = containerColor, cornerRadius = cornerRadius)
            drawContent()
            drawRoundRect(
                color = borderColor,
                cornerRadius = cornerRadius,
                style = Stroke(width = 1.dp.toPx()),
            )
            val inset = radiusPx.coerceAtMost(size.width / 2f)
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

/** Translucent rounded card. Pass [onClick] to make it tappable. */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    corner: Dp = 28.dp,
    contentPadding: Dp = 20.dp,
    containerColor: Color? = null,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit,
) {
    val palette = LocalGlassPalette.current
    var surfaceModifier = modifier.liquidGlass(
        corner = corner,
        containerColor = containerColor ?: palette.container,
    )
    if (onClick != null) {
        surfaceModifier = surfaceModifier.clickable(onClick = onClick)
    }
    Box(
        modifier = surfaceModifier.padding(contentPadding),
        content = content,
    )
}

/** Primary translucent pill button used for the main call to action. */
@Composable
fun GlassButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    icon: ImageVector? = null,
) {
    val palette = LocalGlassPalette.current
    val contentColor = if (enabled) MaterialTheme.colorScheme.onSurface else
        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
    CompositionLocalProvider(LocalContentColor provides contentColor) {
        Box(
            modifier = modifier
                .height(52.dp)
                .liquidGlass(corner = 28.dp, containerColor = palette.strongContainer)
                .clickable(enabled = enabled, onClick = onClick)
                .semantics { role = Role.Button }
                .padding(horizontal = 20.dp),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
            ) {
                if (icon != null) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = contentColor,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                }
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = contentColor,
                )
            }
        }
    }
}

/** Small labelled icon button for floating glass toolbars. */
@Composable
fun GlassToolbarButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.onSurface,
) {
    Column(
        modifier = modifier
            .padding(horizontal = 4.dp)
            .clickable(onClick = onClick)
            .semantics { role = Role.Button }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            maxLines = 2,
        )
    }
}

/**
 * Pill segmented control on a glass track. The selected segment springs its
 * fill in/out via [animateColorAsState].
 */
@Composable
fun <T> GlassSegmentedControl(
    options: List<T>,
    selected: T,
    onOptionSelected: (T) -> Unit,
    label: (T) -> String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val palette = LocalGlassPalette.current
    Row(
        modifier = modifier
            .fillMaxWidth()
            .liquidGlass(corner = 999.dp, containerColor = palette.container)
            .padding(4.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        options.forEach { option ->
            val isSelected = option == selected
            val segmentColor by animateColorAsState(
                targetValue = if (isSelected) palette.strongContainer else Color.Transparent,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                label = "segmentFill",
            )
            val segmentContentColor = if (isSelected) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(40.dp)
                    .liquidGlass(
                        corner = 999.dp,
                        containerColor = segmentColor,
                        borderColor = if (isSelected) palette.border else Color.Transparent,
                        specularColor = if (isSelected) palette.specular else Color.Transparent,
                    )
                    .clickable(enabled = enabled) { onOptionSelected(option) }
                    .semantics { role = Role.Tab },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label(option),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                    color = segmentContentColor,
                )
            }
        }
    }
}
