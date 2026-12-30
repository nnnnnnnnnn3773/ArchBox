package com.archbox.ui.glass

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.archbox.ui.glass.theme.GlassCapsuleShape
import com.archbox.ui.glass.theme.LocalGlassColors
import com.archbox.ui.glass.theme.glassPressable
import com.archbox.ui.glass.theme.liquidGlass

/**
 * One destination in a [FloatingGlassNavBar].
 *
 * @param icon drawn with the animated selected/unselected tint, e.g.
 *   `GlassNavItem("home", "Home") { tint -> Icon(Icons.Default.Home, null, tint = tint) }`
 *   or a `Text("⌂", color = tint)` glyph in mocks/previews.
 */
@Immutable
data class GlassNavItem(
    val id: String,
    val label: String,
    val icon: @Composable (tint: Color) -> Unit,
)

/**
 * Floating liquid-glass pill navigation bar: a capsule glass bar whose selected
 * destination is marked by a capsule that springs sideways to the selected item
 * (equal-width items), while the selected icon/label tint and scale animate.
 *
 * ```
 * var selected by remember { mutableIntStateOf(0) }
 * FloatingGlassNavBar(
 *     items = items,
 *     selectedIndex = selected,
 *     onSelected = { selected = it },
 *     modifier = Modifier.fillMaxWidth(),
 * )
 * ```
 *
 * Items are laid out with equal weights, so the sliding capsule maths assume a
 * uniform item width. An empty [items] list renders nothing.
 */
@Composable
fun FloatingGlassNavBar(
    items: List<GlassNavItem>,
    selectedIndex: Int,
    onSelected: (Int) -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 68.dp,
) {
    if (items.isEmpty()) return

    val tokens = LocalGlassColors.current
    val selected = selectedIndex.coerceIn(items.indices)
    val capsuleBrush = Brush.verticalGradient(
        colors = listOf(tokens.selectedCapsuleTop, tokens.selectedCapsuleBottom),
    )

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .liquidGlass(shape = GlassCapsuleShape, elevation = 16.dp)
            .padding(6.dp),
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val count = items.size
            val itemWidth = maxWidth / count
            val targetX = itemWidth * selected
            val animatedX by animateDpAsState(
                targetValue = targetX,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioNoBouncy,
                    stiffness = Spring.StiffnessMedium,
                ),
                label = "glassNavCapsuleX",
            )

            // Sliding selected capsule (drawn under the row, above the bar glass).
            Box(
                modifier = Modifier
                    .offset(x = animatedX)
                    .width(itemWidth)
                    .fillMaxHeight()
                    .background(brush = capsuleBrush, shape = GlassCapsuleShape),
            )

            Row(modifier = Modifier.fillMaxSize()) {
                items.forEachIndexed { index, item ->
                    key(item.id) {
                        val isSelected = index == selected
                        val contentColor by animateColorAsState(
                            targetValue = if (isSelected) tokens.onGlass else tokens.onGlassMuted,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMedium,
                            ),
                            label = "glassNavContentColor",
                        )
                        val iconScale by animateFloatAsState(
                            targetValue = if (isSelected) 1.08f else 1f,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessLow,
                            ),
                            label = "glassNavIconScale",
                        )
                        val interactionSource = remember { MutableInteractionSource() }

                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight()
                                .glassPressable(
                                    interactionSource = interactionSource,
                                    role = Role.Tab,
                                    onClick = { onSelected(index) },
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(
                                    modifier = Modifier.graphicsLayer {
                                        scaleX = iconScale
                                        scaleY = iconScale
                                    },
                                ) {
                                    item.icon(contentColor)
                                }
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = item.label,
                                    color = contentColor,
                                    style = MaterialTheme.typography.labelMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
