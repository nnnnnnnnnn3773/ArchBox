package com.archbox.ui.glass

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.archbox.ui.glass.theme.GlassPillShape
import com.archbox.ui.glass.theme.glassPressable
import com.archbox.ui.glass.theme.liquidGlass

/**
 * Liquid-glass card: [liquidGlass] surface with content padding, optionally tappable
 * with the springy 0.96 press scale and no ripple.
 *
 * ```
 * GlassCard(Modifier.fillMaxWidth()) {
 *     Text("Installer", style = MaterialTheme.typography.titleLarge)
 *     Text("…", style = MaterialTheme.typography.bodyMedium)
 * }
 * GlassCard(onClick = { openInstaller() }) { Text("Install Arch Linux") }
 * ```
 *
 * @param onClick when non-null the card is clickable (role Button) and presses with
 *   [glassPressable]; when null it is a static surface.
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = GlassPillShape,
    elevation: Dp = 12.dp,
    contentPadding: PaddingValues = PaddingValues(20.dp),
    onClick: (() -> Unit)? = null,
    enabled: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val pressModifier: Modifier = if (onClick != null) {
        Modifier.glassPressable(
            interactionSource = interactionSource,
            enabled = enabled,
            role = Role.Button,
            onClick = onClick,
        )
    } else {
        Modifier
    }

    Column(
        modifier = modifier
            .then(pressModifier)
            .liquidGlass(shape = shape, elevation = elevation)
            .padding(contentPadding),
        content = content,
    )
}
